package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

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
                      { "id": "sizeBytes", "type": "int64" }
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
}
