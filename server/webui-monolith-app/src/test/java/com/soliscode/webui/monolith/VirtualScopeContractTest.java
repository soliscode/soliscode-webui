/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.transport.spi.TableScope;
import com.soliscode.webui.view.vtable.StageSpec;
import com.soliscode.webui.view.vtable.VirtualTableSpec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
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

    /** An UNPARAMETERISED physical input appears in no route, and is read by every subscription. */
    private static final String OVER_BOTH = """
        { "id": "w", "type": "virtual", "key": ["dir","name"],
          "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
          "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 0",
                          "paramMap": { "files": { "dir": {"ref": "folder"} } } },
                        { "op": "join", "right": "notes", "on": {"name":"name"},
                          "select": {"note":"note"} } ] }""";

    private static final String NOTES = """
        { "id": "notes", "type": "source", "source": "fs", "key": ["name"],
          "columns": [ {"id":"name","type":"string"}, {"id":"note","type":"string"} ] }""";

    private static final String TWO_PARAM_SOURCE = """
        { "id": "files2", "type": "source", "source": "fs", "key": ["tenant","dir","name"],
          "params": [ {"id":"tenant","column":"tenant","type":"string","required":true},
                      {"id":"dir","column":"dir","type":"string","required":true} ],
          "columns": [ {"id":"tenant","type":"string"}, {"id":"dir","type":"string"},
                       {"id":"name","type":"string"} ] }""";

    private static final String MID = """
        { "id": "mid", "type": "virtual", "key": ["tenant","dir","name"],
          "params": [ {"id":"mt","column":"tenant","type":"string","required":true},
                      {"id":"md","column":"dir","type":"string","required":true} ],
          "pipeline": [ { "op": "filter", "input": "files2", "expr": "name != \\"\\"",
                          "paramMap": { "files2": { "tenant": {"ref":"mt"}, "dir": {"ref":"md"} } } } ] }""";

    private static final String TOP = """
        { "id": "top", "type": "virtual", "key": ["tenant","dir","name"],
          "params": [ {"id":"t","column":"tenant","type":"string","required":true},
                      {"id":"d","column":"dir","type":"string","required":true} ],
          "pipeline": [ { "op": "filter", "input": "mid", "expr": "name != \\"\\"",
                          "paramMap": { "mid": { "mt": {"ref":"t"}, "md": {"ref":"d"} } } } ] }""";

    /** The same chain, but the outer table PINS one param and refs the other. */
    private static final String TOP_MIXED = """
        { "id": "topmix", "type": "virtual", "key": ["tenant","dir","name"],
          "params": [ {"id":"d","column":"dir","type":"string","required":true} ],
          "pipeline": [ { "op": "filter", "input": "mid", "expr": "name != \\"\\"",
                          "paramMap": { "mid": { "mt": {"literal":"acme"}, "md": {"ref":"d"} } } } ] }""";

    /** A THIRD level, so composition has to survive being applied twice over. */
    private static final String LOW = """
        { "id": "low", "type": "virtual", "key": ["tenant","dir","name"],
          "params": [ {"id":"lt","column":"tenant","type":"string","required":true},
                      {"id":"ld","column":"dir","type":"string","required":true} ],
          "pipeline": [ { "op": "filter", "input": "files2", "expr": "name != \\"\\"",
                          "paramMap": { "files2": { "tenant": {"ref":"lt"}, "dir": {"ref":"ld"} } } } ] }""";

    /** Compose a contract for the two-level fixtures plus {@code top}. */
    private static final String MID_OVER_LOW = """
        { "id": "mid2", "type": "virtual", "key": ["tenant","dir","name"],
          "params": [ {"id":"mt","column":"tenant","type":"string","required":true},
                      {"id":"md","column":"dir","type":"string","required":true} ],
          "pipeline": [ { "op": "filter", "input": "low", "expr": "name != \\"\\"",
                          "paramMap": { "low": { "lt": {"ref":"mt"}, "ld": {"ref":"md"} } } } ] }""";

    private static final String TOP_OVER_MID2 = """
        { "id": "top3", "type": "virtual", "key": ["tenant","dir","name"],
          "params": [ {"id":"t","column":"tenant","type":"string","required":true},
                      {"id":"d","column":"dir","type":"string","required":true} ],
          "pipeline": [ { "op": "filter", "input": "mid2", "expr": "name != \\"\\"",
                          "paramMap": { "mid2": { "mt": {"ref":"t"}, "md": {"ref":"d"} } } } ] }""";

    /** ONE outer param feeding TWO inner ones — two edges that resolve to the same value. */
    private static final String TOP_ONE_PARAM = """
        { "id": "top1", "type": "virtual", "key": ["tenant","dir","name"],
          "params": [ {"id":"both","column":"tenant","type":"string","required":true} ],
          "pipeline": [ { "op": "filter", "input": "mid", "expr": "name != \\"\\"",
                          "paramMap": { "mid": { "mt": {"ref":"both"}, "md": {"ref":"both"} } } } ] }""";

    /**
     * A two-level chain of TWO params carries BOTH of them down (#192).
     *
     * <p>Composition used to descend once per mapped PARAM and rewrite one edge per pass, so the
     * `mt` pass left every `md` edge still naming the intermediate's param and vice versa. Both sets
     * landed in the same route, the uncomposed edges resolved to nothing, and the route was
     * discarded as incomplete. The observable result was not a degraded signal but an EMPTY demand
     * set: nothing was ever asked of the physical source, so the table stayed permanently empty and
     * nothing reported why. One param worked by coincidence — one pass, nothing to pass through.
     */
    @Test
    void aTwoLevelChainWithTWOParamsComposesBothOfThem() {
        final VirtualScopeContract contract = twoLevel(TOP);

        final FieldMap scope = FieldMap.builder().put("t", "acme").put("d", "/home").build();
        final Set<TableScope> physical = contract.physicalScopes("top", scope);

        assertEquals(Set.of(new TableScope("files2", FieldMap.builder()
                        .put("tenant", "acme").put("dir", "/home").build())),
                physical,
                "a two-level chain must carry BOTH params down: " + physical);
    }

    /**
     * A literal and a ref in the SAME mapping compose together.
     *
     * <p>The mixed case is the one a per-param descent could appear to survive: the literal pass
     * pins its edge and the ref pass re-points its own, so each looks right in isolation while the
     * other edge of each pass is left naming the intermediate. Composing the whole map at once is
     * what makes the two land in one route.
     */
    @Test
    void aLiteralAndARefInTheSameMappingComposeTogether() {
        final VirtualScopeContract contract = twoLevel(TOP_MIXED);

        assertEquals(Set.of(new TableScope("files2", FieldMap.builder()
                        .put("tenant", "acme").put("dir", "/home").build())),
                contract.physicalScopes("topmix", FieldMap.builder().put("d", "/home").build()),
                "the pinned param and the supplied one must reach the source together");
    }

    /** The READ SET is composed from the same walk, so it carries both params too (slice 5c-ii). */
    @Test
    void theReadSetOfATwoLevelChainCarriesBothParams() {
        final VirtualScopeContract contract = twoLevel(TOP);
        final VirtualScopeContract.Reads reads = contract.readsOf("top",
                FieldMap.builder().put("t", "acme").put("d", "/home").build());

        assertEquals(Set.of(new TableScope("files2", FieldMap.builder()
                        .put("tenant", "acme").put("dir", "/home").build())),
                reads.scopes(), "the read set is the same composition: " + reads.scopes());
        assertTrue(reads.unresolved().isEmpty(),
                "nothing was dropped, so the data state is not unknown: " + reads.unresolved());
    }

    /**
     * Composition applied TWICE over: a three-level chain, two params wide at every level.
     *
     * <p>Depth is where a map-lookup rewrite could go wrong in a way two levels cannot show: each
     * level re-points an edge to the PARENT's param, so the level above has to find it under that
     * new name. If composition left any edge under its original name, the chain would break at the
     * second application rather than the first.
     */
    @Test
    void aTHREELevelChainComposesAtEveryLevel() {
        final VirtualTableCatalog catalog = parse("{ \"tables\": [ " + TWO_PARAM_SOURCE + ", "
                + LOW + ", " + MID_OVER_LOW + ", " + TOP_OVER_MID2 + " ] }");
        final Map<String, List<ScopeParam>> params = new java.util.LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> params.put(id, compiled.params()));
        params.put("files2", twoParamSourceParams());
        final VirtualScopeContract contract =
                VirtualScopeContract.compose(catalog.virtualTables(), params::get, Set.of("files2"));

        assertEquals(Set.of(new TableScope("files2", FieldMap.builder()
                        .put("tenant", "acme").put("dir", "/home").build())),
                contract.physicalScopes("top3",
                        FieldMap.builder().put("t", "acme").put("d", "/home").build()),
                "three levels of composition must carry both params all the way down");
    }

    /**
     * ...and the INPUT set carries every table on the way, not just the source at the bottom (#203).
     *
     * <p>The physical closure is the read set — an intermediate materialises nothing of its own, so it
     * is right that `physicalSourceClosure` drops it. It is wrong for the ROLE GATE: a
     * {@code requiredRoles} on `mid2` would gate nothing if subscribing `top3` only had to satisfy
     * `files2`, which is #203's own defect (an inert declaration) one layer up. Both sets come off the
     * same record so a reader cannot pick the wrong one by accident.
     */
    @Test
    void theINPUTSetNamesEveryTableOnTheWayDownAndTheCLOSUREOnlyTheSource() {
        final VirtualTableCatalog catalog = parse("{ \"tables\": [ " + TWO_PARAM_SOURCE + ", "
                + LOW + ", " + MID_OVER_LOW + ", " + TOP_OVER_MID2 + " ] }");
        final Map<String, List<ScopeParam>> params = new java.util.LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> params.put(id, compiled.params()));
        params.put("files2", twoParamSourceParams());
        final VirtualScopeContract contract =
                VirtualScopeContract.compose(catalog.virtualTables(), params::get, Set.of("files2"));

        assertEquals(Set.of("mid2", "low", "files2"), contract.of("top3").inputs(),
                "every table a subscription to `top3` reads, at either kind");
        assertEquals(Set.of("files2"), contract.of("top3").closure(),
                "...while the read set is the physical source alone");
        assertEquals(Set.of("files2"), contract.of("low").inputs(),
                "the bottom intermediate reads only the source");
        assertEquals(Set.of(), contract.of("files2").inputs(),
                "and a physical table reads nothing — a physical subscribe pays for no walk");
    }

    /**
     * A DIAMOND's shared intermediate, and the source beneath it, are in the input set ONCE.
     *
     * <p>Two routes reach `low`, and `files2` is reached only through it. Both must be in
     * `diamond`'s inputs or their `requiredRoles` stops being asked about, which is the species of
     * defect #203 exists to abolish — so a graph that is not a tree is pinned rather than assumed.
     *
     * <p>What this does NOT pin, because the claim turned out to be false: that the walk's set has to
     * be a PATH set. A first draft said a seen set would lose `files2` on whichever branch came
     * second. Mutation says otherwise — deleting the `remove` left this green — and the reason is that
     * every sub-walk merges into the same accumulator, so a re-walk can only reproduce what the first
     * one contributed. It is a seen set now, and the cost argument is in its javadoc.
     */
    @Test
    void aDiamondReachesTheSharedIntermediateFromBOTHRoutes() {
        final String leftBranch = """
            { "id": "l", "type": "virtual", "key": ["tenant","dir","name"],
              "params": [ {"id":"lt","column":"tenant","type":"string","required":true},
                          {"id":"ld","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "low", "expr": "name != \\"\\"",
                              "paramMap": { "low": { "lt": {"ref":"lt"}, "ld": {"ref":"ld"} } } } ] }""";
        final String rightBranch = """
            { "id": "r", "type": "virtual", "key": ["tenant","dir","name"],
              "params": [ {"id":"rt","column":"tenant","type":"string","required":true},
                          {"id":"rd","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "low", "expr": "name != \\"\\"",
                              "paramMap": { "low": { "lt": {"ref":"rt"}, "ld": {"ref":"rd"} } } } ] }""";
        final String join = """
            { "id": "diamond", "type": "virtual", "key": ["tenant","dir","name"],
              "params": [ {"id":"t","column":"tenant","type":"string","required":true},
                          {"id":"d","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "union", "inputs": ["l", "r"],
                              "paramMap": { "l": { "lt": {"ref":"t"}, "ld": {"ref":"d"} },
                                            "r": { "rt": {"ref":"t"}, "rd": {"ref":"d"} } } } ] }""";
        final VirtualTableCatalog catalog = parse("{ \"tables\": [ " + TWO_PARAM_SOURCE + ", "
                + LOW + ", " + leftBranch + ", " + rightBranch + ", " + join + " ] }");
        final Map<String, List<ScopeParam>> params = new java.util.LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> params.put(id, compiled.params()));
        params.put("files2", twoParamSourceParams());
        final VirtualScopeContract contract =
                VirtualScopeContract.compose(catalog.virtualTables(), params::get, Set.of("files2"));

        assertEquals(Set.of("l", "r", "low", "files2"), contract.of("diamond").inputs(),
                "both branches, their shared intermediate, and the source under it");
    }


    /**
     * One outer param CANNOT feed two inner params in different columns — and that is 5a's rule.
     *
     * <p>Worth pinning because it is the shape a review proposed as a composition test, and the
     * composition never sees it: a param is carried in ONE column, so an own param feeding both
     * `tenant` and `dir` has no single column to scope the merged rows by, and the pipeline is
     * refused before a contract is ever composed. The test that would have exercised two inner
     * edges sharing a {@code fromParam} is therefore a test of the REFUSAL, and recording that is
     * more useful than leaving the next reader to rediscover why the coverage gap is not one.
     */
    @Test
    void oneOuterParamCannotFeedTwoInnerParamsInDifferentColumns() {
        final IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> twoLevel(TOP_ONE_PARAM));

        assertTrue(refused.getMessage().contains("different columns"),
                "the refusal must name the reason: " + refused.getMessage());
    }

    private static List<ScopeParam> twoParamSourceParams() {
        return List.of(
                new ScopeParam("tenant", "tenant", "string", true, "client", List.of(), null, null),
                new ScopeParam("dir", "dir", "string", true, "client", List.of(), null, null));
    }

    private static VirtualScopeContract twoLevel(final String topTable) {
        final VirtualTableCatalog catalog = parse("{ \"tables\": [ " + TWO_PARAM_SOURCE + ", "
                + MID + ", " + topTable + " ] }");
        final Map<String, List<ScopeParam>> params = new java.util.LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> params.put(id, compiled.params()));
        params.put("files2", twoParamSourceParams());
        return VirtualScopeContract.compose(catalog.virtualTables(), params::get, Set.of("files2"));
    }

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
                List.of("/home", "/etc"), null, null));
    }

    private static VirtualTableCatalog parse(final String json) {
        try {
            final VirtualTableCatalog catalog =
                    VirtualTableSpecParser.parse(MAPPER.readTree(json));
            // #188 made `parse` record a refusal PER TABLE instead of throwing on the first one.
            // These cases assert "this document is refused, with this message", which is still
            // exactly what they assert — so the helper translates the new representation into the
            // old assertion rather than reshaping every call site. A test that wants to see the
            // per-table map asks the catalog directly.
            if (!catalog.refusals().isEmpty()) {
                throw new IllegalArgumentException(String.join("; ", catalog.refusals().values()));
            }
            return catalog;
        } catch (final com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The read set is the CLOSURE, not the routes — so an unparameterised input is in it.
     *
     * <p>The likeliest shape of the whole slice, and the one a routes-only read set misses entirely:
     * a pull source with no params has exactly one scope, it maps to every subscription of every
     * table above it, and it truncates like any other. Reading only the routes would leave a virtual
     * table over such a source silently whole forever.
     */
    @Test
    void anUnparameterisedInputIsREADEvenThoughNoRouteNamesIt() {
        final VirtualScopeContract contract = contractOf(NOTES, OVER_BOTH);
        final VirtualScopeContract.Reads reads =
                contract.readsOf("w", FieldMap.builder().put("folder", "/home").build());

        assertTrue(reads.scopes().contains(TableScope.unscoped("notes")),
                "an input that supplies no values is still READ: " + reads.scopes());
        assertTrue(reads.scopes().contains(new TableScope("files",
                        FieldMap.builder().put("dir", "/home").build())),
                "...and so is the routed one, at the subscription's own value: " + reads.scopes());
        assertTrue(reads.unresolved().isEmpty(), "everything resolved");
    }

    /**
     * A closure member that declares params and is reached by NO route is UNKNOWN, not absent.
     *
     * <p>M6's fail-open, and the reason the closure is the authority rather than one of two
     * contributors. Built as "the routes plus the unparameterised tables", such a member falls out
     * of BOTH halves and is silently never read — the subscription then reports itself whole while
     * a table it depends on is materialised at a scope nothing here can name.
     */
    @Test
    void aParameterisedClosureMemberWithNoRouteIsUNKNOWN() {
        final VirtualScopeContract contract = contractOf(NOTES, OVER_BOTH);
        // `notes` declares params after all — the #190 drift, where the UI server's frozen view and
        // the document disagree. It is in the closure, it is reached by no route, and it must not
        // quietly become an unscoped read.
        final VirtualScopeContract drifted = new VirtualScopeContract(contract.byTable(),
                Set.of("files", "notes"));
        final VirtualScopeContract.Reads reads =
                drifted.readsOf("w", FieldMap.builder().put("folder", "/home").build());

        assertFalse(reads.scopes().contains(TableScope.unscoped("notes")),
                "a params-declaring table must not be read UNSCOPED: " + reads.scopes());
        assertTrue(reads.unresolved().contains("notes"),
                "...it is UNKNOWN, which is what stops the subscription reporting itself whole");
    }

    /**
     * A route the subscription cannot fill is UNRESOLVED, and the read set has to SAY so.
     *
     * <p>The resolver DROPS such a route, because a partial scope is a different demand rather than
     * a narrower one — right for demand, and the fail-open direction here: a dropped route is a
     * truncated input that quietly stops participating in the aggregation, so the subscription
     * reports itself whole while a branch of its pipeline is unfed.
     *
     * <p>5a keeps this unreachable through publish — a `ref` must name a param a subscription always
     * carries — which makes that rule load-bearing for this one rather than merely adjacent. This is
     * the belt to those braces, and it is pinned because a flag nothing sets is a flag nothing
     * protects: reporting every route as resolved passed the entire suite until this existed.
     */
    @Test
    void aRouteTheSubscriptionCannotFILLIsReportedUnresolved() {
        final VirtualScopeContract contract = contractOf(NOTES, OVER_BOTH);

        final VirtualScopeContract.Reads supplied =
                contract.readsOf("w", FieldMap.builder().put("folder", "/home").build());
        assertTrue(supplied.unresolved().isEmpty(), "the value is there, so nothing was dropped");

        // The same table, subscribed with no value for `folder`: `files` is reached by a `ref` that
        // resolves to nothing, so its route is dropped.
        final VirtualScopeContract.Reads missing = contract.readsOf("w", FieldMap.empty());
        assertFalse(missing.unresolved().isEmpty(),
                "a dropped route must be reported, not silently removed from the read set");
        assertFalse(missing.scopes().stream().anyMatch(scope -> "files".equals(scope.tableId())),
                "...and it really was dropped: " + missing.scopes());
        assertTrue(missing.scopes().contains(TableScope.unscoped("notes")),
                "the unparameterised member is unaffected — it needed no value");
    }

    /** A table that is not served reaches nothing, so a scope on it names no physical read. */
    @Test
    void aTableTheContractDoesNotServeReadsNothing() {
        final VirtualScopeContract contract = contractOf(NOTES, OVER_BOTH);
        final VirtualScopeContract.Reads reads = contract.readsOf("ghost", FieldMap.empty());

        assertTrue(reads.scopes().isEmpty(), "nothing is reached");
        assertTrue(reads.unresolved().isEmpty(),
                "and nothing was DROPPED either — it simply reaches nothing");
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
     * A subscription's scope becomes the PHYSICAL scopes it implies (ADR-0035 §5, slice 5b).
     *
     * <p>The contract already records, per physical param, either the literal pinned to it or the
     * virtual param that supplies it after full composition. Demand is that same knowledge with a
     * subscription's values substituted in — which is why there is no separate translator to keep in
     * step with the contract it would have to agree with.
     */
    @Test
    void aScopeTranslatesToThePhysicalScopesItImplies() {
        final VirtualScopeContract contract = contractOf(SCOPED.formatted("folder"));

        assertEquals(Set.of(new TableScope("files",
                        FieldMap.builder().put("dir", "/home").build())),
                contract.physicalScopes("v", FieldMap.builder().put("folder", "/home").build()),
                "the subscription's value reaches the SOURCE under the source's own param name");
    }

    /**
     * A physical table one param short is not demanded at all.
     *
     * <p>A partial scope is not a narrower demand, it is a different one, and an adapter handed a
     * scope missing a param reads whatever that absence means to it — the fail-open direction. 5a
     * makes this unreachable (a `ref` must name a param a subscription always carries), so it is
     * the belt to those braces, and it fails CLOSED.
     */
    @Test
    void anIncompleteScopeDemandsNothing() {
        assertEquals(Set.of(), contractOf(SCOPED.formatted("folder"))
                        .physicalScopes("v", FieldMap.builder().build()),
                "no value for the param means no demand, not an unscoped one");

        // The case the guard is actually FOR: a table with two params, one of them resolved. A
        // partial scope is not a narrower demand, it is a different one — and dropping the missing
        // entry would publish `{tenant: acme}` for a source that also scopes by `dir`, which is
        // every directory of that tenant.
        final String twoParams = """
            { "id": "vault", "type": "source", "source": "fs", "key": ["tenant","dir"],
              "params": [ {"id":"tenant","column":"tenant","type":"string","required":true},
                          {"id":"dir","column":"dir","type":"string","required":true} ],
              "columns": [ {"id":"tenant","type":"string"}, {"id":"dir","type":"string"} ] }""";
        final String over = """
            , { "id": "v2", "type": "virtual", "key": ["tenant","dir"],
                "params": [ {"id":"t","column":"tenant","type":"string","required":true},
                            {"id":"d","column":"dir","type":"string","required":true} ],
                "pipeline": [ { "op": "filter", "input": "vault", "expr": "dir != ''",
                                "paramMap": { "vault": { "tenant": {"ref": "t"},
                                                         "dir": {"ref": "d"} } } } ] } ] }""";
        final VirtualTableCatalog catalog =
                parse("{ \"tables\": [ " + SOURCES + ", " + twoParams + over);
        final java.util.Map<String, List<ScopeParam>> params = new java.util.LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> params.put(id, compiled.params()));
        params.put("vault", List.of(
                new ScopeParam("tenant", "tenant", "string", true, "client", List.of(), null, null),
                new ScopeParam("dir", "dir", "string", true, "client", List.of(), null, null)));
        final VirtualScopeContract two =
                VirtualScopeContract.compose(catalog.virtualTables(), params::get, Set.of("vault"));

        assertEquals(Set.of(), two.physicalScopes("v2", FieldMap.builder().put("t", "acme").build()),
                "one param short demands NOTHING, not the half that resolved");
        assertEquals(1, two.physicalScopes("v2",
                        FieldMap.builder().put("t", "acme").put("d", "/home").build()).size(),
                "...and both present demands the one whole scope");
    }




    /**
     * An INTERMEDIATE's own declaration is a boundary too (§6: "at every virtual boundary").
     *
     * <p>5b-ii applied `permits` to the physical target and stopped there. But a table that declares
     * `values: ["/home"]` is saying its rows make no sense for anything else, and a parent mapping an
     * unconstrained param straight through it would serve exactly that — the constraint would be
     * live for anyone subscribing to the intermediate directly and dead for everyone reaching it
     * from above. Found by a test written for something else.
     */
    @Test
    void anIntermediatesOwnConstraintIsEnforcedFromAbove() {
        final String inner = """
            { "id": "l", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"f","column":"dir","type":"string","required":true,
                           "values":["/home"]} ],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 0",
                              "paramMap": { "files": { "dir": {"ref": "f"} } } } ] }""";
        final String outer = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"top","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "l", "expr": "size > 1",
                              "paramMap": { "l": { "f": {"ref": "top"} } } } ] }""";
        final VirtualScopeContract contract = contractOf(inner, outer);

        // `/etc` satisfies `v` (unconstrained) and `files` (which permits it) — and NOT `l`.
        final String refusal = contract.refuse("v", FieldMap.builder().put("top", "/etc").build());
        assertTrue(refusal != null && refusal.contains("does not permit"), String.valueOf(refusal));
        assertNull(contract.refuse("v", FieldMap.builder().put("top", "/home").build()),
                "...and the value every level permits passes");

        // The intermediate is a CHECKPOINT, not a demand: nothing is demanded of `l` itself.
        assertEquals(Set.of("files"),
                contract.physicalScopes("v", FieldMap.builder().put("top", "/home").build())
                        .stream().map(TableScope::tableId)
                        .collect(java.util.stream.Collectors.toSet()),
                "demand is expressed in PHYSICAL tables; an intermediate only constrains");
    }

    /**
     * Renaming an intermediate is not a contract change (Codex, !396 round 2).
     *
     * <p>The route exists so two paths to one physical table stay two scopes — the PARTITION matters
     * — but the ids it is spelled from do not. After a rename `physicalScopes` and `refuse` return
     * exactly what they did, so fencing would drop every subscriber of the table above for a
     * cosmetic edit. The comparison is over the partition with the labels projected out.
     */
    @Test
    void renamingAnIntermediateIsNotAContractChange() {
        final String inner = """
            { "id": "%1$s", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"f","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 0",
                              "paramMap": { "files": { "dir": {"ref": "f"} } } } ] }""";
        final String outer = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"top","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "%1$s", "expr": "size > 1",
                              "paramMap": { "%1$s": { "f": {"ref": "top"} } } } ] }""";

        assertEquals(contractOf(inner.formatted("l"), outer.formatted("l")).of("v"),
                contractOf(inner.formatted("left"), outer.formatted("left")).of("v"),
                "the same meaning by another name must not fence every subscriber of `v`");

        // ...and a real change to the same shape still is one: re-pinning the leaf's target.
        final String tightened = inner.formatted("l")
                .replace("\"required\":true", "\"required\":true,\"values\":[\"/home\"]");
        assertNotEquals(contractOf(inner.formatted("l"), outer.formatted("l")).of("v"),
                contractOf(tightened, outer.formatted("l")).of("v"),
                "a tightened declaration two levels down still fences");
    }

    /**
     * A CYCLE terminates, which the memo nearly broke (#234, MR review round 1).
     *
     * <p>Before the memo, `reach` threaded ONE path set through its own recursion, so `a → b → a` cut
     * on the repeat. It no longer recurses into itself — every descent goes through `canonicalReach` —
     * and a memo entry is only written once a walk returns, so the second ask for `a` found nothing and
     * descended again. The first draft left the old guard inside `reach`, where it had become dead code
     * that could not fire, while its javadoc claimed it still cut. The guard is now the explicit DFS
     * stack in `canonicalReach`, and this is the test that was missing: the parser refuses cycles, so no
     * DOCUMENT can reach it, but a catalog can be built by hand — and a termination claim with nothing
     * able to exercise it is how the regression got written in the first place.
     */
    @Test
    void aCyclicCatalogTerminatesInsteadOfExhaustingTheStack() {
        final Map<String, VirtualTableCatalog.Compiled> cyclic = new java.util.LinkedHashMap<>();
        cyclic.put("a", compiled("a", "b"));
        cyclic.put("b", compiled("b", "a"));

        final VirtualScopeContract contract = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> VirtualScopeContract.compose(cyclic, id -> List.of(), Set.of()));

        assertEquals(Set.of(), contract.of("a").reached(), "cut, exactly as the old path set did");
        assertEquals(Set.of("b", "a"), contract.of("a").inputs(),
                "and the closure walk — which has always had its own seen set — still answers");
    }

    /** A hand-built catalog entry reading one input, for shapes the parser refuses to produce. */
    private static VirtualTableCatalog.Compiled compiled(final String id, final String input) {
        return new VirtualTableCatalog.Compiled(
                new VirtualTableSpec(id, input, List.of(new StageSpec.Filter("true"))),
                Map.of("name", FieldType.STRING), List.of("name"), Set.of(input), Set.of(),
                List.of(), new VirtualScopes.ScopedVirtualTable(Map.of()), Set.of());
    }

    /**
     * A CHAIN of diamonds composes in linear time, and this is the test #234 exists for.
     *
     * <p>`reach` distinguishes routes, so it carries a PATH set and every diamond doubled the walks of
     * everything beneath it. This document carries no params at all, so its contract is EMPTY — the walk
     * was pure waste, and at 22 diamonds (66 tables) it did not finish in ten seconds on the activation
     * path, on an operator-supplied document. Memoizing the sub-walk per table makes the work
     * proportional to the graph plus the output, and here the output is nothing.
     *
     * <p>Written during #203 and deliberately NOT merged there: the cost it measured belonged to this
     * function, not to that change, and attributing it was the point (stubbing the `reach` argument in
     * `compose` made the same document instant). What it does NOT cover is a document whose OUTPUT is
     * exponential — measured at 49,149 routes for 43 tables and filed as #236, because bounding that is
     * a refusal rather than an optimisation.
     *
     * <p>PREEMPTIVE, because a plain {@code @Timeout} checks the clock only after the body returns:
     * against the un-memoized walk it would hang the build rather than fail it.
     */
    @Test
    void aDeepChainOfDiamondsComposesInLinearTime() {
        final int diamonds = 24;
        final StringBuilder tables = new StringBuilder(NOTES);
        for (int level = 0; level < diamonds; level++) {
            final String below = level + 1 == diamonds ? "notes" : "m" + (level + 1);
            for (final String side : List.of("a", "b")) {
                tables.append(", { \"id\": \"").append(side).append(level)
                        .append("\", \"type\": \"virtual\", \"key\": [\"name\"],")
                        .append(" \"pipeline\": [ { \"op\": \"filter\", \"input\": \"")
                        .append(below).append("\", \"expr\": \"true\" } ] }");
            }
            tables.append(", { \"id\": \"m").append(level)
                    .append("\", \"type\": \"virtual\", \"key\": [\"name\"],")
                    .append(" \"pipeline\": [ { \"op\": \"union\", \"inputs\": [\"a")
                    .append(level).append("\", \"b").append(level).append("\"] } ] }");
        }
        final VirtualTableCatalog catalog = parse("{ \"tables\": [ " + tables + " ] }");
        final Map<String, List<ScopeParam>> params = new java.util.LinkedHashMap<>();
        catalog.virtualTables().forEach((id, compiled) -> params.put(id, compiled.params()));
        params.put("notes", List.of());

        final VirtualScopeContract contract = assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> VirtualScopeContract.compose(catalog.virtualTables(), params::get,
                        Set.of("notes")));

        assertEquals(Set.of(), contract.of("m0").reached(),
                "no params anywhere, so the contract is empty — the walk was the entire cost");
        assertEquals(3 * diamonds, contract.of("m0").inputs().size(),
                "and every table in the lattice is still read, counted once");
    }

    /**
     * Two routes through the SAME virtual intermediate stay two scopes (#234).
     *
     * <p>The diamond below this one shares a PHYSICAL table, which has no sub-walk to share — so it
     * cannot tell whether a memoized sub-walk is re-prefixed per route. This one shares `low`, a virtual
     * intermediate whose walk IS memoized: `l` maps its param by `ref` and `r` pins it by `literal`, so
     * the two routes to `files` differ by nothing except the path they were walked under. An
     * implementation that reuses `low`'s canonical path verbatim collapses them into one
     * (`files via low/files`) and silently drops a demand — which is the defect !396 installed the
     * route partition to prevent, reachable again through the memo.
     */
    @Test
    void twoRoutesThroughOneMemoizedIntermediateStayTwoScopes() {
        final String low = """
            { "id": "low", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"lowf","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 0",
                              "paramMap": { "files": { "dir": {"ref": "lowf"} } } } ] }""";
        final String mine = """
            { "id": "l", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"lf","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "low", "expr": "size > 0",
                              "paramMap": { "low": { "lowf": {"ref": "lf"} } } } ] }""";
        final String reference = """
            { "id": "r", "type": "virtual", "key": ["dir","name"],
              "pipeline": [ { "op": "filter", "input": "low", "expr": "size > 1",
                              "paramMap": { "low": { "lowf": {"literal": "/etc"} } } } ] }""";
        final String top = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"a","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "l", "expr": "size > 0",
                  "paramMap": { "l": { "lf": {"ref": "a"} } } },
                { "op": "join", "right": "r", "on": {"name":"name"},
                  "select": {"other":"size"} } ] }""";
        final VirtualScopeContract contract = contractOf(low, mine, reference, top);

        assertEquals(Set.of(
                        new TableScope("files", FieldMap.builder().put("dir", "/home").build()),
                        new TableScope("files", FieldMap.builder().put("dir", "/etc").build())),
                contract.physicalScopes("v", FieldMap.builder().put("a", "/home").build()),
                "one memoized walk of `low`, re-prefixed per route: two scopes, not one");
    }

    /**
     * A DIAMOND reaches one physical table by two routes, and that is TWO scopes (Codex, !396).
     *
     * <p>`v` reads its own scoped view of `files` and joins a FIXED slice of the same source — a
     * reference set every scope is compared against. Keying the grouping by table id merged the two:
     * one value won and the other demand vanished, so whichever lost was never fed. And the
     * "incomplete" mark was table-wide, so one unresolved route could suppress its complete sibling.
     * The grouping is by ROUTE — what reached this table, by which path.
     *
     * <p>Note which diamonds are even expressible: two REF routes to one column are refused by 5a,
     * because both surface in one output column and a table cannot carry two values there. A ref
     * route beside a literal-pinned one is the shape that reaches this code.
     */
    @Test
    void aDiamondDemandsOneScopePerROUTE() {
        final String mine = """
            { "id": "l", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"lf","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 0",
                              "paramMap": { "files": { "dir": {"ref": "lf"} } } } ] }""";
        final String reference = """
            { "id": "r", "type": "virtual", "key": ["dir","name"],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 1",
                              "paramMap": { "files": { "dir": {"literal": "/etc"} } } } ] }""";
        final String top = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"a","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "l", "expr": "size > 0",
                  "paramMap": { "l": { "lf": {"ref": "a"} } } },
                { "op": "join", "right": "r", "on": {"name":"name"},
                  "select": {"other":"size"} } ] }""";
        final VirtualScopeContract contract = contractOf(mine, reference, top);

        assertEquals(Set.of(
                        new TableScope("files", FieldMap.builder().put("dir", "/home").build()),
                        new TableScope("files", FieldMap.builder().put("dir", "/etc").build())),
                contract.physicalScopes("v", FieldMap.builder().put("a", "/home").build()),
                "both routes to `files` are demanded; merging them drops one silently");
    }

    /**
     * A wholly-literal chain is a scope METADATA can name — and must, because nothing else will.
     *
     * <p>A virtual table whose inputs are all pinned declares no params, so no subscription ever
     * carries a scope for it. Without this bucket its inputs are never fed and its output is
     * permanently empty: a table that publishes, reconciles, serves, and shows nothing.
     */
    @Test
    void aWhollyLiteralChainIsAFixedScopeMetadataCanName() {
        final String pinned = """
            { "id": "v1", "type": "virtual", "key": ["dir","name"],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 0",
                              "paramMap": { "files": { "dir": {"literal": "/home"} } } } ] }""";

        assertEquals(Set.of(new TableScope("files", FieldMap.builder().put("dir", "/home").build())),
                contractOf(pinned).fixedScopes(),
                "metadata demands the pinned scope outright");

        // ...and a ref-mapped one is NOT fixed: metadata has no value to put in it.
        assertEquals(Set.of(), contractOf(SCOPED.formatted("folder")).fixedScopes(),
                "a ref leaves nothing metadata can name");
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
                contract.reached("v2").stream().filter(VirtualScopeContract.Reached::physical)
                        .map(VirtualScopeContract.Reached::table)
                        .collect(java.util.stream.Collectors.toSet()),
                "v2 reaches the PHYSICAL table two levels down");
        assertEquals(Set.of("top"),
                contract.reached("v2").stream().map(VirtualScopeContract.Reached::fromParam)
                        .collect(java.util.stream.Collectors.toSet()),
                "...and every edge, at every level, is re-pointed at v2's OWN param");
        // ...so the leaf's constraint is enforced from the top, which is the point of composing.
        assertNull(contract.refuse("v2", FieldMap.builder().put("top", "/etc").build()));
        assertTrue(contract.refuse("v2", FieldMap.builder().put("top", "/nope").build())
                .contains("does not permit"), "the leaf's own rule reaches the top of the chain");
    }

    /**
     * An entry with neither a literal nor a {@code fromParam} has no value, so its route is dropped as
     * incomplete and a sibling route to the same table still resolves. {@code VirtualScopes.Supplied}
     * says exactly one is set; nothing enforces it, so {@code resolve} checks rather than relies on it.
     */
    @Test
    void anEntryWithNeitherALiteralNorAParamIsAnIncompleteRoute() {
        final ScopeParam dir = new ScopeParam("dir", "dir", "string", true, "", List.of(), null, null);
        final VirtualScopeContract.Reached good =
                new VirtualScopeContract.Reached("files", "dir", null, "folder", dir, "/a", true);
        final VirtualScopeContract.Reached empty =
                new VirtualScopeContract.Reached("files", "dir", null, null, dir, "/b", true);
        final FieldMap scope = FieldMap.builder().put("folder", "/home").build();

        final Set<TableScope> fromGood = VirtualScopeContract.physicalScopesOf(Set.of(good), scope);
        assertEquals(1, fromGood.size(), "the complete route resolves");
        assertEquals(fromGood, VirtualScopeContract.physicalScopesOf(Set.of(good, empty), scope),
                "the valueless route adds no scope and does not suppress its sibling");
        assertEquals(Set.of(), VirtualScopeContract.physicalScopesOf(Set.of(empty), scope));
    }
}
