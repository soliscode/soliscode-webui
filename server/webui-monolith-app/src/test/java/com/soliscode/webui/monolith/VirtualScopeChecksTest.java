/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.ScopeValues;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A scope travelling down a pipeline, and the rules that make that safe (ADR-0035 §5, slice 5a).
 *
 * <p>ONE virtual table instance serves every demanded scope, so its inputs' stores hold every scope
 * at once and a subscription's predicate narrows only at the very end. Everything in between is a
 * chance for two scopes to become one — and each case here is one of those chances, refused.
 */
class VirtualScopeChecksTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** `files` is scoped by `dir`; `owners` is a scope-free lookup table. */
    private static final String SOURCES = """
        { "id": "files", "type": "source", "source": "fs", "key": ["dir", "name"],
          "params": [ {"id":"dir","column":"dir","type":"string","required":true} ],
          "columns": [ {"id":"dir","type":"string"}, {"id":"name","type":"string"},
                       {"id":"owner","type":"string"}, {"id":"size","type":"int64"} ] },
        { "id": "owners", "type": "source", "source": "ldap", "key": ["owner"],
          "columns": [ {"id":"owner","type":"string"}, {"id":"team","type":"string"} ] }""";


    /** A source whose only param is OPTIONAL and plain `client` — neither required nor principal. */
    private static final String OPTIONAL_CLIENT =
            "{ \"id\": \"loose\", \"type\": \"source\", \"source\": \"fs\","
                    + " \"key\": [\"room\",\"id\"],"
                    + " \"params\": [ {\"id\":\"room\",\"column\":\"room\",\"type\":\"string\"} ],"
                    + " \"columns\": [ {\"id\":\"room\",\"type\":\"string\"},"
                    + " {\"id\":\"id\",\"type\":\"string\"} ] }";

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

    private static String refused(final String json) {
        return assertThrows(IllegalArgumentException.class, () -> parse(json)).getMessage();
    }

    private static String app(final String virtualTable) {
        return "{ \"tables\": [ " + SOURCES + ", " + virtualTable + " ] }";
    }

    @Test
    void aScopeTravelsToTheSourceItCameFrom() {
        final VirtualTableCatalog catalog = parse(app("""
            { "id": "big-files", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 1000",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } } ] }"""));

        // The names differ on purpose — that is why this is a map and not inheritance. Translating
        // a scope into the PHYSICAL demand it becomes is the next slice's; what 5a owns is this,
        // the compiled map, one input at a time.
        final Map<String, FieldMap> inputs = catalog.virtualTables().get("big-files").scopes()
                .inputScopes(FieldMap.builder().put("folder", "/home").build());

        assertEquals(Map.of("files", FieldMap.builder().put("dir", "/home").build()), inputs,
                "the subscription's scope must reach the input under the INPUT's own param name");
    }

    @Test
    void aParamMustNameAColumnThePipelineEmitsAndKeys() {
        assertTrue(refused(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"nosuch","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 1",
                              "paramMap": { "files": { "dir": {"ref": "folder"} } } } ] }"""))
                .contains("does not emit"),
                "a param naming a column nobody emits is a table that cannot be scoped");

        // Emitted but NOT in the key: an aggregate drops the param column and a derive puts the NAME
        // back. The column is there, the identity is not — two directories' rows would carry the same
        // key and merge, which is §3's invariant one level up.
        final String reAdded = refused(app("""
            { "id": "v", "type": "virtual", "key": ["name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 1",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } },
                { "op": "aggregate", "groupBy": ["name"],
                  "aggregates": [ {"id":"size","fn":"sum","of":"size"} ] },
                { "op": "derive", "columns": [ {"id":"dir","type":"string","expr":"'fixed'"} ] } ] }"""));
        assertTrue(reAdded.contains("not in the key"), reAdded);
    }

    /**
     * A param's declared COLUMN must be the one the pipeline actually carries it in (ADR §5).
     *
     * <p>Rule 1 only asks that the declared column be emitted and keyed — which ANY key column
     * satisfies. So `param folder → column name` over an input scoped by `dir` passed everything:
     * the demand goes out on `dir` and the subscription predicate narrows on `name`, two unrelated
     * columns. An aggregate grouped by `name` then folds two directories into one row — the failure
     * §5 names first and says needs no separate check *because this rule holds*.
     */
    @Test
    void aParamsDeclaredColumnMustBeTheOneThePipelineCARRIESItIn() {
        final String folded = refused(app("""
            { "id": "v", "type": "virtual", "key": ["name"],
              "params": [ {"id":"folder","column":"name","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } },
                { "op": "aggregate", "groupBy": ["name"],
                  "aggregates": [ {"id":"n","fn":"count"} ] } ] }"""));
        assertTrue(folded.contains("the pipeline carries it in 'dir'"), folded);

        // ...and a param no map carries at all demands nothing: it would only filter a column.
        final String orphan = refused(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true},
                          {"id":"who","column":"owner","type":"string"} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } } ] }"""));
        assertTrue(orphan.contains("param 'who' is carried by no column"), orphan);
    }

    /**
     * A virtual param's declared TYPE must match the column it names.
     *
     * <p>Publish checks this for a source table against its declared `columns`; a virtual table has
     * none to check against until its pipeline is compiled. Unchecked it fails the silent way — a
     * Long scope never equals a String column, so the panel is empty and stays empty.
     */
    @Test
    void aVirtualParamsTypeMustMatchItsColumn() {
        final String message = refused(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"int64","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } } ] }"""));
        assertTrue(message.contains("is declared int64 but column 'dir' is string"), message);
    }

    /**
     * A carrier is a column NAME, and a name can be dropped and re-created (Codex/stand-in, round 6).
     *
     * <p>An `aggregate` grouped by `name` drops the param's column, a `derive` builds a new column
     * with the same NAME out of `name`, and a second `aggregate` keys on that. Checking the carrier
     * only at the end then finds the declared column present and keyed — a fiction — while the
     * demand still goes out on the real `dir` and the first aggregate has already summed two
     * directories into one row. Exactly the failure §5 names first, reached by putting the name back.
     */
    @Test
    void aDroppedScopeColumnCannotBeREBUILTUnderTheSameName() {
        final String rebuilt = refused(app("""
            { "id": "v", "type": "virtual", "key": ["dir"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } },
                { "op": "aggregate", "groupBy": ["name"],
                  "aggregates": [ {"id":"total","fn":"sum","of":"size"} ] },
                { "op": "derive", "columns": [ {"id":"dir","type":"string","expr":"name"} ] },
                { "op": "aggregate", "groupBy": ["dir"],
                  "aggregates": [ {"id":"t2","fn":"sum","of":"total"} ] } ] }"""));
        // Refused at the stage that breaks it, not inferred from the output schema.
        assertTrue(rebuilt.contains("aggregates away 'dir'"), rebuilt);

        // A derive that REBINDS the carrier column, where no existing guard covers it: a carrier
        // that arrived through a join's `select` is not a KEY column, so the parser's
        // "derived column overwrites a key column" rule never fires on it.
        final String extra = """
            { "id": "dirs", "type": "source", "source": "fs", "key": ["label"],
              "columns": [ {"id":"label","type":"string"} ] },
            { "id": "sizes", "type": "source", "source": "fs", "key": ["folder","name"],
              "params": [ {"id":"d","column":"folder","type":"string","required":true} ],
              "columns": [ {"id":"folder","type":"string"}, {"id":"name","type":"string"},
                           {"id":"bytes","type":"int64"} ] }""";
        final String rebound = refused("{ \"tables\": [ " + SOURCES + ", " + extra + """
            , { "id": "v", "type": "virtual", "key": ["folder"],
                "params": [ {"id":"f","column":"folder","type":"string","required":true} ],
                "pipeline": [
                  { "op": "filter", "input": "dirs", "expr": "label != ''" },
                  { "op": "join", "right": "sizes", "on": {"label":"name"},
                    "select": {"folder":"folder"},
                    "paramMap": { "sizes": { "d": {"ref": "f"} } } },
                  { "op": "derive", "columns": [ {"id":"folder","type":"string","expr":"label"} ] },
                  { "op": "aggregate", "groupBy": ["folder"],
                    "aggregates": [ {"id":"n","fn":"count"} ] } ] } ] }""");
        assertTrue(rebound.contains("derives 'folder'"), rebound);

        // ...and an aggregate that DOES group by the carrier is fine, which is the accept direction
        // the rule has to leave open.
        parse(app("""
            { "id": "v", "type": "virtual", "key": ["dir"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } },
                { "op": "aggregate", "groupBy": ["dir"],
                  "aggregates": [ {"id":"total","fn":"sum","of":"size"} ] } ] }"""));
    }

    /**
     * A join's `select` writes a column exactly as a `derive` does (round 7).
     *
     * <p>The stage walk covered `aggregate` and `derive` and stopped at three operators. It is
     * four: `select` does `schema.put(out, ...)`, so a `project` can drop the real carrier and the
     * NEXT join's `select` can re-create its NAME out of an unrelated table's column. Every rule
     * then agrees on the fiction — emitted, typed, keyed, grouped-by and carried — while the demand
     * still goes to the original source on the original column. With `principal` params that is one
     * tenant's rows reaching another wherever the unrelated column happens to match.
     */
    @Test
    void aJoinsSELECTCannotREBINDACarriedScope() {
        final String extra = """
            { "id": "dirs", "type": "source", "source": "fs", "key": ["label"],
              "columns": [ {"id":"label","type":"string"} ] },
            { "id": "sizes", "type": "source", "source": "fs", "key": ["folder","name"],
              "params": [ {"id":"d","column":"folder","type":"string","required":true} ],
              "columns": [ {"id":"folder","type":"string"}, {"id":"name","type":"string"},
                           {"id":"bytes","type":"int64"} ] },
            { "id": "zones", "type": "source", "source": "fs", "key": ["oname"],
              "columns": [ {"id":"oname","type":"string"}, {"id":"zone","type":"string"} ] }""";
        final String head = """
            , { "id": "v", "type": "virtual", "key": ["folder"],
                "params": [ {"id":"f","column":"folder","type":"string","required":true} ],
                "pipeline": [
                  { "op": "filter", "input": "dirs", "expr": "label != ''" },
                  { "op": "join", "right": "sizes", "on": {"label":"name"},
                    "select": {"folder":"folder"},
                    "paramMap": { "sizes": { "d": {"ref": "f"} } } },""";
        final String tail = """
                  { "op": "join", "right": "zones", "on": {"label":"oname"},
                    "select": {"folder":"zone"} },
                  { "op": "aggregate", "groupBy": ["folder"],
                    "aggregates": [ {"id":"n","fn":"count"} ] } ] } ] }""";

        // A PROJECT narrows the real carrier out, so the second join's `select` is free to
        // re-create the NAME from an unrelated table. Refused at the project — forgetting the claim
        // there would also silence the aggregate and join rules for every stage after it.
        final String dropped = refused("{ \"tables\": [ " + SOURCES + ", " + extra + head
                + " { \"op\": \"project\", \"columns\": [\"label\"] }," + tail);
        assertTrue(dropped.contains("projects away 'folder'"), dropped);

        // A select that overwrites a LIVE carrier needs no rule here: its column is in the schema,
        // so the pipeline factory already refuses the collision. That is why the escape above needs
        // a PROJECT — dropping the column is what makes the name free to re-create.
        final String collides =
                refused("{ \"tables\": [ " + SOURCES + ", " + extra + head + tail);
        assertTrue(collides.contains("collides with an existing column"), collides);
    }

    /**
     * Inserting ONE `project` stage must not turn a refusal into an acceptance (round 8).
     *
     * <p>Merely forgetting the carrier at a project forgets every rule that READS it: the aggregate
     * rule and the join rule go quiet for the rest of the pipeline, and a later join re-seeds the
     * carrier from a second scoped input — so rule 4c, the last one standing, finds the param
     * carried in its declared column and agrees. The accepted document sums `size` across every
     * demanded directory and then labels each merged group with a `folder` from an arbitrary
     * `sizes` row, which the per-subscription predicate hands to whoever that name matches. With
     * `principal` params it is one tenant's amounts inside another tenant's group.
     *
     * <p>So the two documents here differ by exactly one stage, and BOTH are refused.
     */
    @Test
    void oneProjectStageCannotTurnARefusalIntoAnAcceptance() {
        final String sizes = """
            { "id": "sizes", "type": "source", "source": "fs", "key": ["folder","name"],
              "params": [ {"id":"d","column":"folder","type":"string","required":true} ],
              "columns": [ {"id":"folder","type":"string"}, {"id":"name","type":"string"},
                           {"id":"bytes","type":"int64"} ] }""";
        final String pipeline = """
            , { "id": "v", "type": "virtual", "key": ["folder"],
                "params": [ {"id":"f","column":"folder","type":"string","required":true} ],
                "pipeline": [
                  { "op": "filter", "input": "files", "expr": "size > 0",
                    "paramMap": { "files": { "dir": {"ref": "f"} } } },
                  %s
                  { "op": "aggregate", "groupBy": ["name"],
                    "aggregates": [ {"id":"total","fn":"sum","of":"size"} ] },
                  { "op": "join", "right": "sizes", "on": {"name":"name"},
                    "select": {"folder":"folder"},
                    "paramMap": { "sizes": { "d": {"ref": "f"} } } },
                  { "op": "aggregate", "groupBy": ["folder"],
                    "aggregates": [ {"id":"n","fn":"count"} ] } ] } ] }""";

        // Without the project: the aggregate rule sees the carrier and refuses.
        final String direct = refused(
                "{ \"tables\": [ " + SOURCES + ", " + sizes + pipeline.formatted(""));
        assertTrue(direct.contains("aggregates away 'dir'"), direct);

        // With it: refused at the PROJECT, so the rules downstream never have to be right about a
        // scope that is no longer there.
        final String projected = refused("{ \"tables\": [ " + SOURCES + ", " + sizes
                + pipeline.formatted("{ \"op\": \"project\", \"columns\": [\"name\",\"size\"] },"));
        assertTrue(projected.contains("projects away 'dir'"), projected);
    }

    /**
     * The ACCEPT direction of the stage rules — the half a false positive would break.
     *
     * <p>Every refusal here has a shape that must still reconcile, and without pinning them a rule
     * that refuses EVERY project, or every derive, in any scoped pipeline passes the whole suite.
     * That is the same unobserved-half failure this slice has paid for repeatedly, pointed the
     * other way: a spurious refusal breaks working pipelines and no test sees it.
     */
    @Test
    void theStageRulesLeaveLegitimatePipelinesAlone() {
        // A project that KEEPS the carrier column.
        parse(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } },
                { "op": "project", "columns": ["dir","name","size"] } ] }"""));

        // A derive that writes a column the scope does not travel in.
        parse(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } },
                { "op": "derive", "columns": [ {"id":"kb","type":"int64","expr":"size / 1024"} ] } ] }"""));

        // A project in a pipeline that declares no params at all: the rules are vacuous, not eager.
        parse(app("""
            { "id": "v", "type": "virtual", "key": ["owner"],
              "pipeline": [
                { "op": "filter", "input": "owners", "expr": "team != ''" },
                { "op": "project", "columns": ["owner"] } ] }"""));
    }

    /**
     * A literal is a compile-time constant, so the target param's own `values`/`pattern` are
     * checkable here — and must be, because the resolver enforces them on every CLIENT value and a
     * paramMap literal is a second path to the same param. Skipping it hands the source a scope its
     * own declaration says cannot exist.
     */
    @Test
    void aLiteralMustSATISFYTheTargetParamsOwnConstraints() {
        final String constrained = """
            { "id": "audit", "type": "source", "source": "fs", "key": ["env","id"],
              "params": [ {"id":"env","column":"env","type":"string","required":true,
                           "values":["prod"]} ],
              "columns": [ {"id":"env","type":"string"}, {"id":"id","type":"string"} ] }""";
        final String pipeline = """
            , { "id": "v", "type": "virtual", "key": ["env","id"],
                "pipeline": [ { "op": "filter", "input": "audit", "expr": "id != ''",
                                "paramMap": { "audit": { "env": {"literal": "%s"} } } } ] } ] }""";
        final String refusedValue = refused(
                "{ \"tables\": [ " + SOURCES + ", " + constrained + pipeline.formatted("staging"));
        assertTrue(refusedValue.contains("does not permit"), refusedValue);

        // ...and the permitted one reconciles.
        parse("{ \"tables\": [ " + SOURCES + ", " + constrained + pipeline.formatted("prod"));
    }

    @Test
    void anInputWhoseREQUIREDParamNothingSuppliesIsRefused() {
        assertTrue(refused(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 1" } ] }"""))
                .contains("declares param 'dir', which nothing supplies"),
                "the whole point: a source that needs a scope must be given one");
    }

    /**
     * Two ways rule 2's "required" reading fabricated an UNSCOPED demand.
     *
     * <p>`required` is a property of the DECLARATION, not of the value. A direct subscription gets a
     * `principal` param injected whether or not it is required, so leaving one unmapped here demands
     * the table with no scope at all — every principal's rows, which is the one thing §6 exists to
     * prevent. And symmetrically: an OPTIONAL own param feeding a REQUIRED input param means a
     * subscription that omits it demands an empty scope, the "all files" fabrication §3 refuses.
     */
    @Test
    void anUnscopedDemandCannotBeFabricatedThroughOptionality() {
        final String principalSource = """
            { "id": "mine", "type": "source", "source": "fs", "key": ["tenant","id"],
              "params": [ {"id":"tenant","column":"tenant","type":"string",
                           "provenance":"principal"} ],
              "columns": [ {"id":"tenant","type":"string"}, {"id":"id","type":"string"} ] }""";
        final String unmapped = refused("{ \"tables\": [ " + SOURCES + ", " + principalSource + """
            , { "id": "v", "type": "virtual", "key": ["tenant","id"],
                "pipeline": [ { "op": "filter", "input": "mine", "expr": "id != ''" } ] } ] }""");
        assertTrue(unmapped.contains("which nothing supplies"), unmapped);

        // The case that isolates "EVERY param, not only the required ones": an input param that is
        // OPTIONAL and plain `client`. Neither of the two reasons above applies to it, so a rule
        // keyed on required-or-principal passes it — and it demands the input with no scope just
        // the same. Nothing implements the default §1 gestures at.
        final String unmappedOptional = refused("{ \"tables\": [ " + SOURCES + ", " + OPTIONAL_CLIENT
                + ", { \"id\": \"v3\", \"type\": \"virtual\", \"key\": [\"room\",\"id\"],"
                + " \"pipeline\": [ { \"op\": \"filter\", \"input\": \"loose\","
                + " \"expr\": \"id != ''\" } ] } ] }");
        assertTrue(unmappedOptional.contains("declares param 'room', which nothing supplies"),
                unmappedOptional);

        final String optionalRef = refused(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string"} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } } ] }"""));
        assertTrue(optionalRef.contains("is supplied by 'folder', which is optional"), optionalRef);

        // ...and the same holds when the INPUT param is OPTIONAL too. Gating on the input's
        // `required` was the very property rule 2 had just stopped trusting, one side over.
        final String optionalBoth = refused("{ \"tables\": [ " + SOURCES + ", " + OPTIONAL_CLIENT
                + ", { \"id\": \"v4\", \"type\": \"virtual\", \"key\": [\"room\",\"id\"],"
                + " \"params\": [ {\"id\":\"r\",\"column\":\"room\",\"type\":\"string\"} ],"
                + " \"pipeline\": [ { \"op\": \"filter\", \"input\": \"loose\","
                + " \"expr\": \"id != ''\","
                + " \"paramMap\": { \"loose\": { \"room\": {\"ref\": \"r\"} } } } ] } ] }");
        assertTrue(optionalBoth.contains("is supplied by 'r', which is optional"), optionalBoth);

        // ...but a PRINCIPAL own param is always filled from the session, so an OPTIONAL one is
        // always there — feeding a REQUIRED input param, which is the case the rule is about.
        // Refusing it would deny on the own side the fact rule 2 asserts on the input side.
        final String requiredPrincipal = """
            { "id": "ours", "type": "source", "source": "fs", "key": ["tenant","id"],
              "params": [ {"id":"tenant","column":"tenant","type":"string","required":true,
                           "provenance":"principal"} ],
              "columns": [ {"id":"tenant","type":"string"}, {"id":"id","type":"string"} ] }""";
        parse("{ \"tables\": [ " + SOURCES + ", " + requiredPrincipal + """
            , { "id": "v2", "type": "virtual", "key": ["tenant","id"],
                "params": [ {"id":"t","column":"tenant","type":"string",
                             "provenance":"principal"} ],
                "pipeline": [ { "op": "filter", "input": "ours", "expr": "id != ''",
                                "paramMap": { "ours": { "tenant": {"ref": "t"} } } } ] } ] }""");

        // ...and a `literal`-provenance own param that carries NO value is the mirror image: there is
        // nothing for the resolver to fill it from, so even a REQUIRED one is never there. Since #187
        // that is the case of a literal declared below the metadataVersion the `value` member needs —
        // publish refuses the member below 1.21, so a valueless literal is exactly an older document.
        final String neverFilled = refused(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true,
                           "provenance":"literal"} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } } ] }"""));
        assertTrue(neverFilled.contains("carries no value"), neverFilled);
    }

    /**
     * The other half of the same rule, and the one #187 relaxes: an own `literal` param that DOES
     * carry a value is always present, so it may supply a `ref`.
     *
     * <p>`alwaysPresent` asks a runtime-presence question, not a provenance one — the distinction the
     * design gate caught. Keyed on the provenance alone this would have been allowed for the
     * valueless case above too, which is precisely where nothing fills it.
     */
    @Test
    void anOwnLiteralParamThatCarriesAValueMaySupplyARef() {
        final VirtualTableCatalog catalog = parse(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true,
                           "provenance":"literal","value":"/home"} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } } ] }"""));
        assertTrue(catalog.virtualTables().containsKey("v"),
                "a literal that carries a value is always present, so it may supply a ref (#187)");
    }

    @Test
    void aRefToAParamThisTableDoesNotDeclareIsRefused() {
        assertTrue(refused(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 1",
                              "paramMap": { "files": { "dir": {"ref": "typo"} } } } ] }"""))
                .contains("references param 'typo'"));
    }

    @Test
    void aBareStringIsNotAReference() {
        // `$dir` was the first draft's syntax. Literals are permitted, so it is both a plausible
        // reference and a plausible value — and guessing wrong would be silent.
        assertTrue(refused(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 1",
                              "paramMap": { "files": { "dir": "$folder" } } } ] }"""))
                .contains("is {\"ref\": \"<param>\"} or {\"literal\": <scalar>}"));
    }

    @Test
    void aJoinMustEquateTheColumnsCarryingTheSameParamOnBothSides() {
        // `sizes` is a second scoped table: both sides carry `dir`, under DIFFERENT column names.
        final String twoScoped = """
            { "id": "sizes", "type": "source", "source": "fs", "key": ["folder","name"],
              "params": [ {"id":"d","column":"folder","type":"string","required":true} ],
              "columns": [ {"id":"folder","type":"string"}, {"id":"name","type":"string"},
                           {"id":"bytes","type":"int64"} ] }""";
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } },
                { "op": "join", "right": "sizes", "on": {"name":"name"},
                  "select": {"bytes":"bytes"},
                  "paramMap": { "sizes": { "d": {"ref": "folder"} } } } ] }""";
        final String message = refused(
                "{ \"tables\": [ " + SOURCES + ", " + twoScoped + ", " + pipeline + " ] }");

        // Joining on `name` alone would enrich one directory's file from another directory's row of
        // the same name — no error anywhere, just a number belonging to someone else's folder.
        assertTrue(message.contains("must equate 'dir' with 'folder'"), message);
    }

    /**
     * The join rule must survive a UNION head, which names its inputs in `inputs[]` (Codex, !393).
     *
     * <p>Reading only the head's scalar `input` left the rule with an empty left side and an early
     * return, so a union of scoped inputs joined to a scoped right on `name` alone reconciled — and
     * `JoinOperator` then enriched one scope's rows from another's. That is #138's shape exactly: a
     * rule that never looked at `inputs[]`, passing because it examined nothing.
     */
    @Test
    void aUnionHeadDoesNotHideTheJoinRule() {
        final String aligned = """
            { "id": "archive", "type": "source", "source": "fs", "key": ["dir", "name"],
              "params": [ {"id":"dir","column":"dir","type":"string","required":true} ],
              "columns": [ {"id":"dir","type":"string"}, {"id":"name","type":"string"},
                           {"id":"owner","type":"string"}, {"id":"size","type":"int64"} ] },
            { "id": "tags", "type": "source", "source": "fs", "key": ["dir", "name"],
              "params": [ {"id":"dir","column":"dir","type":"string","required":true} ],
              "columns": [ {"id":"dir","type":"string"}, {"id":"name","type":"string"},
                           {"id":"tag","type":"string"} ] }""";
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "union", "inputs": ["files", "archive"],
                  "paramMap": { "files": { "dir": {"ref": "folder"} },
                                "archive": { "dir": {"ref": "folder"} } } },
                { "op": "join", "right": "tags", "on": {"name":"name"}, "select": {"tag":"tag"},
                  "paramMap": { "tags": { "dir": {"ref": "folder"} } } } ] }""";
        final String message = refused(
                "{ \"tables\": [ " + SOURCES + ", " + aligned + ", " + pipeline + " ] }");
        assertTrue(message.contains("join on 'tags' must equate 'dir' with 'dir'"), message);
    }

    /**
     * A join at the HEAD: its `right` is not part of its own LEFT.
     *
     * <p>The left of a join is the pipeline BEFORE it, so the head contributes only its `input` (or
     * a union's `inputs[]`). Folding the right in too made the head's two sides look like two union
     * members, and two members carrying one param in different columns is an error — so a perfectly
     * good join whose whole point is translating `dir` to `folder` was refused by the union rule.
     */
    @Test
    void aJoinATTheHeadDoesNotSeeItsOwnRightAsPartOfItsLeft() {
        final String twoScoped = """
            { "id": "sizes", "type": "source", "source": "fs", "key": ["folder","name"],
              "params": [ {"id":"d","column":"folder","type":"string","required":true} ],
              "columns": [ {"id":"folder","type":"string"}, {"id":"name","type":"string"},
                           {"id":"bytes","type":"int64"} ] }""";
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "join", "input": "files", "right": "sizes",
                  "on": {"dir":"folder","name":"name"}, "select": {"bytes":"bytes"},
                  "paramMap": { "files": { "dir": {"ref": "folder"} },
                                "sizes": { "d":   {"ref": "folder"} } } } ] }""";
        // The two sides carry `folder` in `dir` and in `folder`, and `on` equates them. Correct,
        // and it must RECONCILE — the head's right is the other side of this join, not a second
        // source of the left's scope.
        parse("{ \"tables\": [ " + SOURCES + ", " + twoScoped + ", " + pipeline + " ] }");
    }

    /**
     * A prior join TRANSLATES, and the rule must follow the translation (Codex, !393 round 4).
     *
     * <p>`sizes` is scoped by a param whose column is `folder`; the join equates it to the left's
     * `dir`, so from there on the column carrying the param is `dir`. Tracking the accumulated
     * TABLES instead made the next join demand `on` equate `folder` — a name the pipeline no longer
     * has — refusing a correct document. Same family as the round-3 finding: the left is the
     * pipeline, and what the pipeline carries is a COLUMN, not a list of tables.
     */
    @Test
    void aPriorJoinsTRANSLATIONIsWhatALaterJoinMustEquate() {
        final String extra = """
            { "id": "dirs", "type": "source", "source": "fs", "key": ["dir"],
              "columns": [ {"id":"dir","type":"string"}, {"id":"label","type":"string"} ] },
            { "id": "sizes", "type": "source", "source": "fs", "key": ["folder"],
              "params": [ {"id":"d","column":"folder","type":"string","required":true} ],
              "columns": [ {"id":"folder","type":"string"}, {"id":"bytes","type":"int64"} ] },
            { "id": "tags", "type": "source", "source": "fs", "key": ["dir", "name"],
              "params": [ {"id":"dir","column":"dir","type":"string","required":true} ],
              "columns": [ {"id":"dir","type":"string"}, {"id":"name","type":"string"},
                           {"id":"tag","type":"string"} ] }""";
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["dir"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "dirs", "expr": "label != ''" },
                { "op": "join", "right": "sizes", "on": {"dir":"folder"}, "select": {"bytes":"bytes"},
                  "paramMap": { "sizes": { "d": {"ref": "folder"} } } },
                { "op": "join", "right": "tags", "on": {"dir":"dir","label":"name"},
                  "select": {"tag":"tag"},
                  "paramMap": { "tags": { "dir": {"ref": "folder"} } } } ] }""";
        // `dir=dir` is the correct equality at the third stage, and this must RECONCILE.
        parse("{ \"tables\": [ " + SOURCES + ", " + extra + ", " + pipeline + " ] }");

        // ...and dropping it is still refused, naming the column the pipeline actually carries.
        final String message = refused("{ \"tables\": [ " + SOURCES + ", " + extra + ", "
                + pipeline.replace("\"on\": {\"dir\":\"dir\",\"label\":\"name\"}",
                        "\"on\": {\"label\":\"name\"}") + " ] }");
        assertTrue(message.contains("join on 'tags' must equate 'dir' with 'dir'"), message);
    }

    /**
     * A scope can also enter the pipeline through a join's `select`, not only through its `on`.
     *
     * <p>When the left does not yet carry a param, the join is unconstrained — but the right's
     * column reaches the output if `select` exposes it, and from there it is what a LATER join must
     * equate. Missing this leaves the second join comparing against nothing, which is the round-3
     * failure reached through the other door.
     */
    @Test
    void aScopeSELECTEDInFromAJoinConstrainsTheNextOne() {
        final String extra = """
            { "id": "dirs", "type": "source", "source": "fs", "key": ["label"],
              "columns": [ {"id":"label","type":"string"} ] },
            { "id": "sizes", "type": "source", "source": "fs", "key": ["folder","name"],
              "params": [ {"id":"d","column":"folder","type":"string","required":true} ],
              "columns": [ {"id":"folder","type":"string"}, {"id":"name","type":"string"},
                           {"id":"bytes","type":"int64"} ] }""";
        // An AGGREGATE is what makes this shape legal: a join keeps its LEFT's key, so a column
        // arriving through `select` is not a key column and the table could not declare a param on
        // it — until a `groupBy` makes it one.
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["folder"],
              "params": [ {"id":"f","column":"folder","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "dirs", "expr": "label != ''" },
                { "op": "join", "right": "sizes", "on": {"label":"name"},
                  "select": {"folder":"folder"},
                  "paramMap": { "sizes": { "d": {"ref": "f"} } } },
                { "op": "aggregate", "groupBy": ["folder"],
                  "aggregates": [ {"id":"n","fn":"count"} ] },
                { "op": "join", "right": "files", "on": {"n":"size"}, "select": {"own":"owner"},
                  "paramMap": { "files": { "dir": {"ref": "f"} } } } ] }""";
        // The last join's `on` does not equate the selected `folder` with `files`'s `dir`, so one
        // folder's row would take its owner from another's.
        final String message = refused(
                "{ \"tables\": [ " + SOURCES + ", " + extra + ", " + pipeline + " ] }");
        assertTrue(message.contains("must equate 'folder' with 'dir'"), message);
    }

    /**
     * A union's members must carry a param in the SAME column, or the merged rows have none.
     *
     * <p>Union output is one schema; if one member puts the scope in `dir` and another in `name`,
     * there is no single column a subscription's predicate could narrow on, and the two members'
     * scopes are indistinguishable downstream.
     */
    @Test
    void unionMembersMustCarryAParamInOneColumn() {
        final String alt = """
            { "id": "alt", "type": "source", "source": "fs", "key": ["dir", "name"],
              "params": [ {"id":"d","column":"name","type":"string","required":true} ],
              "columns": [ {"id":"dir","type":"string"}, {"id":"name","type":"string"},
                           {"id":"owner","type":"string"}, {"id":"size","type":"int64"} ] }""";
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "union", "inputs": ["files", "alt"],
                  "paramMap": { "files": { "dir": {"ref": "folder"} },
                                "alt":   { "d":   {"ref": "folder"} } } } ] }""";
        final String message = refused(
                "{ \"tables\": [ " + SOURCES + ", " + alt + ", " + pipeline + " ] }");
        assertTrue(message.contains("in different columns"), message);
    }

    /**
     * A SELF-JOIN is not exempt from the rule, and it still carries its scope onward.
     *
     * <p>"The same table at the same scope on both sides" sounds like there is nothing to cross, and
     * that reading shipped for one round. It is wrong: the two sides are independent taps of ONE
     * store, which holds every scope anyone demanded, and the per-subscription predicate narrows at
     * the very end on the LEFT's columns. A self-join on `name` alone therefore attaches an
     * arbitrary other directory's row and the predicate passes it — this rule's own failure wearing
     * a disguise, and the exemption written for it was pure fail-open.
     */
    @Test
    void aHeadSelfJoinIsNotExemptAndStillCarriesItsScopeOnward() {
        final String tags = """
            { "id": "tags", "type": "source", "source": "fs", "key": ["dir", "name"],
              "params": [ {"id":"dir","column":"dir","type":"string","required":true} ],
              "columns": [ {"id":"dir","type":"string"}, {"id":"name","type":"string"},
                           {"id":"tag","type":"string"} ] }""";
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "join", "input": "files", "right": "files", "on": {%s},
                  "select": {"peer":"owner"},
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } },
                { "op": "join", "right": "tags", "on": {%s}, "select": {"tag":"tag"},
                  "paramMap": { "tags": { "dir": {"ref": "folder"} } } } ] }""";
        final String scoped = "\"dir\":\"dir\",\"name\":\"name\"";
        final String unscoped = "\"name\":\"name\"";
        final java.util.function.BiFunction<String, String, String> doc = (head, next) ->
                "{ \"tables\": [ " + SOURCES + ", " + tags + ", "
                        + pipeline.formatted(head, next) + " ] }";

        // The self-join itself must equate the scope column...
        final String selfJoin = refused(doc.apply(unscoped, scoped));
        assertTrue(selfJoin.contains("join on 'files' must equate 'dir' with 'dir'"), selfJoin);

        // ...and having done so, the scope still constrains the NEXT join, which is the half the
        // exemption silently removed.
        final String onward = refused(doc.apply(scoped, unscoped));
        assertTrue(onward.contains("join on 'tags' must equate 'dir' with 'dir'"), onward);

        // Both equated: the document is correct and reconciles.
        parse(doc.apply(scoped, scoped));
    }

    @Test
    void aJoinAgainstAnUNSCOPEDLookupIsFine() {
        final VirtualTableCatalog catalog = parse(app("""
            { "id": "files-with-teams", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } },
                { "op": "join", "right": "owners", "on": {"owner":"owner"},
                  "select": {"team":"team"}, "paramMap": { "owners": {} } } ] }"""));

        // A side that carries no scope is a lookup table: it may enrich every scope, which is the
        // point of joining it.
        assertEquals(Set.of("files", "owners"),
                catalog.virtualTables().get("files-with-teams").physicalSourceClosure());
    }

    /**
     * A value a paramMap carries must SURVIVE the carriage, and two ways it silently does not.
     *
     * <p>Both produce the identical symptom: a scope is built, demand is placed, and no row ever
     * equals it — an empty panel with nothing in the document obviously wrong.
     */
    @Test
    void aMappingCarriesAValueAndDoesNotCONVERTOne() {
        // A ref between params of different declared types. The scope would hold a String where
        // the row carries a long, and `"17" != 17L` for the life of the subscription.
        final String mistyped = refused(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"int64","required":true} ],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 1",
                              "paramMap": { "files": { "dir": {"ref": "folder"} } } } ] }"""));
        assertTrue(mistyped.contains("it does not convert one"), mistyped);

        // A literal that is not of the target param's type, refused by the coercion the RUNTIME
        // would do rather than by a second opinion about types.
        final String badLiteral = refused(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 1",
                              "paramMap": { "files": { "dir": {"literal": true} } } } ] }"""));
        assertTrue(badLiteral.contains("which its literal"), badLiteral);
    }

    /**
     * A `decimal` literal reaches the scope as a BigDecimal, not a Double (Codex, slice 5a).
     *
     * <p>The carrier is what a scope compares on, and the declared type of the TARGET param decides
     * it — which is only knowable once the pipeline is compiled, so the syntax keeps the literal as
     * written and this step coerces it. A Double 1.50 would compare unequal to the BigDecimal
     * "1.50" a row carries, forever and quietly.
     */
    @Test
    void aLiteralTakesTheCarrierItsTARGETParamDeclares() {
        final String rated = """
            { "id": "rates", "type": "source", "source": "fx", "key": ["rate","ccy"],
              "params": [ {"id":"rate","column":"rate","type":"decimal","required":true} ],
              "columns": [ {"id":"rate","type":"decimal"}, {"id":"ccy","type":"string"} ] }""";
        final VirtualTableCatalog catalog = parse("{ \"tables\": [ " + SOURCES + ", " + rated + """
            , { "id": "v", "type": "virtual", "key": ["rate","ccy"],
                "pipeline": [ { "op": "filter", "input": "rates", "expr": "ccy != ''",
                                "paramMap": { "rates": { "rate": {"literal": "1.50"} } } } ] } ] }""");

        final Object pinned = catalog.virtualTables().get("v").scopes()
                .inputScopes(FieldMap.builder().build()).get("rates").get("rate");
        // ...and the NUMERIC form is refused, which is the half the ADR promises and the code did
        // not do: JSON parses 1.50 as a double, so the scale is gone before anything here can see
        // it, and the pinned scope would silently match no row at all (#186). It is the one literal
        // kind whose looser reading is wrong rather than merely absent.
        final String numeric = refused("{ \"tables\": [ " + SOURCES + ", " + rated + """
            , { "id": "v2", "type": "virtual", "key": ["rate","ccy"],
                "pipeline": [ { "op": "filter", "input": "rates", "expr": "ccy != ''",
                                "paramMap": { "rates": { "rate": {"literal": 1.50} } } } ] } ] }""");
        assertTrue(numeric.contains("is decimal, which its literal 1.5 is not"), numeric);

        // The literal arrives CANONICAL, not with the scale the author wrote (#186). This assertion
        // used to say the opposite, and its stated reason — "FieldMap equality is scale-sensitive" —
        // was the defect rather than the contract: it made `1.50` and `1.5` two scopes, opened the
        // source twice for one of them, and split the per-scope refresh state between them.
        assertEquals(new java.math.BigDecimal("1.5"), pinned,
                "a decimal literal is canonicalised at construction, so one logical scope is one key");

        // ...and the point of canonicalising is that the pin still matches the row it is FOR. The
        // row keeps the source's scale, because that is what the client displays, so this is the
        // half that would still be broken if only the scope had been normalised.
        assertTrue(ScopeValues.matches(new java.math.BigDecimal("1.50"), pinned),
                "a canonical pin must match a row carrying the same value at the source's scale");
        assertTrue(ScopeValues.matches(new java.math.BigDecimal("1.5000"), pinned),
                "...at any scale, since the row's is not the framework's to choose");
    }

    /**
     * An out-of-range integral literal is refused, not TRUNCATED into a real-but-wrong scope.
     *
     * <p>`asLong()` on a BigIntegerNode narrows silently, so LONG_MAX+1 arrived as a negative long
     * and `ScopeParam.exactLong` — which exists to refuse exactly this, via a BigDecimal round-trip
     * — never saw the original. It is the decimal-literal defect one type over, and reachable with
     * real data: an unsigned 64-bit id above 2^63 becomes a negative one and pins a scope nobody
     * wrote. The third time this truncation has been found in this codebase.
     */
    @Test
    void anOutOfRangeIntegralLiteralIsRefusedNotTruncated() {
        final String pids = """
            { "id": "procs", "type": "source", "source": "os", "key": ["pid","tid"],
              "params": [ {"id":"pid","column":"pid","type":"int64","required":true} ],
              "columns": [ {"id":"pid","type":"int64"}, {"id":"tid","type":"int64"} ] }""";
        final String pipeline = """
            , { "id": "v", "type": "virtual", "key": ["pid","tid"],
                "pipeline": [ { "op": "filter", "input": "procs", "expr": "tid > 0",
                                "paramMap": { "procs": { "pid": {"literal": %s} } } } ] } ] }""";

        final String tooBig = refused(
                "{ \"tables\": [ " + SOURCES + ", " + pids + pipeline.formatted("9223372036854775808"));
        assertTrue(tooBig.contains("is int64, which its literal"), tooBig);

        // ...and one that fits is unchanged.
        parse("{ \"tables\": [ " + SOURCES + ", " + pids + pipeline.formatted("4821"));
    }
    /**
     * A non-finite `float64` literal is REFUSED, not thrown out of.
     *
     * <p>`1e400` parses to an infinite double, and `decimalValue()` throws on one — so the failure
     * left `coerceLiteral` as a NumberFormatException rather than a refusal, and at reconcile that
     * takes the whole catalog down (#188) carrying the message "Infinite or NaN". A clean refusal
     * was what the rule intended.
     */
    @Test
    void aNonFiniteFloatLiteralIsRefusedCleanly() {
        final String rates = """
            { "id": "loads", "type": "source", "source": "os", "key": ["load","id"],
              "params": [ {"id":"load","column":"load","type":"float64","required":true} ],
              "columns": [ {"id":"load","type":"float64"}, {"id":"id","type":"string"} ] }""";
        final String pipeline = """
            , { "id": "v", "type": "virtual", "key": ["load","id"],
                "pipeline": [ { "op": "filter", "input": "loads", "expr": "id != ''",
                                "paramMap": { "loads": { "load": {"literal": %s} } } } ] } ] }""";

        final String infinite = refused(
                "{ \"tables\": [ " + SOURCES + ", " + rates + pipeline.formatted("1e400"));
        assertTrue(infinite.contains("is float64, which its literal"), infinite);

        // ...and a finite one is unaffected.
        parse("{ \"tables\": [ " + SOURCES + ", " + rates + pipeline.formatted("0.75"));
    }

    /**
     * Two parses of one document compile EQUAL, even when a param declares a `pattern`.
     *
     * <p>`Pattern` has identity equality, so a record's generated `equals` would make these unequal
     * — and `VirtualTableService.unchanged()` compares `Compiled`, so it would answer false on
     * every activation and tear down and rebuild every virtual table, fencing their subscribers,
     * when nothing had changed. Invisible in 5a, which serves none of these; live the moment 5b does.
     */
    @Test
    void aCompiledTableIsEqualToItselfEvenWithAPatternConstraint() {
        final String constrained = """
            { "id": "audit", "type": "source", "source": "fs", "key": ["env","id"],
              "params": [ {"id":"env","column":"env","type":"string","required":true,
                           "pattern":"^[a-z]+$"} ],
              "columns": [ {"id":"env","type":"string"}, {"id":"id","type":"string"} ] }""";
        final String doc = "{ \"tables\": [ " + SOURCES + ", " + constrained + """
            , { "id": "v", "type": "virtual", "key": ["env","id"],
                "params": [ {"id":"e","column":"env","type":"string","required":true,
                             "pattern":"^[a-z]+$"} ],
                "pipeline": [ { "op": "filter", "input": "audit", "expr": "id != ''",
                                "paramMap": { "audit": { "env": {"ref": "e"} } } } ] } ] }""";

        assertEquals(parse(doc).virtualTables().get("v"), parse(doc).virtualTables().get("v"),
                "a rebuild must be able to tell that nothing changed");
    }


    @Test
    void aMappingMayNotWEAKENProvenance() {
        final String principalSource = """
            { "id": "mine", "type": "source", "source": "fs", "key": ["tenant","id"],
              "params": [ {"id":"tenant","column":"tenant","type":"string","required":true,
                           "provenance":"principal"} ],
              "columns": [ {"id":"tenant","type":"string"}, {"id":"id","type":"string"} ] }""";
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["tenant","id"],
              "params": [ {"id":"t","column":"tenant","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "mine", "expr": "id != ''",
                              "paramMap": { "mine": { "tenant": {"ref": "t"} } } } ] }""";
        final String message = refused(
                "{ \"tables\": [ " + SOURCES + ", " + principalSource + ", " + pipeline + " ] }");

        // §6's whole mechanism: a `principal` value comes from the session. Translated demand does
        // not pass back through the source-side resolver, so a client-supplied param reaching one
        // would hand a caller the entitlement that check exists to protect.
        assertTrue(message.contains("only a 'principal' param may"), message);

        // A LITERAL is the other way to weaken it, and it needs saying separately: the check above
        // asks which param supplies the value, and a literal has no param to ask about.
        final String pinned = """
            { "id": "v", "type": "virtual", "key": ["tenant","id"],
              "pipeline": [ { "op": "filter", "input": "mine", "expr": "id != ''",
                              "paramMap": { "mine": { "tenant": {"literal": "acme"} } } } ] }""";
        final String byLiteral = refused(
                "{ \"tables\": [ " + SOURCES + ", " + principalSource + ", " + pinned + " ] }");
        assertTrue(byLiteral.contains("a literal cannot supply it"), byLiteral);

        // And the ACCEPT direction, which is the rule's whole point: principal ← principal passes,
        // so the check narrows rather than forbids.
        final String allowed = """
            { "id": "v", "type": "virtual", "key": ["tenant","id"],
              "params": [ {"id":"t","column":"tenant","type":"string","required":true,
                           "provenance":"principal"} ],
              "pipeline": [ { "op": "filter", "input": "mine", "expr": "id != ''",
                              "paramMap": { "mine": { "tenant": {"ref": "t"} } } } ] }""";
        parse("{ \"tables\": [ " + SOURCES + ", " + principalSource + ", " + allowed + " ] }");
    }

    @Test
    void anInputParamFIXEDByItsOwnDeclarationMayNotBeMapped() {
        final String fixedSource = """
            { "id": "audit", "type": "source", "source": "fs", "key": ["env","id"],
              "params": [ {"id":"env","column":"env","type":"string","required":true,
                           "provenance":"literal","values":["prod"]} ],
              "columns": [ {"id":"env","type":"string"}, {"id":"id","type":"string"} ] }""";
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["env","id"],
              "params": [ {"id":"e","column":"env","type":"string","required":true} ],
              "pipeline": [ { "op": "filter", "input": "audit", "expr": "id != ''",
                              "paramMap": { "audit": { "env": {"ref": "e"} } } } ] }""";
        final String message = refused(
                "{ \"tables\": [ " + SOURCES + ", " + fixedSource + ", " + pipeline + " ] }");

        // `literal` provenance means the DOCUMENT fixed the value. A map over it is not a narrowing
        // of an entitlement but a contradiction, and silently honouring either side would serve a
        // scope one of the two documents says does not exist.
        assertTrue(message.contains("cannot be mapped"), message);
    }

    @Test
    void aMapNamingAParamTheInputDoesNotDeclareIsRefused() {
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"},
                                           "directory": {"ref": "folder"} } } } ] }""";

        // A typo on the INPUT's side of the map. Nothing downstream would ever ask for `directory`,
        // so ignoring it would leave a map that reads as if it scopes something and does not.
        final String message = refused(app(pipeline));
        assertTrue(message.contains("declares no param 'directory'"), message);
    }

    @Test
    void theSameTableTwiceWithAScopeIsRefused() {
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0",
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } },
                { "op": "join", "right": "files", "on": {"name":"name"}, "select": {"owner2":"owner"},
                  "paramMap": { "files": { "dir": {"literal": "/etc"} } } } ] }""";

        // A map keyed by input NAME cannot say which use it means. Refused by name rather than
        // resolved by guess; aliases would be a metadata change every stage has to learn.
        assertTrue(refused(app(pipeline)).contains("more than once with a paramMap"));
    }
    /**
     * ONE map is not ambiguous, wherever the author wrote it.
     *
     * <p>The rule was keyed on "the second occurrence's stage carries a map", so the same document
     * was legal or illegal depending on which stage the map sat on — and the refusal said "cannot
     * say which use it means" when there was only ever one thing it could mean. What is genuinely
     * ambiguous is TWO maps for one input, because `mappedFor` merges them by name and the second
     * silently wins. That is what is refused; this reads `files` twice at one scope, which §5 says
     * is unaffected.
     */
    @Test
    void oneMapForATableReadTwiceIsNotAmbiguous() {
        parse(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "files", "expr": "size > 0" },
                { "op": "join", "right": "files", "on": {"dir":"dir","name":"name"},
                  "select": {"peer":"owner"},
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } } ] }"""));
    }

    /**
     * A type mismatch names the column's type as a document declares it, for every compiled type: the
     * author reads it to fix the param, and {@code enum} is not {@code string} there (#358: only
     * {@code string} was reached).
     */
    @Test
    void aTypeMismatchNamesTheColumnsDeclaredType() {
        final Map<String, String> declaredTypes = new LinkedHashMap<>();
        declaredTypes.put("e", "enum");
        declaredTypes.put("i", "int64");
        declaredTypes.put("f", "float64");
        declaredTypes.put("d", "decimal");
        declaredTypes.put("b", "bool");
        declaredTypes.put("t", "timestamp");
        declaredTypes.put("x", "bytes");
        final StringBuilder columns = new StringBuilder("{\"id\":\"k\",\"type\":\"string\"}");
        final StringBuilder params = new StringBuilder();
        declaredTypes.forEach((column, type) -> {
            columns.append(", {\"id\":\"").append(column).append("\",\"type\":\"").append(type).append("\"}");
            params.append(params.isEmpty() ? "" : ", ").append("{\"id\":\"p").append(column)
                    .append("\",\"column\":\"").append(column).append("\",\"type\":\"string\"}");
        });
        final String message = refused("{ \"tables\": [ { \"id\": \"typed\", \"type\": \"source\","
                + " \"source\": \"fs\", \"key\": [\"k\"], \"columns\": [ " + columns + " ] },"
                + " { \"id\": \"v\", \"type\": \"virtual\", \"key\": [\"k\"], \"params\": [ " + params + " ],"
                + " \"pipeline\": [ { \"op\": \"filter\", \"input\": \"typed\", \"expr\": \"i > 0\" } ] } ] }");
        declaredTypes.forEach((column, type) -> assertTrue(
                message.contains("is declared string but column '" + column + "' is " + type), message));
    }
}
