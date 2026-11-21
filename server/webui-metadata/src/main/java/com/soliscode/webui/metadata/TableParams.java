/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;

import org.jspecify.annotations.Nullable;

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

    /**
     * Scalar types a param may carry.
     *
     * <p>Owned by {@link ParamValues} since #197, which gave the same vocabulary a second reader (a
     * deployment's claim configuration, compared against these at publish). One set, asked twice.
     */
    private static final Set<String> PARAM_TYPES = ParamValues.knownTypes();

    /** Where a param's value may come from (ADR-0035 §6). */
    private static final Set<String> PROVENANCE = Set.of("client", "literal", "principal");

    /** How many params one table may declare — a scope is a tuple, not a query. */
    private static final int MAX_PARAMS = 8;

    /** The longest a `pattern` constraint may be; a bounded pattern is a checkable one. */
    private static final int MAX_PATTERN_LENGTH = 200;

    /** A SOURCE table's params (ADR-0035 §1). */
    private static final int SOURCE_MINOR = 14;

    /**
     * A VIRTUAL table's params (ADR-0035 §5) — later, because they are useless without the
     * `paramMap` that carries them, which is 1.17. Sharing the source fence would leave 1.14-1.16 a
     * window where a scoped virtual table publishes clean and cannot be loaded at all: the same
     * asymmetry as `union` past the head, in the gate that is supposed to catch it.
     */
    private static final int VIRTUAL_MINOR = 17;

    /** A `literal` param's `value` requires this metadataVersion (#187). */
    private static final int LITERAL_VALUE_MINOR = 21;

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
            final @Nullable Map<String, String> columnTypes, final List<String> keyColumns,
            final String version, final BiConsumer<String, String> err) {
        final JsonNode params = table.path("params");
        if (params.isMissingNode() || params.isNull()) {
            return List.of();
        }
        // A virtual table is the `columnTypes == null` case, and its fence is later than a source
        // table's: its params need the `paramMap` that carries them, which arrives at 1.17. The
        // minor is the constant; the display string is derived from it, never the other way round.
        final int minor = columnTypes == null ? VIRTUAL_MINOR : SOURCE_MINOR;
        if (MetadataVersions.below(version, 1, minor)) {
            err.accept(base + "/params", "table 'params' require metadataVersion 1." + minor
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
            if (checkOne(param, base + "/params/" + i, columnTypes, keyColumns, ids, version, err)) {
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
            final @Nullable Map<String, String> columnTypes, final List<String> keyColumns,
            final Set<String> ids, final String version, final BiConsumer<String, String> err) {
        final String id = param.path("id").asText("");
        if (id.isBlank()) {
            err.accept(base + "/id", "a param requires an 'id'");
            return false;
        }
        if (!ids.add(id)) {
            err.accept(base + "/id", "duplicate param id: " + id);
            return false;
        }
        // The SAME id rule every other id in the document already obeys (#199). A scope param was the
        // one kind that reached neither the length bound nor the identifier grammar — and it is not
        // decoration: it names a column of its table, so an id no column grammar accepts is a
        // reference that cannot resolve, and since #184 it is a map key in the demand value.
        final String problem = MetadataIds.problem(id);
        if (problem != null) {
            err.accept(base + "/id", problem);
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
        checkLiteralValue(param, base, type, provenance, version, err);
        return true;
    }

    /**
     * A {@code literal} param carries its value, and only a {@code literal} may (#187,
     * metadataVersion 1.21).
     *
     * <p>ADR-0035 §6 says a {@code literal}'s value comes from the table declaration, and until this
     * member there was nowhere for it to come from — so the two reachable outcomes were that the
     * CLIENT supplied it (accepted like a {@code client} param, which is the constraint the document
     * states and the server did not enforce) or that nothing did and the table was read unscoped.
     * Neither is what the declaration says.
     *
     * <p><b>Validated with the LITERAL kind rule, not the {@code values}-entry rule.</b> The two
     * differ and the reason is back-compat rather than principle: {@link ParamValues#entryKindMatches}
     * pins the kind for {@code decimal} alone because applying the full rule to entries would have
     * been an unversioned tightening of documents that already published. A member no document can
     * have yet carries no such debt, and a {@code value} SUBSTITUTES a value exactly as a
     * {@code paramMap} literal does — so it takes the same rule, and the same function, as that
     * literal. One function, two callers, which is the only reason publish and the runtime cannot
     * disagree about what a declaration means.
     *
     * <p>A {@code value} on a {@code client} or {@code principal} param is REFUSED: that is the
     * "literal default" §6 names as a publish error, and for a principal it would be an author
     * supplying what the session alone may.
     */
    private static void checkLiteralValue(final JsonNode param, final String base, final String type,
            final String provenance, final String version, final BiConsumer<String, String> err) {
        final JsonNode value = param.path("value");
        final boolean declared = !value.isMissingNode() && !value.isNull();
        if (!"literal".equals(provenance)) {
            if (declared) {
                err.accept(base + "/value", "only a 'literal' param carries a 'value': this one's"
                        + " provenance is '" + provenance + "', so its value comes from "
                        + ("principal".equals(provenance) ? "the session" : "the client")
                        + " and a declared one would be ignored");
            }
            return;
        }
        if (MetadataVersions.below(version, 1, LITERAL_VALUE_MINOR)) {
            // FENCED, so the member is not read below the version that defines it — and the
            // requirement below is not imposed on a document that could not have satisfied it.
            if (declared) {
                err.accept(base + "/value", "a param's 'value' requires metadataVersion 1."
                        + LITERAL_VALUE_MINOR + " or later (document declares " + version + ")");
            }
            return;
        }
        if (!declared) {
            err.accept(base + "/value", "a 'literal' param's value comes from this declaration"
                    + " (ADR-0035 §6), so it must declare one — without it nothing supplies the"
                    + " param and the table is read unscoped");
            return;
        }
        if (!value.isValueNode()) {
            err.accept(base + "/value", "a param's 'value' is a scalar");
            return;
        }
        final Object coerced = ParamValues.fromLiteral(type, value);
        if (coerced == null) {
            err.accept(base + "/value", "'" + value.asText() + "' is not a valid " + type
                    + ("decimal".equals(type)
                            ? " — a decimal value takes the STRING form, e.g. \"1.50\", because JSON"
                                    + " parsing a number loses the scale"
                            : ""));
            return;
        }
        // ...and it must satisfy the param's OWN constraints, or the declaration refuses itself: a
        // value outside its `values`/`pattern` would be injected and then rejected at every
        // subscribe, which is a table nobody can read for a reason only this check can name.
        checkLiteralAgainstConstraints(param, base, type, value, coerced, err);
    }

    /** The declared value against the param's own `values`/`pattern` (#187). */
    private static void checkLiteralAgainstConstraints(final JsonNode param, final String base,
            final String type, final JsonNode value, final Object coerced,
            final BiConsumer<String, String> err) {
        final JsonNode values = param.path("values");
        if (values.isArray() && !values.isEmpty()) {
            final List<Object> entries = values.valueStream()
                    .map(entry -> ParamValues.fromEntry(type, entry))
                    .toList();
            if (entries.stream().anyMatch(java.util.Objects::isNull)) {
                // An entry that does not coerce is already reported by `checkConstraints`, and this
                // check cannot say anything true about a `values` list it cannot read: "not one of
                // them" would be a second complaint about one mistake, and possibly a wrong one. The
                // pattern branch below suppresses its duplicate for the same reason.
                return;
            }
            if (!entries.contains(coerced)) {
                err.accept(base + "/value", "the declared value " + value.asText()
                        + " is not one of this param's own 'values'");
                return;
            }
        }
        final JsonNode pattern = param.path("pattern");
        if (pattern.isTextual() && !pattern.asText().isBlank()) {
            try {
                if (!java.util.regex.Pattern.compile(pattern.asText())
                        .matcher(ParamValues.constraintText(coerced)).matches()) {
                    err.accept(base + "/value", "the declared value " + value.asText()
                            + " does not match this param's own 'pattern'");
                }
            } catch (final java.util.regex.PatternSyntaxException alreadyReported) {
                // checkConstraints has already refused the pattern itself; saying so twice about one
                // declaration is noise, and the document is refused either way.
            }
        }
    }

    /**
     * The two rules that make a scoped table's rows routable and distinguishable (§3).
     *
     * <p>Both are checked here because both are decidable here, and because a table that publishes
     * without them produces rows a consumer cannot attribute — which shows up as two directories'
     * files in one panel, a long way from this file.
     */
    private static void checkScopedTableContract(final JsonNode param, final String base,
            final String id, final @Nullable Map<String, String> columnTypes, final List<String> keyColumns,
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

    /**
     * Whether one `values` entry can be a value of the param's declared type (ADR-0035 §7, #186).
     *
     * <p>An entry that cannot is a **silently dead** enumeration member: it can never match any value
     * under any rendering, so the constraint quietly admits less than the author wrote. Refusing the
     * document tells them instead.
     *
     * <p>Checked with the same rule a real value takes, kind AND coercion, because the two halves catch
     * different things and only one of them catches the case that motivated this. A `decimal` entry
     * written as the JSON number {@code 12345678901234567890.12345} coerces perfectly well — Jackson
     * has already made it a double, so it arrives as {@code 1.2345678901234567E19} and parses to a
     * valid BigDecimal — and only the KIND rule notices the author's scale was gone before anything
     * here could see it. Hence the string form for a decimal, exactly as a `paramMap` literal takes.
     */
    private static boolean checkEntry(final JsonNode entry, final String type, final String base,
            final BiConsumer<String, String> err) {
        if (!ParamValues.entryKindMatches(type, entry)) {
            err.accept(base + "/values", "a '" + type + "' value cannot be written like " + entry
                    + ("decimal".equals(type)
                            ? " — a decimal takes the STRING form, e.g. \"1.50\", because JSON parses"
                                    + " a number as a double and the scale is lost"
                            : ""));
            return false;
        }
        if (ParamValues.fromEntry(type, entry) == null) {
            err.accept(base + "/values", "'" + entry.asText() + "' is not a valid " + type);
            return false;
        }
        return true;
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
                    if (!checkEntry(value, param.path("type").asText("string"), base, err)) {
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

}
