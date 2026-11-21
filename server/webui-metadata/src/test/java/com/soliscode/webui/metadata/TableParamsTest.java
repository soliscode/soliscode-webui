/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Publish rules for a source table's {@code params} (ADR-0035 §1, §3, §6, §7).
 *
 * <p>The two that matter most are not about the param at all — they are about what a scoped table
 * must be, and they exist because a scope reaches the source and then disappears: records flow on one
 * topic per table, keyed by row key, with no scope anywhere. A table that publishes without them
 * produces rows a consumer cannot attribute, which surfaces as two directories' files in one panel,
 * a very long way from the declaration that caused it.
 */
final class TableParamsTest {

    private final MetadataValidator validator = new MetadataValidator();

    /** A one-table document whose `files` table declares `params`, at `version`. */
    private static String doc(final String version, final String key, final String params) {
        return """
                {
                  "metadataVersion": "%s",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "fs", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ {
                    "id": "files", "type": "source", "source": "fs",
                    "key": %s,
                    "columns": [
                      { "id": "path", "type": "string" },
                      { "id": "dir", "type": "string" },
                      { "id": "sizeBytes", "type": "int64" },
                      { "id": "ratio", "type": "float64" },
                      { "id": "rate", "type": "decimal" }
                    ],
                    "params": %s
                  } ]
                }
                """.formatted(version, key, params);
    }

    private List<MetadataError> errorsFor(final String json) {
        return validator.validate(json);
    }

    private void accepts(final String json) {
        final List<MetadataError> errors = errorsFor(json);
        assertTrue(errors.isEmpty(), "expected a clean publish but got: " + errors);
    }

    private void rejects(final String json, final String fragment) {
        final List<MetadataError> errors = errorsFor(json);
        assertTrue(errors.stream().anyMatch(e -> e.message().contains(fragment)),
                "expected an error containing '" + fragment + "' but got: " + errors);
    }

    @Test
    void acceptsAParamThatIsAKeyColumn() {
        accepts(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"required\": true } ]"));
    }

    /**
     * ROUTING: a param must be a column, so a consumer can derive a row's scope.
     *
     * <p>Without it, a UI server receiving `/etc`'s rows on the table's topic has no way to know they
     * are not its business — nothing collides, and nothing tells it either.
     */
    @Test
    void rejectsAParamThatIsNotAColumn() {
        rejects(doc("1.14", "[\"path\"]", "[ { \"id\": \"depth\", \"type\": \"int64\" } ]"),
                "must name a column of its table");
    }

    /**
     * IDENTITY: a param's column must be a KEY column, or two scopes' rows merge.
     *
     * <p>The tenanted case in miniature: keyed on `path` alone, two scopes can produce the same key
     * with different data — and the honest reading is that `path` was not the key.
     */
    @Test
    void rejectsAParamColumnThatIsNotInTheKey() {
        rejects(doc("1.14", "[\"path\"]", "[ { \"id\": \"dir\", \"type\": \"string\" } ]"),
                "must be a KEY column");
    }

    /** A param may name a column other than itself, and the same two rules follow it. */
    @Test
    void aParamMayNameItsColumn() {
        accepts(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"directory\", \"column\": \"dir\", \"type\": \"string\" } ]"));
        rejects(doc("1.14", "[\"path\"]",
                "[ { \"id\": \"directory\", \"column\": \"dir\", \"type\": \"string\" } ]"),
                "must be a KEY column");
    }

    /** A param's declared type must be its column's, or the scope canonicalises to something else. */
    @Test
    void rejectsATypeThatDisagreesWithItsColumn() {
        rejects(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"int64\" } ]"), "must match its column's");
    }

    @Test
    void rejectsAnUnknownParamType() {
        rejects(doc("1.14", "[\"dir\", \"path\"]", "[ { \"id\": \"dir\", \"type\": \"object\" } ]"),
                "unknown param type");
    }

    @Test
    void rejectsAnUnknownProvenance() {
        rejects(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"guessed\" } ]"),
                "'provenance' is one of");
    }

    @Test
    void acceptsTheThreeProvenances() {
        for (final String provenance : List.of("client", "literal", "principal")) {
            accepts(doc("1.14", "[\"dir\", \"path\"]",
                    "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"" + provenance
                            + "\" } ]"));
        }
    }

    @Test
    void rejectsDuplicateParamIds() {
        rejects(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\" }, { \"id\": \"dir\", \"type\": \"string\" } ]"),
                "duplicate param id");
    }

    @Test
    void rejectsParamsBeforeTheirVersion() {
        rejects(doc("1.13", "[\"dir\", \"path\"]", "[ { \"id\": \"dir\", \"type\": \"string\" } ]"),
                "require metadataVersion 1.14");
    }

    @Test
    void rejectsAnEmptyParamsArray() {
        rejects(doc("1.14", "[\"path\"]", "[]"), "non-empty array");
    }

    /** A scope is a tuple, not a query — an unbounded one is a cache key nobody can reason about. */
    @Test
    void rejectsTooManyParams() {
        final StringBuilder params = new StringBuilder("[");
        for (int i = 0; i < 9; i++) {
            params.append(i == 0 ? "" : ",").append("{ \"id\": \"p").append(i)
                    .append("\", \"type\": \"string\" }");
        }
        rejects(doc("1.14", "[\"path\"]", params.append("]").toString()), "at most 8 params");
    }

    /** A `pattern` is a constraint an app can state up front, so the source never sees the rest. */
    @Test
    void checksPatternConstraints() {
        accepts(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"pattern\": \"^/home/[a-z]+$\" } ]"));
        rejects(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"pattern\": \"^/home/[a-z\" } ]"),
                "not a valid regular expression");
    }

    @Test
    void checksValueConstraints() {
        accepts(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"values\": [\"/home\", \"/tmp\"] } ]"));
        rejects(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"values\": [] } ]"), "non-empty array");
    }

    /**
     * `required` is enforced on the view side (§7) and only TYPE-checked here — but type-checked it is,
     * because the alternative fails silently: `"required": "yes"` would read as false when the view-side
     * check finally asks, and the panel would come up empty instead of the document being rejected.
     */
    @Test
    void checksTheTypeOfRequiredEvenThoughItsMeaningLandsLater() {
        accepts(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"required\": false } ]"));
        rejects(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"required\": \"yes\" } ]"),
                "'required' is a boolean");
    }

    /** A table declaring no params is untouched — every existing document is one. */
    @Test
    void aTableWithNoParamsIsUnaffected() {
        accepts("""
                {
                  "metadataVersion": "1.14",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "fs", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ {
                    "id": "files", "type": "source", "source": "fs", "key": ["path"],
                    "columns": [ { "id": "path", "type": "string" } ]
                  } ]
                }
                """);
    }

    /**
     * A VIRTUAL table may declare params too (ADR-0035 §5), and until this rule existed one
     * published clean and served nothing: `params` was validated for a source table and silently
     * ignored on a virtual one, so every rule downstream of this collection — the view-side ones
     * below above all — behaved as though the table had none.
     */
    @Test
    void aVirtualTablesParamsAreValidatedToo() {
        rejects(virtual("1.17", "[\"name\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"required\": true } ]"),
                "must be a KEY column");
        rejects(virtual("1.17", "[\"dir\", \"name\"]",
                "[ { \"id\": \"dir\", \"type\": \"nonsense\" } ]"), "unknown param type");
        accepts(virtual("1.17", "[\"dir\", \"name\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"required\": true } ]"));
    }

    /**
     * A VIRTUAL table's params are fenced at 1.17, not at a source table's 1.14.
     *
     * <p>They are useless without the `paramMap` that carries them, which is 1.17 — so sharing the
     * source fence would leave 1.14-1.16 a window where a scoped virtual table publishes clean and
     * cannot be loaded at all, the same asymmetry as a `union` past the head.
     */
    @Test
    void aVirtualTablesParamsAreFencedAtTheirOwnVersion() {
        rejects(virtual("1.16", "[\"dir\", \"name\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\" } ]"),
                "require metadataVersion 1.17");
        // ...while a SOURCE table's stay at 1.14.
        accepts(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"required\": true } ]"));
    }

    /**
     * ...but only the half a DOCUMENT can decide. A virtual table's columns are whatever its pipeline
     * emits, which exists once the pipelines are compiled in dependency order — so a param naming a
     * column nothing emits is the reconcile parser's to refuse, as a key column that is not in the
     * output schema already is. Pinned so the asymmetry is a decision, not a surprise.
     */
    @Test
    void aVirtualParamNamingNoEmittedColumnIsLeftToReconcile() {
        accepts(virtual("1.17", "[\"dir\", \"name\", \"nowhere\"]",
                "[ { \"id\": \"nowhere\", \"type\": \"string\" } ]"));
    }

    /**
     * The point of collecting them: a view over a scoped VIRTUAL table obeys the same §7 rule as one
     * over a source table. This is the failure the collection existed to prevent and did not — the
     * view publishes, mounts UNSET, and shows an empty panel with nothing able to change it.
     */
    @Test
    void aViewOverAScopedVirtualTableMustSupplyItsRequiredParamToo() {
        final String required =
                "[ { \"id\": \"dir\", \"type\": \"string\", \"required\": true } ]";
        rejects(virtualWithView("1.17", required,
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"big\" }"),
                "is required, so this view must declare a param scoping its column");
        accepts(virtualWithView("1.17", required,
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"big\","
                        + " \"params\": { \"d\": { \"scopes\": \"dir\" } } }"));
    }

    private static String virtualWithView(final String version, final String params,
            final String view) {
        return """
                {
                  "metadataVersion": "%s",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "fs", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [
                    { "id": "files", "type": "source", "source": "fs", "key": ["dir", "name"],
                      "columns": [ { "id": "dir", "type": "string" },
                                   { "id": "name", "type": "string" } ] },
                    { "id": "big", "type": "virtual", "key": ["dir", "name"], "params": %s,
                      "pipeline": [ { "op": "filter", "input": "files", "expr": "true" } ] } ],
                  "contextTypes": [ { "type": "t" } ],
                  "panels": [ { "id": "p", "title": "P", "view": %s } ]
                }
                """.formatted(version, params, view);
    }

    /** A source `files` table and a virtual table over it that declares `params` with `key`. */
    private static String virtual(final String version, final String key, final String params) {
        return """
                {
                  "metadataVersion": "%s",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "fs", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [
                    { "id": "files", "type": "source", "source": "fs", "key": ["dir", "name"],
                      "columns": [ { "id": "dir", "type": "string" },
                                   { "id": "name", "type": "string" } ] },
                    { "id": "big", "type": "virtual", "key": %s, "params": %s,
                      "pipeline": [ { "op": "filter", "input": "files", "expr": "true" } ] } ]
                }
                """.formatted(version, key, params);
    }

    /** A document with a scoped `files` table and one view over it, at `version`. */
    private static String withView(final String version, final String params, final String view) {
        return """
                {
                  "metadataVersion": "%s",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "fs", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ {
                    "id": "files", "type": "source", "source": "fs",
                    "key": ["dir", "path"],
                    "columns": [
                      { "id": "path", "type": "string" },
                      { "id": "dir", "type": "string" }
                    ],
                    "params": %s
                  } ],
                  "contextTypes": [ { "type": "t" } ],
                  "panels": [ { "id": "p", "title": "P", "view": %s } ]
                }
                """.formatted(version, params, view);
    }

    /**
     * A view bound to a table with a REQUIRED param must supply it (ADR-0035 §7).
     *
     * <p>Without one the view mounts UNSET forever with nothing able to change it — the same failure
     * as a record view that declares no params, and the reason both are caught at publish rather than
     * discovered in a panel. This rule was described in the ADR and implemented nowhere:
     * `MetadataValidator` collected each table's params for it and read them nowhere.
     */
    @Test
    void rejectsAViewThatCannotSupplyARequiredParam() {
        rejects(withView("1.15",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"required\": true } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"files\" }"),
                "is required, so this view must declare a param scoping its column");
    }

    /** ...and one that declares a param scoping that column publishes. */
    @Test
    void acceptsAViewThatSuppliesTheRequiredParam() {
        accepts(withView("1.15",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"required\": true } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"files\","
                        + " \"params\": { \"d\": { \"scopes\": \"dir\" } } }"));
    }

    /** A param that is NOT required needs no view param — absence means the default (§1). */
    @Test
    void aViewNeedNotSupplyAnOptionalParam() {
        accepts(withView("1.15", "[ { \"id\": \"dir\", \"type\": \"string\" } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"files\" }"));
    }

    /**
     * A link that FILTERS on a param column is a category error (§1, §7).
     *
     * <p>A param says which data exists; a filter narrows data that already does. Filtering on a param
     * column narrows a scope the source was never told to load — which yields nothing, reliably and
     * silently, and looks like an empty directory rather than a mistake.
     */
    @Test
    void rejectsAFilterReactionTargetingAParamColumn() {
        rejects(withView("1.15", "[ { \"id\": \"dir\", \"type\": \"string\" } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"files\","
                        + " \"linking\": { \"consumes\": [ { \"type\": \"t\","
                        + " \"reaction\": \"filter\", \"fields\": { \"dir\": \"x.y\" } } ] } }"),
                "cannot target it");
    }

    /** ...while filtering on an ORDINARY column of the same table is exactly what a filter is for. */
    @Test
    void acceptsAFilterReactionTargetingANonParamColumn() {
        accepts(withView("1.15", "[ { \"id\": \"dir\", \"type\": \"string\" } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"files\","
                        + " \"linking\": { \"consumes\": [ { \"type\": \"t\","
                        + " \"reaction\": \"filter\", \"fields\": { \"path\": \"x.y\" } } ] } }"));
    }

    /** A table view may declare params from 1.15, and not before. */
    @Test
    void tableViewParamsRequireTheirVersion() {
        final String view = "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"files\","
                + " \"params\": { \"d\": { \"scopes\": \"dir\" } } }";
        accepts(withView("1.15", "[ { \"id\": \"dir\", \"type\": \"string\" } ]", view));
        rejects(withView("1.14", "[ { \"id\": \"dir\", \"type\": \"string\" } ]", view),
                "require metadataVersion 1.15");
    }

    /**
     * A table view's param must scope a real column — but NOT every key column.
     *
     * <p>"Every key column is scoped" is the record view's contract, and it is what makes "exactly one
     * row" true by construction. A listing scoped to one directory scopes `dir` and leaves `path`
     * free; carrying the record rule across the widening would forbid the case the widening exists for.
     */
    @Test
    void aTableViewScopesSomeKeyColumnsNotAll() {
        accepts(withView("1.15", "[ { \"id\": \"dir\", \"type\": \"string\" } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"files\","
                        + " \"params\": { \"d\": { \"scopes\": \"dir\" } } }"));
        rejects(withView("1.15", "[ { \"id\": \"dir\", \"type\": \"string\" } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"files\","
                        + " \"params\": { \"d\": { \"scopes\": \"nosuch\" } } }"),
                "must name a column of the view's table");
    }

    /**
     * A required PRINCIPAL param does not force a view param — publish must not demand what the
     * server refuses.
     *
     * <p>A `principal` param's value comes from the session, and a client-supplied one is REJECTED at
     * subscribe (§6). Requiring a view to declare a param scoping it would leave an author with two
     * options and no good one: omit it and fail publish, or declare it and build a subscription the
     * server rejects at runtime. Two rules that cannot both be satisfied is worse than either alone.
     */
    @Test
    void aRequiredPrincipalParamDoesNotForceAViewParam() {
        accepts(withView("1.15",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"required\": true,"
                        + " \"provenance\": \"principal\" } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"files\" }"));
        // ...while a required CLIENT param still does, which is the half that keeps the rule alive.
        rejects(withView("1.15",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"required\": true } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"files\" }"),
                "is required, so this view must declare a param scoping its column");
    }

    /**
     * Two view params scoping ONE column are refused on a table view, as they already were on a
     * record view.
     *
     * <p>On a record view they are unsatisfiable. On a table view they are worse: as a source param
     * the second write simply overwrites the first, so the view scopes by whichever param the client
     * happened to send last — a wrong answer with no error anywhere.
     */
    @Test
    void rejectsTwoTableViewParamsScopingOneColumn() {
        rejects(withView("1.15", "[ { \"id\": \"dir\", \"type\": \"string\" } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"files\","
                        + " \"params\": { \"a\": { \"scopes\": \"dir\" },"
                        + " \"b\": { \"scopes\": \"dir\" } } }"),
                "is already scoped by param");
    }

    /** A decimal-columned table, since the shared fixture declares no decimal column. */
    private static String decimalDoc(final String values) {
        return """
                {
                  "metadataVersion": "1.14",
                  "app": { "id": "a", "version": "1" },
                  "dataSources": [ { "id": "fs", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ {
                    "id": "rates", "type": "source", "source": "fs",
                    "key": ["rate"],
                    "columns": [ { "id": "rate", "type": "decimal" } ],
                    "params": [ { "id": "rate", "type": "decimal", "values": %s } ]
                  } ]
                }
                """.formatted(values);
    }

    /**
     * A `values` entry must be a value its param's declared type can actually take (#186).
     *
     * <p>An entry that cannot is a silently DEAD enumeration member — it matches nothing under any
     * rendering, so the constraint quietly admits less than the author wrote and no one is told.
     */
    @Test
    void rejectsAValuesEntryThatIsNotAValueOfTheDeclaredType() {
        rejects(doc("1.14", "[\"dir\", \"sizeBytes\"]",
                "[ { \"id\": \"sizeBytes\", \"type\": \"int64\", \"values\": [1, \"not-a-number\"] } ]"),
                "is not a valid int64");
        rejects(doc("1.14", "[\"dir\", \"sizeBytes\"]",
                "[ { \"id\": \"sizeBytes\", \"type\": \"int64\","
                        + " \"values\": [1, 99999999999999999999] } ]"),
                "is not a valid int64");
    }

    /**
     * An entry's JSON KIND is only constrained where the kind destroys information.
     *
     * <p>An entry enumerates permissible values where a literal substitutes one, so the two rules are
     * not the same rule. Pinned because the natural move is to reuse the literal's kind switch whole,
     * and that would be an unversioned tightening: `values: [7]` on a string param published cleanly
     * before, since the entry was read with `asText()` — and for a BUNDLED document a publish refusal
     * is not an error, it is a server that will not boot.
     */
    @Test
    void aScalarOfAnotherJsonKindIsStillAcceptedWhereNothingIsLost() {
        accepts(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"values\": [7, \"x\"] } ]"));
        accepts(doc("1.14", "[\"dir\", \"sizeBytes\"]",
                "[ { \"id\": \"sizeBytes\", \"type\": \"int64\", \"values\": [\"4821\"] } ]"));
    }

    /**
     * A `float64` entry may be written as a string too, and a non-finite one is refused however spelled.
     *
     * <p>The string form is the same compatibility case as int64's: `values: ["1.5"]` publishes on
     * main and matches `String.valueOf(1.5d)`. The finiteness rule that used to be carried by the kind
     * check now lives in the coercion, which is where it belongs — `Double.valueOf("Infinity")` is a
     * perfectly good parse, so a kind rule that only looked at JSON numbers refused the harmless
     * spelling and admitted the harmful one.
     */
    @Test
    void acceptsAStringFloat64EntryAndRefusesANonFiniteOneHoweverSpelled() {
        accepts(doc("1.14", "[\"dir\", \"ratio\"]",
                "[ { \"id\": \"ratio\", \"type\": \"float64\", \"values\": [\"1.5\"] } ]"));
        rejects(doc("1.14", "[\"dir\", \"ratio\"]",
                "[ { \"id\": \"ratio\", \"type\": \"float64\", \"values\": [\"Infinity\"] } ]"),
                "is not a valid float64");
        rejects(doc("1.14", "[\"dir\", \"ratio\"]",
                "[ { \"id\": \"ratio\", \"type\": \"float64\", \"values\": [1e400] } ]"),
                "is not a valid float64");
    }

    /**
     * A `decimal` entry takes the STRING form, exactly as a `paramMap` literal does.
     *
     * <p>This is the half a coercion check cannot catch, and the reason the kind rule had to travel
     * with the coercion rather than stay behind: JSON parses the number as a double, so the author's
     * scale is gone before anything sees it, and `12345678901234567890.12345` becomes a perfectly
     * valid BigDecimal that the author never wrote.
     */
    @Test
    void rejectsADecimalValuesEntryWrittenAsAJsonNumber() {
        rejects(decimalDoc("[1.50]"), "a decimal takes the STRING form");
        accepts(decimalDoc("[\"1.50\"]"));
    }

    /** A decimal too large to render is refused here too, not only at subscribe. */
    @Test
    void rejectsAnUnrenderableDecimalValuesEntry() {
        rejects(decimalDoc("[\"1E+2000000000\"]"), "is not a valid decimal");
    }

    /**
     * An absurdly long integral value is refused BEFORE it is parsed.
     *
     * <p>Not a validation nicety — a cost bound. Making publish and runtime agree about `1.0` meant
     * unifying the integral coercion on `BigDecimal`, which replaced a parse that fails fast on
     * overflow with one that builds the whole number first: a one-million-digit string measured at
     * 2ms through `Long.valueOf` and 14.4 SECONDS through `BigDecimal`. A client controls that text
     * for an int64 param on the wire, so the agreement would otherwise have been bought with a thread
     * anyone can pin.
     */
    @Test
    void refusesAnAbsurdlyLongIntegralValueWithoutParsingIt() {
        final long start = System.nanoTime();
        rejects(doc("1.14", "[\"dir\", \"sizeBytes\"]",
                "[ { \"id\": \"sizeBytes\", \"type\": \"int64\", \"values\": [\""
                        + "9".repeat(1_000_000) + "\"] } ]"),
                "is not a valid int64");
        final long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

        assertTrue(elapsedMillis < 2_000L,
                "refusing must not cost the parse it exists to avoid, but took " + elapsedMillis + "ms");
    }

    /**
     * A scope param id obeys the SAME rule as every other id in the document (#199).
     *
     * <p>It was the one kind that reached neither the length bound nor the identifier grammar —
     * `TableParams` checked blank and duplicate and stopped, while app, table, column, view and even
     * COMMAND param ids all went through `requireId`. Not decoration: a scope param id names a column
     * of its table, so an id no column grammar accepts is a reference that cannot resolve.
     */
    @Test
    void rejectsAScopeParamIdThatIsNotAValidIdentifier() {
        rejects(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"not an identifier!\", \"type\": \"string\" } ]"),
                "is not a valid namespaced identifier");
    }

    /** ...including the length bound, whose reason is an audit column that is 128 wide. */
    @Test
    void rejectsAnOverlongScopeParamId() {
        rejects(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"" + "d".repeat(129) + "\", \"type\": \"string\" } ]"),
                "id exceeds 128 characters");
    }

    /**
     * The ACCEPT direction, which is the half a rejection test cannot see.
     *
     * <p>A rule that refused everything would pass both assertions above. These are the shapes the
     * shared grammar admits — a bare word, and the namespaced forms other ids in the same document
     * already use.
     */
    @Test
    void acceptsTheIdShapesEveryOtherIdAlreadyUses() {
        for (final String id : new String[] {"dir", "dirName", "dir.name", "dir_name", "dir-name"}) {
            accepts(doc("1.14", "[\"dir\", \"path\"]",
                    "[ { \"id\": \"" + id + "\", \"column\": \"dir\", \"type\": \"string\" } ]"));
        }
        accepts(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"" + "d".repeat(128) + "\", \"column\": \"dir\","
                        + " \"type\": \"string\" } ]"));
    }

    /**
     * A `literal` param carries its value (#187, metadataVersion 1.21).
     *
     * <p>ADR-0035 §6 says a literal's value comes from the table declaration, and before this member
     * there was nowhere for it to come from — so the declaration could only be refused, never
     * honoured: either the CLIENT supplied it (accepted like a `client` param, which is the whole
     * defect) or nothing did and the table was read unscoped.
     */
    @Test
    void acceptsALiteralParamThatDeclaresItsValue() {
        accepts(doc("1.21", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"literal\","
                        + " \"value\": \"/home\" } ]"));
    }

    @Test
    void refusesALiteralParamWithNoValue() {
        rejects(doc("1.21", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"literal\" } ]"),
                "must declare one");
    }

    /**
     * FENCED, and the fence is what makes the requirement above adoptable: a document that could not
     * have declared a `value` is not told it must. A valueless literal at 1.20 publishes exactly as it
     * did — it is still unusable, which is this issue, but it is not newly refused.
     */
    @Test
    void theSameValuelessLiteralPublishesBelowTheFence() {
        accepts(doc("1.20", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"literal\" } ]"));
    }

    @Test
    void refusesAValueBelowTheFenceRatherThanReadingIt() {
        rejects(doc("1.20", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"literal\","
                        + " \"value\": \"/home\" } ]"),
                "requires metadataVersion 1.21");
    }

    /** §6's "literal default": an author-side value for a param whose value is not theirs to fix. */
    @Test
    void refusesAValueOnAClientParam() {
        rejects(doc("1.21", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"value\": \"/home\" } ]"),
                "only a 'literal' param carries a 'value'");
    }

    @Test
    void refusesAValueOnAPrincipalParam() {
        rejects(doc("1.21", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"principal\","
                        + " \"value\": \"/home\" } ]"),
                "its value comes from the session");
    }

    /**
     * The LITERAL kind rule, not the `values`-entry rule — they differ, and for a reason that does not
     * apply here. `entryKindMatches` pins the kind for `decimal` alone because applying the full rule
     * to entries would have been an unversioned tightening of documents that already published; a
     * member no document can have yet carries no such debt, and a `value` SUBSTITUTES a value exactly
     * as a `paramMap` literal does.
     */
    @Test
    void aLiteralValueTakesTheLiteralKindRule() {
        rejects(doc("1.21", "[\"sizeBytes\", \"path\"]",
                "[ { \"id\": \"sizeBytes\", \"type\": \"int64\", \"provenance\": \"literal\","
                        + " \"value\": \"4821\" } ]"),
                "is not a valid int64");
        accepts(doc("1.21", "[\"sizeBytes\", \"path\"]",
                "[ { \"id\": \"sizeBytes\", \"type\": \"int64\", \"provenance\": \"literal\","
                        + " \"value\": 4821 } ]"));
    }

    /** A `1.0` on an int64 is a DIFFERENT value, not a narrower spelling — refused, not rounded. */
    @Test
    void aFloatingLiteralIsNotAnInt64Value() {
        rejects(doc("1.21", "[\"sizeBytes\", \"path\"]",
                "[ { \"id\": \"sizeBytes\", \"type\": \"int64\", \"provenance\": \"literal\","
                        + " \"value\": 1.5 } ]"),
                "is not a valid int64");
    }

    /**
     * The declaration must satisfy ITSELF. A value outside the param's own `values` would be injected
     * at every subscribe and rejected at every subscribe — a table nobody can read, for a reason only
     * this check can name.
     */
    @Test
    void refusesALiteralValueOutsideItsOwnValues() {
        rejects(doc("1.21", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"literal\","
                        + " \"value\": \"/tmp\", \"values\": [\"/home\", \"/etc\"] } ]"),
                "is not one of this param's own 'values'");
        accepts(doc("1.21", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"literal\","
                        + " \"value\": \"/etc\", \"values\": [\"/home\", \"/etc\"] } ]"));
    }

    @Test
    void refusesALiteralValueThatItsOwnPatternRejects() {
        rejects(doc("1.21", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"literal\","
                        + " \"value\": \"etc\", \"pattern\": \"^/.*\" } ]"),
                "does not match this param's own 'pattern'");
        accepts(doc("1.21", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"literal\","
                        + " \"value\": \"/etc\", \"pattern\": \"^/.*\" } ]"));
    }

    /**
     * The decimal rendering is ONE rule, shared (#187 MR review).
     *
     * <p>A `BigDecimal` has two string forms — `1E-7` and `0.0000001` — and publish checks a literal's
     * declared value against the param's pattern while the runtime checks a client's value against the
     * same pattern. The first version of this check rendered with `String.valueOf` while the runtime
     * used `toPlainString`, so one declaration meant two things on either side of a publish: exactly
     * the split that already happened for `values`, and which the runtime renderer's own comment
     * predicted. The pattern below matches the plain form and not the exponent form, so it passes only
     * if publish renders the way the runtime does.
     */
    @Test
    void aDecimalLiteralIsCheckedAgainstItsPatternTheWayTheRuntimeRendersIt() {
        accepts(doc("1.21", "[\"rate\", \"path\"]",
                "[ { \"id\": \"rate\", \"type\": \"decimal\", \"provenance\": \"literal\","
                        + " \"value\": \"0.0000001\", \"pattern\": \"^0\\\\.0+1$\" } ]"));
    }

    /**
     * One mistake, one complaint. A `values` entry that does not coerce is already reported by the
     * constraint check; saying the literal is "not one of" a list that cannot be read would be a
     * second error about the same declaration, and possibly a wrong one.
     */
    @Test
    void anUnreadableValuesListIsReportedOnceNotTwice() {
        final List<MetadataError> errors = errorsFor(doc("1.21", "[\"sizeBytes\", \"path\"]",
                "[ { \"id\": \"sizeBytes\", \"type\": \"int64\", \"provenance\": \"literal\","
                        + " \"value\": 4821, \"values\": [\"not-a-number\"] } ]"));
        assertEquals(1, errors.stream().filter(e -> e.path().endsWith("/value")
                || e.path().endsWith("/values")).count(),
                "one mistake, one complaint: " + errors);
    }

    /**
     * A view may not scope a column whose param the client cannot supply (#187 MR review, 1.21).
     *
     * <p>The gap this closes **publishes clean and fails every scoped subscribe**: nothing refused a
     * view param naming a `literal` or `principal` param's column, the client does not see provenance
     * so it sends the value as a source param, and the resolver rejects it because that value is not
     * the caller's to choose. Publish demanding one thing while runtime forbids it is worse than
     * either rule alone, and §6 already says which way it goes — such a document is out of contract,
     * and these are "publish errors rather than runtime ones".
     */
    @Test
    void refusesAViewParamThatScopesALiteralParamsColumn() {
        rejects(virtualWithView("1.21",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"literal\","
                        + " \"value\": \"/home\" } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"big\","
                        + " \"params\": { \"folder\": { \"scopes\": \"dir\" } } }"),
                "takes its value from the table declaration");
    }

    /**
     * The `principal` half is a pre-existing hole of the same shape, closed here because it is the
     * same check — refusing one and not the other leaves the identical defect one column over, which
     * is how a rule enforced in two places comes to mean two things.
     */
    @Test
    void refusesAViewParamThatScopesAPrincipalParamsColumn() {
        rejects(virtualWithView("1.21",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"principal\" } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"big\","
                        + " \"params\": { \"folder\": { \"scopes\": \"dir\" } } }"),
                "takes its value from the session");
    }

    /**
     * FENCED at 1.21, and only because a publish refusal is the one tightening this repo cannot apply
     * retroactively: for a bundled document it is not an error, it is a server that will not boot.
     * Below the fence the subscribe-time refusal stands, which is the status quo.
     */
    @Test
    void theSameContradictionStillPublishesBelowTheFence() {
        accepts(virtualWithView("1.17",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"provenance\": \"principal\" } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"big\","
                        + " \"params\": { \"folder\": { \"scopes\": \"dir\" } } }"));
    }

    /** ...and a CLIENT param's column is exactly what a view param is for. */
    @Test
    void acceptsAViewParamThatScopesAClientParamsColumn() {
        accepts(virtualWithView("1.21",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"required\": true } ]",
                "{ \"id\": \"v\", \"type\": \"table\", \"table\": \"big\","
                        + " \"params\": { \"folder\": { \"scopes\": \"dir\" } } }"));
    }

    /** Each error as {@code path: message}, so a constraint test pins both. */
    private List<String> described(final String json) {
        return errorsFor(json).stream().map(e -> e.path() + ": " + e.message()).toList();
    }

    @Test
    void nullConstraintsAreAbsent() {
        accepts(doc("1.14", "[\"dir\", \"path\"]",
                "[ { \"id\": \"dir\", \"type\": \"string\", \"values\": null, \"pattern\": null } ]"));
    }

    @Test
    void aValuesEntryMustBeAScalar() {
        assertEquals(List.of("/tables/0/params/0/values: 'values' holds scalars"),
                described(doc("1.14", "[\"dir\", \"path\"]",
                        "[ { \"id\": \"dir\", \"type\": \"string\", \"values\": [\"/a\", {}] } ]")));
    }

    @Test
    void aPatternMustBeANonBlankStringWithinTheLengthCap() {
        for (final String pattern : List.of("5", "\"  \"")) {
            assertEquals(List.of("/tables/0/params/0/pattern: 'pattern' is a non-blank regular expression"),
                    described(doc("1.14", "[\"dir\", \"path\"]",
                            "[ { \"id\": \"dir\", \"type\": \"string\", \"pattern\": " + pattern + " } ]")));
        }
        assertEquals(List.of("/tables/0/params/0/pattern: 'pattern' is longer than 200 characters"),
                described(doc("1.14", "[\"dir\", \"path\"]", "[ { \"id\": \"dir\", \"type\": \"string\","
                        + " \"pattern\": \"" + "a".repeat(201) + "\" } ]")));
    }
}
