/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The route-count bound (#236): what it counts, and that it counts the right thing.
 *
 * <p>The load-bearing case here is {@link #theCountedRecurrenceEqualsWhatComposeBuilds()}. The cap is
 * only as good as the agreement between a number derived from the mapping graph and the set
 * {@code VirtualScopeContract.reach} actually materialises — and the whole reason to derive it is that
 * materialising is what exhausts the heap, so the two can never be compared at the sizes that matter.
 * They are compared here at the sizes that fit.
 */
final class VirtualScopeReachTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String FILES = """
        { "id": "files", "type": "source", "source": "fs", "key": ["dir","name"],
          "params": [ {"id":"dir","column":"dir","type":"string","required":true} ],
          "columns": [ {"id":"dir","type":"string"}, {"id":"name","type":"string"},
                       {"id":"size","type":"int64"} ] }""";

    /**
     * A chain of diamonds, the only shape §5a permits: one branch carries the scope down by
     * {@code ref}, the other pins it with a {@code literal}. Two {@code ref} routes into one column
     * are refused, so this is what a legal diamond looks like — and it doubles per level.
     */
    private static String diamonds(final int levels) {
        final StringBuilder t = new StringBuilder(FILES);
        for (int i = 0; i < levels; i++) {
            final String below = i + 1 == levels ? "files" : "m" + (i + 1);
            final String belowParam = i + 1 == levels ? "dir" : "p" + (i + 1);
            t.append(", { \"id\": \"a").append(i).append("\", \"type\": \"virtual\",")
             .append(" \"key\": [\"dir\",\"name\"],")
             .append(" \"params\": [ {\"id\":\"q").append(i)
             .append("\",\"column\":\"dir\",\"type\":\"string\",\"required\":true} ],")
             .append(" \"pipeline\": [ { \"op\": \"filter\", \"input\": \"").append(below)
             .append("\", \"expr\": \"name != \\\"\\\"\", \"paramMap\": { \"").append(below)
             .append("\": { \"").append(belowParam).append("\": {\"ref\": \"q").append(i)
             .append("\"} } } } ] }");
            t.append(", { \"id\": \"b").append(i).append("\", \"type\": \"virtual\",")
             .append(" \"key\": [\"dir\",\"name\"],")
             .append(" \"pipeline\": [ { \"op\": \"filter\", \"input\": \"").append(below)
             .append("\", \"expr\": \"name != \\\"x\\\"\", \"paramMap\": { \"").append(below)
             .append("\": { \"").append(belowParam).append("\": {\"literal\": \"/etc\"} } } } ] }");
            t.append(", { \"id\": \"m").append(i).append("\", \"type\": \"virtual\",")
             .append(" \"key\": [\"dir\",\"name\"],")
             .append(" \"params\": [ {\"id\":\"p").append(i)
             .append("\",\"column\":\"dir\",\"type\":\"string\",\"required\":true} ],")
             .append(" \"pipeline\": [ { \"op\": \"filter\", \"input\": \"a").append(i)
             .append("\", \"expr\": \"name != \\\"\\\"\", \"paramMap\": { \"a").append(i)
             .append("\": { \"q").append(i).append("\": {\"ref\": \"p").append(i)
             .append("\"} } } }, { \"op\": \"join\", \"right\": \"b").append(i)
             .append("\", \"on\": {\"name\":\"name\"}, \"select\": {\"o").append(i)
             .append("\":\"size\"} } ] }");
        }
        return t.toString();
    }

    private static VirtualTableCatalog parse(final String tables) {
        try {
            return VirtualTableSpecParser.parse(MAPPER.readTree("{ \"tables\": [" + tables + "] }"));
        } catch (final JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long counted(final VirtualTableCatalog catalog, final String table) {
        return VirtualScopeReach.reachedEntries(table, catalog.virtualTables(), new LinkedHashMap<>());
    }

    private static int composed(final VirtualTableCatalog catalog, final String table) {
        final Map<String, List<ScopeParam>> params = new LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> params.put(id, compiled.params()));
        params.put("files", List.of(new ScopeParam("dir", "dir", "string", true, "client",
                List.of("/home", "/etc"), null, null)));
        return VirtualScopeContract.compose(catalog.virtualTables(), params::get, Set.of("files"))
                .of(table).reached().size();
    }

    /**
     * The counted recurrence equals the set {@code compose} materialises — the claim the cap rests on.
     *
     * <p>Checked at every level that fits under the cap. Above it the counter saturates by design, so
     * equality is not even expressible there, which is exactly why it has to be established here.
     */
    @Test
    void theCountedRecurrenceEqualsWhatComposeBuilds() {
        for (final int levels : List.of(1, 2, 3, 4, 5)) {
            final VirtualTableCatalog catalog = parse(diamonds(levels));
            assertEquals(Map.of(), catalog.refusals(), "level " + levels + " must be a legal document");
            assertEquals(composed(catalog, "m0"), counted(catalog, "m0"),
                    "at " + levels + " diamond levels the counted recurrence must equal what "
                            + "compose builds, or the cap bounds a different quantity than it claims");
        }
    }

    /** And the growth is the doubling the issue measured: 3·(2^levels − 1). */
    @Test
    void theCountIsThreeTimesTwoToTheLevelsMinusOne() {
        for (final int levels : List.of(1, 2, 3, 4, 5)) {
            assertEquals(3L * ((1L << levels) - 1), counted(parse(diamonds(levels)), "m0"),
                    "levels=" + levels);
        }
    }

    /** A document whose top table is over the cap is refused, naming the table. */
    /**
     * A document over the cap is refused, and the DEEPEST offender is the one blamed for it.
     *
     * <p>At eleven levels the counts are {@code 3·(2^(11−k) − 1)} for {@code m}<sub>k</sub>, so
     * {@code m3} is 765 and legal while {@code m2} is 1,533 and is not. Because the parser compiles in
     * dependency order, {@code m2} is refused on its own count and everything above it chains through
     * #188's dependent blame. That is the useful direction: the author is sent to the level where the
     * multiplication crossed the line, not to the top table, which is merely downstream of it.
     */
    @Test
    void aTableOverTheCapIsRefusedAndTheDEEPESTOffenderIsBlamed() {
        final VirtualTableCatalog catalog = parse(diamonds(11));

        final String reason = catalog.refusals().get("m2");
        assertTrue(reason != null, "m2 is the deepest table over the cap, so it owns the refusal: "
                + catalog.refusals().keySet());
        assertTrue(reason.contains("scope entries"), reason);
        assertTrue(reason.contains(String.valueOf(VirtualScopeReach.MAX_REACHED_ENTRIES)), reason);
        assertTrue(reason.startsWith("m2:"), "and must say which table: " + reason);
        assertTrue(reason.contains("MULTIPLY"),
                "and why, since the count is not about the number of tables: " + reason);

        // `m3` is 765 entries and stays legal — the cap refuses the level that crosses it, not the
        // whole document, so an author sees where to cut.
        assertTrue(!catalog.refusals().containsKey("m3"),
                "the deepest LEGAL level must not be refused: " + catalog.refusals().get("m3"));
        assertEquals("m0: depends on refused input(s) [a0, b0]", catalog.refusals().get("m0"),
                "and the tables above it are blamed as depending, not for a count of their own");
    }

    /**
     * A refused table is not in the catalog either — the half a refusal message cannot do on its own.
     *
     * <p>Recording the refusal while leaving the table in {@code virtualTables()} would let the serve
     * side materialise exactly what was refused, which is the fail-open shape #193 described and #188
     * had to be careful about.
     */
    @Test
    void aTableOverTheCapIsNotAlsoServed() {
        final VirtualTableCatalog catalog = parse(diamonds(11));

        // `m2`, NOT `m0`. The first version of this case asserted on `m0` and passed with the removal
        // deleted: `m0` is refused as a DEPENDENT, so it is never compiled and never in `virtualTables`
        // whatever this guard does. `m2` is the one refused for a count of its own — the only table
        // the removal governs, and therefore the only one that can falsify it.
        assertTrue(!catalog.virtualTables().containsKey("m2"),
                "a table refused for its own entry count must not remain servable: it is compiled "
                        + "before it is counted, so the refusal has to take it back out");
        assertTrue(catalog.virtualTables().containsKey("m3"),
                "...while the deepest legal level is still served, so the refusal is not a blanket");
    }

    /**
     * The counter SATURATES rather than running away, asserted on a SYNTHETIC catalog.
     *
     * <p>Not on a parsed document, and the first version of this case was wrong for exactly that
     * reason: it counted {@code a0} of an 11-level lattice, which the parser had already refused and
     * REMOVED, so the counter answered 0 and the case passed with saturation deleted. A count above
     * the cap is unobservable through {@code parse} by construction — the offending table is refused
     * and dropped the moment it is counted — so the clamp can only be seen by calling the counter
     * directly.
     *
     * <p>Why it matters: the true count doubles per diamond level and passes {@code Long.MAX_VALUE} at
     * 62 levels, where a wrapped sum lands BELOW the cap and publishes the very document the cap
     * refuses. Asserting the clamp directly covers that without depending on where the overflow
     * boundary happens to fall.
     */
    @Test
    void theCountSaturatesAndNeverReportsMoreThanTheCap() {
        // One table mapping far more params than the cap into a physical input: no recursion, no
        // lattice, just a single addition the clamp has to stop.
        final Map<String, VirtualScopes.Supplied> wide = new LinkedHashMap<>();
        for (int i = 0; i < 4_000; i++) {
            wide.put("p" + i, new VirtualScopes.Supplied(null, "pinned"));
        }
        final Map<String, VirtualTableCatalog.Compiled> served =
                Map.of("wide", synthetic(Set.of("files"), Map.of("files", wide)));

        assertEquals(VirtualScopeReach.MAX_REACHED_ENTRIES,
                VirtualScopeReach.reachedEntries("wide", served, new LinkedHashMap<>()),
                "4,000 mapped params must be reported as exactly the cap, not as 4,000: the addition "
                        + "saturates so that no caller ever sees a value the comparison must then "
                        + "handle, and so a wrapped sum can never land back under the limit");
    }

    /**
     * A chain long enough to overflow a {@code long} if the additions ever wrapped.
     *
     * <p>Synthetic for the same reason as above. Each link doubles, so this is the shape that reaches
     * the overflow boundary the clamp exists for — and it must still answer exactly the cap.
     */
    @Test
    void aChainPastTheOverflowBoundaryStillReportsTheCap() {
        final Map<String, VirtualTableCatalog.Compiled> served = new LinkedHashMap<>();
        final int links = 70;   // 2^70 is far past Long.MAX_VALUE
        for (int i = 0; i < links; i++) {
            final String below = i + 1 == links ? "files" : "c" + (i + 1);
            // A DIAMOND, which is what doubles: two DISTINCT inputs that both reach the same table
            // below, so its sub-count is added twice. Two edges to ONE input would merely add two —
            // measured, when a first version of this case answered 140 instead of saturating.
            for (final String side : List.of("l", "r")) {
                served.put(side + i, synthetic(Set.of(below),
                        Map.of(below, Map.of("x", new VirtualScopes.Supplied(null, "pinned")))));
            }
            served.put("c" + i, synthetic(Set.of("l" + i, "r" + i),
                    Map.of("l" + i, Map.of("x", new VirtualScopes.Supplied(null, "pinned")),
                            "r" + i, Map.of("x", new VirtualScopes.Supplied(null, "pinned")))));
        }

        assertEquals(VirtualScopeReach.MAX_REACHED_ENTRIES,
                VirtualScopeReach.reachedEntries("c0", served, new LinkedHashMap<>()),
                "a 70-link doubling chain must report exactly the cap; a plain sum would overflow and "
                        + "could land under it");
    }

    /** A minimal {@code Compiled} carrying only what the counter reads: its inputs and its mapping. */
    private static VirtualTableCatalog.Compiled synthetic(final Set<String> inputs,
            final Map<String, Map<String, VirtualScopes.Supplied>> byInput) {
        return new VirtualTableCatalog.Compiled(null, Map.of(), List.of("name"), inputs, Set.of(),
                List.of(), new VirtualScopes.ScopedVirtualTable(byInput), Set.of());
    }

    /** An unscoped document reaches nothing, so the cap is never in its way. */
    @Test
    void anUnscopedDocumentReachesNoEntries() {
        final VirtualTableCatalog catalog = parse("""
            { "id": "plain", "type": "source", "source": "fs", "key": ["name"],
              "columns": [ {"id":"name","type":"string"} ] },
            { "id": "v", "type": "virtual", "key": ["name"],
              "pipeline": [ { "op": "filter", "input": "plain", "expr": "name != \\"\\"" } ] }""");

        assertEquals(Map.of(), catalog.refusals());
        assertEquals(0L, counted(catalog, "v"),
                "no params anywhere means no scope entries — the common case must cost nothing");
    }

    /** A diamond counts its shared member ONCE per route, which is what makes the number multiply. */
    @Test
    void oneLevelIsThreeEntriesNotTwo() {
        final VirtualTableCatalog catalog = parse(diamonds(1));

        assertEquals(3L, counted(catalog, "m0"),
                "`a0`'s boundary entry, `b0`'s literal-pinned one through the join, and the `files` "
                        + "entry `a0` composes — three, because a route is not deduplicated by table");
        assertEquals(composed(catalog, "m0"), counted(catalog, "m0"));
    }

    /**
     * The three bundled documents stay far below the cap — a STANDING guard, not a one-time check.
     *
     * <p>`publishBundled()` is `@PostConstruct` and calls `validateVirtualTables`, so a bundled
     * document over the cap is a server that will not start. That makes this the case standing between
     * the cap and a dead boot, and the reason it must not be a comment: a document that creeps toward
     * the limit should redden here rather than fail a deployment.
     *
     * <p>All three, including `dev-harness.json` — the DEFAULT (`MetadataService.DEFAULT_BUNDLED`),
     * which the `demo` profiles override. An earlier version of this measurement covered only the two
     * documents that happen to declare virtual tables, which is the wrong set: the default is the one
     * that boots when nothing says otherwise.
     */
    @Test
    void everyBundledDocumentIsFarBelowTheCap() throws Exception {
        for (final String doc : List.of("dev-harness.json", "demo.json", "demo-system.json")) {
            final String json = new String(java.util.Objects.requireNonNull(
                    getClass().getResourceAsStream("/metadata/" + doc),
                    doc + " is not on the classpath").readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            final VirtualTableCatalog catalog = VirtualTableSpecParser.parse(MAPPER.readTree(json));
            assertEquals(Map.of(), catalog.refusals(), doc + " must publish cleanly");

            final Map<String, Long> memo = new LinkedHashMap<>();
            final Set<String> over = new LinkedHashSet<>();
            catalog.virtualTables().keySet().forEach(id -> {
                if (VirtualScopeReach.reachedEntries(id, catalog.virtualTables(), memo)
                        > VirtualScopeReach.MAX_REACHED_ENTRIES / 8) {
                    over.add(id);
                }
            });
            assertEquals(Set.of(), over, doc + ": a bundled document is within an eighth of the entry"
                    + " cap. `publishBundled()` is @PostConstruct, so going over it is a server that"
                    + " will not boot — raise the cap deliberately or narrow the document");
        }
    }
}
