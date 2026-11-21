/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One bad virtual table is refused ALONE, and every bad one is named (#188).
 *
 * <p>Before this the resolution loop threw on the first table that failed, so the publish gate —
 * which is what makes a refusing catalog unpublishable — could only ever report that one. An author
 * with three broken tables fixed them one publish at a time, learning about the next only after
 * fixing the last.
 *
 * <p><strong>What this is NOT.</strong> #188 and #193 describe a running server losing unrelated
 * virtual tables, or keeping a stale one served unfiltered. Neither is reachable:
 * {@code MetadataService.validateVirtualTables} runs on both publish paths immediately before
 * {@code repository.publish}, and the repository stores the JSON verbatim, so a catalog that refuses
 * never reaches an activation. These cases therefore assert the AUTHORING behaviour, which is what
 * the isolation actually buys, and {@code MetadataServiceVirtualTableGateTest} asserts that the gate
 * still refuses — the half that must not regress, because isolating the parser without it would turn
 * a refusal into a clean publish.
 */
final class VirtualTableParseIsolationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Two sources: `book` declares a param (so an unmapped reader of it refuses), `plain` does not. */
    private static final String SOURCES = """
              { "id": "book", "type": "source", "key": ["sym"],
                "columns": [ {"id":"sym","type":"string"}, {"id":"px","type":"decimal"} ],
                "params": [ {"id":"sym","column":"sym","type":"string"} ] },
              { "id": "plain", "type": "source", "key": ["k"],
                "columns": [ {"id":"k","type":"string"} ] }""";

    private static VirtualTableCatalog parse(final String tables) {
        try {
            return VirtualTableSpecParser.parse(MAPPER.readTree("{ \"tables\": [" + tables + "] }"));
        } catch (final JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void anUnrelatedVirtualTableStillCompiles() {
        // #188's headline, now provable rather than asserted: `fine` has nothing to do with scopes
        // and must survive `broken`.
        final VirtualTableCatalog catalog = parse(SOURCES + """
            ,
              { "id": "broken", "type": "virtual", "key": ["sym"],
                "pipeline": [ { "op": "filter", "input": "book", "expr": "sym != \\"\\"" } ] },
              { "id": "fine", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "derive", "input": "plain",
                                "columns": [ {"id":"d","type":"int64","expr":"1"} ] } ] }""");

        assertTrue(catalog.virtualTables().containsKey("fine"),
                "a correct, unrelated virtual table must compile despite a broken sibling");
        assertFalse(catalog.virtualTables().containsKey("broken"),
                "and the broken one must be absent, which is the state the serve side skips");
        assertEquals(1, catalog.refusals().size(), catalog.refusals().toString());
    }

    @Test
    void everyBrokenTableIsNamedNotJustTheFirst() {
        // The defect the isolation actually fixes. `alsoBroken` has a key its pipeline cannot
        // produce; before this it was never reported, because `broken` aborted the whole catalog.
        final VirtualTableCatalog catalog = parse(SOURCES + """
            ,
              { "id": "broken", "type": "virtual", "key": ["sym"],
                "pipeline": [ { "op": "filter", "input": "book", "expr": "sym != \\"\\"" } ] },
              { "id": "alsoBroken", "type": "virtual", "key": ["nope"],
                "pipeline": [ { "op": "derive", "input": "plain",
                                "columns": [ {"id":"d","type":"int64","expr":"1"} ] } ] }""");

        assertEquals(2, catalog.refusals().size(),
                "both broken tables must be reported in one pass: " + catalog.refusals());
        assertTrue(catalog.refusals().get("broken").contains("nothing supplies"),
                catalog.refusals().get("broken"));
        assertTrue(catalog.refusals().get("alsoBroken").contains("key"),
                catalog.refusals().get("alsoBroken"));
    }

    @Test
    void aDependentOfARefusedTableIsRefusedAsDepending() {
        // It can never become resolvable, so it is refused during the loop rather than left to the
        // leftover pass — which would have reported it as a cycle and sent the author to the wrong
        // table.
        final VirtualTableCatalog catalog = parse(SOURCES + """
            ,
              { "id": "broken", "type": "virtual", "key": ["sym"],
                "pipeline": [ { "op": "filter", "input": "book", "expr": "sym != \\"\\"" } ] },
              { "id": "downstream", "type": "virtual", "key": ["sym"],
                "pipeline": [ { "op": "filter", "input": "broken", "expr": "sym != \\"\\"" } ] }""");

        assertEquals(2, catalog.refusals().size(), catalog.refusals().toString());
        assertTrue(catalog.refusals().get("downstream").contains("depends on refused input"),
                "the dependent must be blamed as depending, not as a cycle: "
                        + catalog.refusals().get("downstream"));
        assertTrue(catalog.refusals().get("downstream").contains("broken"),
                "and must name which input: " + catalog.refusals().get("downstream"));
    }

    @Test
    void anUnknownInputIsBlamedOnTheTableThatNamesIt() {
        final VirtualTableCatalog catalog = parse(SOURCES + """
            ,
              { "id": "dangling", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "nosuch", "expr": "k != \\"\\"" } ] }""");

        assertEquals(1, catalog.refusals().size(), catalog.refusals().toString());
        final String reason = catalog.refusals().get("dangling");
        assertTrue(reason.contains("nosuch"), reason);
        assertTrue(reason.startsWith("dangling:"),
                "the table that NAMES the unknown input owns the error, because that is the "
                        + "document the author edits: " + reason);
    }

    @Test
    void aCycleRefusesEveryMemberWithTheSameReason() {
        // A cycle has no single owner, so blaming one member would send an author to edit an
        // arbitrary table. Every member is refused and every message names the whole cycle.
        final VirtualTableCatalog catalog = parse(SOURCES + """
            ,
              { "id": "a", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "b", "expr": "k != \\"\\"" } ] },
              { "id": "b", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "a", "expr": "k != \\"\\"" } ] }""");

        assertEquals(2, catalog.refusals().size(), catalog.refusals().toString());
        assertTrue(catalog.refusals().get("a").contains("cycle"), catalog.refusals().get("a"));
        assertTrue(catalog.refusals().get("b").contains("cycle"), catalog.refusals().get("b"));
    }

    @Test
    void aTableDownstreamOfACycleIsNotBlamedForTheCycle() {
        // `a` and `b` are cyclic; `top` reads `a` and is perfectly correct. Reporting all three as
        // "a cycle through [a, b, top]" sends an author to edit a table with nothing wrong with it,
        // and diagnostics are this change's entire value.
        final VirtualTableCatalog catalog = parse(SOURCES + """
            ,
              { "id": "a", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "b", "expr": "k != \\"\\"" } ] },
              { "id": "b", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "a", "expr": "k != \\"\\"" } ] },
              { "id": "top", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "a", "expr": "k != \\"\\"" } ] }""");

        assertEquals(3, catalog.refusals().size(), catalog.refusals().toString());
        assertTrue(catalog.refusals().get("a").contains("cycle"), catalog.refusals().get("a"));
        assertTrue(catalog.refusals().get("b").contains("cycle"), catalog.refusals().get("b"));
        assertFalse(catalog.refusals().get("top").contains("cycle"),
                "`top` is not part of the cycle and must not be blamed for one: "
                        + catalog.refusals().get("top"));
        assertTrue(catalog.refusals().get("top").contains("depends on unresolvable input"),
                catalog.refusals().get("top"));
    }

    @Test
    void aSelfReferentialTableIsACycleOfOne() {
        final VirtualTableCatalog catalog = parse(SOURCES + """
            ,
              { "id": "ouroboros", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "filter", "input": "ouroboros", "expr": "k != \\"\\"" } ] }""");

        assertEquals(1, catalog.refusals().size(), catalog.refusals().toString());
        assertTrue(catalog.refusals().get("ouroboros").contains("cycle"),
                catalog.refusals().get("ouroboros"));
    }

    @Test
    void aCorrectDocumentRefusesNothing() {
        final VirtualTableCatalog catalog = parse(SOURCES + """
            ,
              { "id": "fine", "type": "virtual", "key": ["k"],
                "pipeline": [ { "op": "derive", "input": "plain",
                                "columns": [ {"id":"d","type":"int64","expr":"1"} ] } ] }""");

        assertEquals(java.util.Map.of(), catalog.refusals(),
                "isolation must not make a correct document look partly broken");
        assertTrue(catalog.virtualTables().containsKey("fine"));
    }
}
