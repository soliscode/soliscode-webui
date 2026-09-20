package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Publish-time validation of a source table's {@code params} (ADR-0035 §1, §6, §7).
 *
 * <p>A param says <strong>which data exists</strong>; a filter narrows data that already does. The
 * test, for an author deciding which a value is: <em>would the source have to invent a value to
 * proceed?</em> A filesystem source handed no directory has nothing to enumerate from, so the
 * directory is a param; a predicate over a column of a table that already exists is a filter.
 *
 * <p>Three rules here are not about the param itself but about what a scoped table must be, and they
 * exist because a scope reaches the source and then <strong>disappears</strong> — records flow on one
 * topic per table, keyed by row key, with no scope anywhere (ADR-0035 §3):
 *
 * <ul>
 *   <li><b>routing</b> — every param must be a <em>column</em> of the table, so a consumer can derive
 *       which scope a row belongs to and drop rows for scopes it never demanded;</li>
 *   <li><b>identity</b> — a param that is a column must be a <em>key</em> column, so two scopes'
 *       rows cannot merge. If two scopes can produce the same key with different data, they were
 *       never two scopes of one table;</li>
 *   <li><b>provenance</b> — an entitlement-bearing param's value comes from the session and from
 *       nothing else, so a client cannot widen what it is entitled to by typing another value.</li>
 * </ul>
 */
final class TableParams {

    /**
     * One declared param, as the VIEW-side rules need to see it.
     *
     * <p>Three facts, because three different rules ask different questions of it: the {@code id} is
     * what a value travels under, the {@code column} is what a row carries it in and therefore what a
     * view param binds to, and {@code required} decides whether a view that cannot supply it may
     * publish at all.
     */
    record Declared(String id, String column, boolean required, String provenance) {

        /**
         * Whether a VIEW can supply this param at all.
         *
         * <p>A {@code principal} param's value comes from the session and a client-supplied one is
         * rejected at SUBSCRIBE (§6) — so requiring a view to declare a param for it would force
         * authors to write the very thing the server refuses. A {@code literal} is fixed by the
         * document and is not a view's to supply either.
         */
        boolean viewSuppliable() {
            return "client".equals(provenance);
        }
    }

    /** Scalar types a param may carry — the same set a source column may declare, minus `bytes`. */
    private static final Set<String> PARAM_TYPES =
            Set.of("string", "int64", "float64", "decimal", "bool", "timestamp");

    /** Where a param's value may come from (ADR-0035 §6). */
    private static final Set<String> PROVENANCE = Set.of("client", "literal", "principal");

    /** How many params one table may declare — a scope is a tuple, not a query. */
    private static final int MAX_PARAMS = 8;

    /** The longest a `pattern` constraint may be; a bounded pattern is a checkable one. */
    private static final int MAX_PATTERN_LENGTH = 200;

    /** A SOURCE table's params (ADR-0035 §1). */
    private static final String SOURCE_VERSION = "1.14";

    /**
     * A VIRTUAL table's params (ADR-0035 §5) — later, because they are useless without the
     * `paramMap` that carries them, which is 1.17. Sharing the source fence would leave 1.14-1.16 a
     * window where a scoped virtual table publishes clean and cannot be loaded at all: the same
     * asymmetry as `union` past the head, in the gate that is supposed to catch it.
     */
    private static final String VIRTUAL_VERSION = "1.17";

    private TableParams() {
    }

    /**
     * Check a source table's {@code params}, and return the ids it declares.
     *
     * @param table       the table node
     * @param base        its path, for error messages
     * @param columnTypes the table's declared column id → type, or {@code null} for a VIRTUAL table,
     *                    whose output schema exists only once its pipeline is compiled
     * @param keyColumns  its declared key columns
     * @param version     the document's {@code metadataVersion}
     * @param err         the error sink
     * @return the declared params, for the view-side checks
     */
    static List<Declared> check(final JsonNode table, final String base,
            final Map<String, String> columnTypes, final List<String> keyColumns,
            final String version, final BiConsumer<String, String> err) {
        final JsonNode params = table.path("params");
        if (params.isMissingNode() || params.isNull()) {
            return List.of();
        }
        // A virtual table is the `columnTypes == null` case, and its fence is later than a source
        // table's: its params need the `paramMap` that carries them, which arrives at 1.17.
        final String required = columnTypes == null ? VIRTUAL_VERSION : SOURCE_VERSION;
        if (MetadataVersions.below(version, 1, Integer.parseInt(required.split("\\.")[1]))) {
            err.accept(base + "/params", "table 'params' require metadataVersion " + required
                    + " or later (document declares " + version + ")");
            return List.of();
        }
        if (!params.isArray() || params.isEmpty()) {
            err.accept(base + "/params", "'params' must be a non-empty array");
            return List.of();
        }
        if (params.size() > MAX_PARAMS) {
            err.accept(base + "/params", "a table declares at most " + MAX_PARAMS + " params: "
                    + params.size());
            return List.of();
        }
        final Set<String> ids = new HashSet<>();
        final List<Declared> declared = new ArrayList<>();
        for (int i = 0; i < params.size(); i++) {
            final JsonNode param = params.get(i);
            if (checkOne(param, base + "/params/" + i, columnTypes, keyColumns, ids, err)) {
                final String id = param.path("id").asText("");
                declared.add(new Declared(id, param.path("column").asText(id),
                        param.path("required").asBoolean(false),
                        param.path("provenance").asText("client")));
            }
        }
        return List.copyOf(declared);
    }

    /** @return whether the param is well-formed enough for the view-side rules to reason about. */
    private static boolean checkOne(final JsonNode param, final String base,
            final Map<String, String> columnTypes, final List<String> keyColumns,
            final Set<String> ids, final BiConsumer<String, String> err) {
        final String id = param.path("id").asText("");
        if (id.isBlank()) {
            err.accept(base + "/id", "a param requires an 'id'");
            return false;
        }
        if (!ids.add(id)) {
            err.accept(base + "/id", "duplicate param id: " + id);
            return false;
        }
        final String type = param.path("type").asText("");
        if (!PARAM_TYPES.contains(type)) {
            err.accept(base + "/type", "unknown param type: " + type
                    + " (known: " + new TreeSet<>(PARAM_TYPES) + ")");
        }
        final String provenance = param.path("provenance").asText("client");
        if (!PROVENANCE.contains(provenance)) {
            err.accept(base + "/provenance", "a param's 'provenance' is one of "
                    + new TreeSet<>(PROVENANCE) + ": " + provenance);
        }
        checkRequired(param, base, err);
        checkScopedTableContract(param, base, id, columnTypes, keyColumns, err);
        checkConstraints(param, base, err);
        return true;
    }

    /**
     * The two rules that make a scoped table's rows routable and distinguishable (§3).
     *
     * <p>Both are checked here because both are decidable here, and because a table that publishes
     * without them produces rows a consumer cannot attribute — which shows up as two directories'
     * files in one panel, a long way from this file.
     */
    private static void checkScopedTableContract(final JsonNode param, final String base,
            final String id, final Map<String, String> columnTypes, final List<String> keyColumns,
            final BiConsumer<String, String> err) {
        final String column = param.path("column").asText(id);
        if (columnTypes == null) {
            // A VIRTUAL table (ADR-0035 §5): its columns are whatever its pipeline emits, which the
            // reconcile-side parser computes and a document cannot. The IDENTITY half of the contract
            // is still decidable, because `key[]` is declared metadata on both table kinds — and it is
            // the half whose failure is silent, two scopes' rows merging rather than a missing column.
            if (!keyColumns.contains(column)) {
                err.accept(base, "a param's column must be a KEY column, or two scopes' rows collide:"
                        + " '" + column + "' is not in the table's key " + keyColumns);
            }
            return;
        }
        final String columnType = columnTypes.get(column);
        if (columnType == null) {
            err.accept(base, "a param must name a column of its table so a row's scope can be"
                    + " derived from it — '" + column + "' is not one"
                    + (column.equals(id) ? " (declare a 'column' if the param is named differently)" : ""));
            return;
        }
        if (!keyColumns.contains(column)) {
            err.accept(base, "a param's column must be a KEY column, or two scopes' rows collide:"
                    + " '" + column + "' is not in the table's key " + keyColumns);
        }
        final String declaredType = param.path("type").asText("");
        if (!declaredType.isEmpty() && !declaredType.equals(columnType)) {
            err.accept(base + "/type", "a param's type must match its column's: '" + column
                    + "' is " + columnType + ", not " + declaredType);
        }
    }

    /**
     * `required` means something to the VIEW side (§7: a view bound to a table with a required param
     * must supply one, or the subscription is UNSET), and that check lands with the view-side checks.
     *
     * <p>Its <em>type</em> is checked here anyway, because the failure of not checking it is silent: a
     * document writing {@code "required": "yes"} would read as `false` when the view-side check finally
     * asks, and a param that quietly stops being required produces an empty panel rather than an error.
     */
    private static void checkRequired(final JsonNode param, final String base,
            final BiConsumer<String, String> err) {
        final JsonNode required = param.path("required");
        if (!required.isMissingNode() && !required.isNull() && !required.isBoolean()) {
            err.accept(base + "/required", "'required' is a boolean: " + required);
        }
    }

    /** `values` and `pattern` — what an app can constrain up front so the source never sees the rest. */
    private static void checkConstraints(final JsonNode param, final String base,
            final BiConsumer<String, String> err) {
        final JsonNode values = param.path("values");
        if (!values.isMissingNode() && !values.isNull()) {
            if (!values.isArray() || values.isEmpty()) {
                err.accept(base + "/values", "'values' must be a non-empty array");
            } else {
                for (final JsonNode value : values) {
                    if (!value.isValueNode()) {
                        err.accept(base + "/values", "'values' holds scalars");
                        break;
                    }
                }
            }
        }
        final JsonNode pattern = param.path("pattern");
        if (pattern.isMissingNode() || pattern.isNull()) {
            return;
        }
        if (!pattern.isTextual() || pattern.asText().isBlank()) {
            err.accept(base + "/pattern", "'pattern' is a non-blank regular expression");
            return;
        }
        if (pattern.asText().length() > MAX_PATTERN_LENGTH) {
            err.accept(base + "/pattern", "'pattern' is longer than " + MAX_PATTERN_LENGTH
                    + " characters");
            return;
        }
        try {
            java.util.regex.Pattern.compile(pattern.asText());
        } catch (final java.util.regex.PatternSyntaxException e) {
            err.accept(base + "/pattern", "'pattern' is not a valid regular expression: "
                    + e.getDescription());
        }
    }

    /** Lexical comparison is wrong across a two-digit minor ("1.10" &lt; "1.9"), so compare numerically. */

}
