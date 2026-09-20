package com.soliscode.webui.monolith;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.transport.spi.TableScope;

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


    private static VirtualTableCatalog parse(final String json) {
        try {
            return VirtualTableSpecParser.parse(MAPPER.readTree(json));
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

        // The names differ on purpose — that is why this is a map and not inheritance.
        final Set<TableScope> physical = VirtualScopes.physicalScopes("big-files",
                FieldMap.builder().put("folder", "/home").build(),
                Map.of("big-files", catalog.virtualTables().get("big-files").scopes()),
                Set.of("files", "owners"));

        assertEquals(Set.of(new TableScope("files", FieldMap.builder().put("dir", "/home").build())),
                physical, "the subscription's scope must reach the SOURCE, under the source's name");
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

    @Test
    void anInputWhoseREQUIREDParamNothingSuppliesIsRefused() {
        assertTrue(refused(app("""
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "pipeline": [ { "op": "filter", "input": "files", "expr": "size > 1" } ] }"""))
                .contains("requires param 'dir', which nothing supplies"),
                "the whole point: a source that needs a scope must be given one");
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
        assertTrue(message.contains("must equate 'dir' with 'dir'"), message);
    }

    /**
     * A join at the HEAD of a pipeline must not be compared against itself (Codex, !393 round 2).
     *
     * <p>The first fix for the union case read the head's inputs with the helper that also returns a
     * join's `right` — so for a head-stage join the right table landed on the LEFT side too, and the
     * rule demanded `on` equate that table's scope column to itself. A refusal with no defect behind
     * it is as bad as a check that never fires, and it would have made the shape ADR §5 uses as its
     * own example unpublishable.
     */
    @Test
    void aJoinATTheHeadIsNotComparedAgainstItself() {
        final String tags = """
            { "id": "tags", "type": "source", "source": "fs", "key": ["dir", "name"],
              "params": [ {"id":"dir","column":"dir","type":"string","required":true} ],
              "columns": [ {"id":"dir","type":"string"}, {"id":"name","type":"string"},
                           {"id":"tag","type":"string"} ] }""";
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["dir","name"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "join", "input": "files", "right": "tags",
                  "on": {"dir":"dir","name":"name"}, "select": {"tag":"tag"},
                  "paramMap": { "files": { "dir": {"ref": "folder"} },
                                "tags":  { "dir": {"ref": "folder"} } } } ] }""";
        // Both sides carry `folder` and `on` equates their columns: this is the §5 example, and it
        // must RECONCILE.
        parse("{ \"tables\": [ " + SOURCES + ", " + tags + ", " + pipeline + " ] }");

        // ...and the rule still fires on the same shape with the scope pair dropped from `on`.
        final String unequated = refused("{ \"tables\": [ " + SOURCES + ", " + tags + ", "
                + pipeline.replace("\"on\": {\"dir\":\"dir\",\"name\":\"name\"}",
                        "\"on\": {\"name\":\"name\"}") + " ] }");
        assertTrue(unequated.contains("must equate 'dir' with 'dir'"), unequated);

        // The case that actually shows the self-comparison, and it has to satisfy every OTHER rule
        // to get there: the left is the unscoped `owners` (so the output key is `owner`, which the
        // table's own param names), and the scoped right takes its `dir` from that same param.
        // Comparing the right against ITSELF then demands `on` equate `dir` to `dir` — but the left
        // has no `dir` at all, so there is nothing to equate and nothing wrong. Both assertions
        // above pass with the bug present; only this one sees it.
        parse("{ \"tables\": [ " + SOURCES + ", " + """
            { "id": "v", "type": "virtual", "key": ["owner"],
              "params": [ {"id":"o","column":"owner","type":"string","required":true} ],
              "pipeline": [
                { "op": "join", "input": "owners", "right": "files", "on": {"owner":"owner"},
                  "select": {"bytes":"size"},
                  "paramMap": { "files": { "dir": {"ref": "o"} } } } ] }""" + " ] }");
    }

    /**
     * The left of a join is the PIPELINE SO FAR, and an UNSCOPED head is what proves it (Codex, !393
     * round 3).
     *
     * <p>Checking every join against the head input alone looks right while the head is scoped —
     * it carries the param column, so the rule fires anyway. Put an unscoped table at the head and
     * the second join is compared against a table with no params: nothing to cross, no error, and
     * `JoinOperator` attaches a `tags` row from another folder to a `files` row on a shared `name`.
     * The scope that needed defending arrived at stage 1, not at stage 0.
     */
    @Test
    void aScopeJOINEDInEarlierStillConstrainsALaterJoin() {
        final String extra = """
            { "id": "dirs", "type": "source", "source": "fs", "key": ["dir"],
              "columns": [ {"id":"dir","type":"string"}, {"id":"label","type":"string"} ] },
            { "id": "tags", "type": "source", "source": "fs", "key": ["dir", "name"],
              "params": [ {"id":"dir","column":"dir","type":"string","required":true} ],
              "columns": [ {"id":"dir","type":"string"}, {"id":"name","type":"string"},
                           {"id":"tag","type":"string"} ] }""";
        final String pipeline = """
            { "id": "v", "type": "virtual", "key": ["dir"],
              "params": [ {"id":"folder","column":"dir","type":"string","required":true} ],
              "pipeline": [
                { "op": "filter", "input": "dirs", "expr": "label != ''" },
                { "op": "join", "right": "files", "on": {"dir":"dir"}, "select": {"size":"size"},
                  "paramMap": { "files": { "dir": {"ref": "folder"} } } },
                { "op": "join", "right": "tags", "on": {"label":"name"}, "select": {"tag":"tag"},
                  "paramMap": { "tags": { "dir": {"ref": "folder"} } } } ] }""";
        final String message = refused(
                "{ \"tables\": [ " + SOURCES + ", " + extra + ", " + pipeline + " ] }");
        assertTrue(message.contains("must equate 'dir' with 'dir'"), message);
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
        assertTrue(message.contains("must equate 'dir' with 'dir'"), message);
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
        assertEquals(new java.math.BigDecimal("1.50"), pinned,
                "a decimal param's literal must arrive as the carrier a row compares against,"
                        + " with the scale the author wrote — FieldMap equality is scale-sensitive");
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
        assertTrue(refused(app(pipeline)).contains("declares no param 'directory'"),
                refused(app(pipeline)));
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
}
