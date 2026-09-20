package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a scope on a served virtual table MEANS, as a comparable value (ADR-0035 §5, slice 5b).
 *
 * <p>The design gate got this wrong three times before it was right, and each wrong answer looked
 * correct: the output schema is not it, the compiled spec is not it, and "the declarations plus the
 * literals" is not it either. It is the CANONICAL COMPOSED PHYSICAL MAPPING — every physical param
 * a table reaches, and whether a literal or a named virtual param supplies it after composing the
 * whole chain.
 */
class VirtualScopeContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** `files` is scoped by `dir`, which permits only two values. */
    private static final String SOURCES = """
        { "id": "files", "type": "source", "source": "fs", "key": ["dir", "name"],
          "params": [ {"id":"dir","column":"dir","type":"string","required":true,
                       "values":["/home","/etc"]} ],
          "columns": [ {"id":"dir","type":"string"}, {"id":"name","type":"string"},
                       {"id":"size","type":"int64"} ] }""";

    private static final String SCOPED = """
        { "id": "v", "type": "virtual", "key": ["dir","name"],
          "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
          "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 0",
                          "paramMap": { "files": { "dir": {"ref": "%s"} } } } ] }""";

    private static VirtualScopeContract contractOf(final String... virtualTables) {
        final VirtualTableCatalog catalog = parse("{ \"tables\": [ " + SOURCES + ", "
                + String.join(", ", virtualTables) + " ] }");
        final Map<String, List<ScopeParam>> params = new java.util.LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> params.put(id, compiled.params()));
        params.put("files", sourceParams());
        return VirtualScopeContract.compose(catalog.virtualTables(), params::get, Set.of("files"));
    }

    private static List<ScopeParam> sourceParams() {
        return List.of(new ScopeParam("dir", "dir", "string", true, "client",
                List.of("/home", "/etc"), null));
    }

    private static VirtualTableCatalog parse(final String json) {
        try {
            return VirtualTableSpecParser.parse(MAPPER.readTree(json));
        } catch (final com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A virtual param with NO constraint feeding a constrained one WIDENS it — and this is where
     * that is caught, because translated demand never passes back through the source-side resolver.
     */
    @Test
    void aValueTheTargetDoesNotPermitIsRefused() {
        final VirtualScopeContract contract = contractOf(SCOPED.formatted("folder"));

        assertNull(contract.refuse("v", FieldMap.builder().put("folder", "/home").build()),
                "a value the source permits passes");
        final String refusal =
                contract.refuse("v", FieldMap.builder().put("folder", "/secret").build());
        assertTrue(refusal != null && refusal.contains("does not permit"), String.valueOf(refusal));
        assertTrue(refusal.contains("files"), "the refusal names the table whose rule it is");
    }

    /**
     * The REF EDGE is part of the contract, not merely its existence.
     *
     * <p>Re-pointing a map from one virtual param to another leaves the own params, the target
     * declarations, the literals and the fully-literal scopes all equal — and changes the demand of
     * every scoped subscription. A contract that compares equal across that change would let a live
     * subscription keep running against a mapping it never agreed to.
     */
    @Test
    void repointingARefChangesTheContract() {
        // Identical in every other respect — same column, same target, same declaration — and the
        // only difference is WHICH virtual param the edge names.
        final String named = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"%1$s","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 0",
                              "paramMap": { "files": { "dir": {"ref": "%1$s"} } } } ] }""";
        assertNotEquals(contractOf(named.formatted("folder")).of("v"),
                contractOf(named.formatted("other")).of("v"),
                "an edge naming a different param is a DIFFERENT contract, though everything else"
                        + " — own declaration, target declaration, literals — compares equal");
    }


    /**
     * A table's OWN param declaration is part of its contract (Codex, !395 round 2).
     *
     * <p>The contract records what a table REACHES — its targets' declarations — and for a while
     * that was all. But `ScopeResolver` validates a client's value against THIS table's own
     * `values`/`pattern` before anything is translated, so tightening one changes what a
     * subscription may hold while leaving the output schema, every reached target and every literal
     * identical. A same-schema rebuild would then fence nobody: no schema change, no contract
     * change, and a live subscription keeps holding a value the table no longer accepts.
     */
    @Test
    void aTablesOwnDeclarationIsPartOfItsContract() {
        final String own = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true%s} ],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 0",
                              "paramMap": { "files": { "dir": {"ref": "folder"} } } } ] }""";

        assertNotEquals(contractOf(own.formatted("")).of("v"),
                contractOf(own.formatted(", \"values\":[\"/home\"]")).of("v"),
                "tightening the table's OWN param is a contract change, though it reaches exactly"
                        + " the same target with exactly the same edge");
        assertEquals(contractOf(own.formatted("")).of("v"), contractOf(own.formatted("")).of("v"),
                "...and an unchanged declaration is an unchanged contract");
    }

    /** ...and the identical document twice is the same contract, or every activation fences. */
    @Test
    void anUnchangedDocumentHasAnUnchangedContract() {
        assertEquals(contractOf(SCOPED.formatted("folder")).of("v"),
                contractOf(SCOPED.formatted("folder")).of("v"));
    }


    /**
     * A literal-pinned intermediate is IN the contract of the table above it, even though nothing
     * maps it (Codex, !395).
     *
     * <p>`v1` pins `files.dir` to a literal and therefore declares no params; `v2` reads `v1` and so
     * has no map for it — slice 5a only requires a map where an input declares params. Descending
     * through the map alone leaves `v2`'s contract EMPTY, so re-pinning `v1` would fence nobody: a
     * subscriber of `v2` would keep reading a table now pinned somewhere else.
     */
    @Test
    void aLiteralPinnedIntermediateIsInTheContractAbove() {
        final String pinned = """
            { "id": "v1", "type": "virtual", "key": ["dir","name"],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 0",
                              "paramMap": { "files": { "dir": {"literal": "/home"} } } } ] }""";
        final String above = """
            { "id": "v2", "type": "virtual", "key": ["dir","name"],
              "pipeline": [ { "op": "filter", "input": "v1", "expr": "size > 1" } ] }""";
        final VirtualScopeContract contract = contractOf(pinned, above);

        assertEquals(Set.of("files"),
                contract.reached("v2").stream().map(VirtualScopeContract.Reached::table)
                        .collect(java.util.stream.Collectors.toSet()),
                "v2 reaches `files` through an intermediate nothing maps");
        assertEquals(Set.of("/home"),
                contract.reached("v2").stream().map(VirtualScopeContract.Reached::literal)
                        .collect(java.util.stream.Collectors.toSet()),
                "...at the literal the intermediate pins it to");

        // ...so re-pinning the intermediate is a contract CHANGE for the table above it.
        final String repinned = pinned.replace("/home", "/etc");
        assertNotEquals(contract.of("v2"), contractOf(repinned, above).of("v2"),
                "a re-pinned literal two levels down must fence v2's subscribers");
    }

    /**
     * A chain COMPOSES: what the leaf reaches is reached from the top, with the edge re-pointed at
     * the outer table's param. Checking only the immediate mapping would miss a tightening two
     * levels down.
     */
    @Test
    void aChainComposesToThePhysicalTargetItReaches() {
        final String inner = """
            { "id": "v1", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 0",
                              "paramMap": { "files": { "dir": {"ref": "folder"} } } } ] }""";
        final String outer = """
            { "id": "v2", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"top","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "v1", "expr": "size > 1",
                              "paramMap": { "v1": { "folder": {"ref": "top"} } } } ] }""";
        final VirtualScopeContract contract = contractOf(inner, outer);

        assertEquals(Set.of("files"),
                contract.reached("v2").stream().map(VirtualScopeContract.Reached::table)
                        .collect(java.util.stream.Collectors.toSet()),
                "v2 reaches the PHYSICAL table two levels down");
        assertEquals(Set.of("top"),
                contract.reached("v2").stream().map(VirtualScopeContract.Reached::fromParam)
                        .collect(java.util.stream.Collectors.toSet()),
                "...and the edge is re-pointed at v2's OWN param");
        // ...so the leaf's constraint is enforced from the top, which is the point of composing.
        assertNull(contract.refuse("v2", FieldMap.builder().put("top", "/etc").build()));
        assertTrue(contract.refuse("v2", FieldMap.builder().put("top", "/nope").build())
                .contains("does not permit"), "the leaf's own rule reaches the top of the chain");
    }
}
