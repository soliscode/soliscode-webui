/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Publish-time validation of a view column's {@code format} (ADR-0034 §6, metadataVersion 1.13).
 *
 * <p>A {@code format} is a bare ICU decimal pattern — {@code "0.0'%'"} — or the object form carrying the
 * knobs no pattern can: {@code { "pattern": "¤#,##0.00", "currency": "USD" }}. The bare string is the
 * authoring surface and the object is the escape hatch; both are checked here, and the rendering happens
 * in the browser.
 *
 * <p><b>What this layer can and cannot see.</b> A source table declares every column's type or fails to
 * publish, so a format on a source-backed view column is fully checkable here. A virtual table's output
 * schema is derived and belongs to pipeline reconcile — the split
 * {@link MetadataValidator}{@code .validateAggregateFns} already documents (#135) — so a format on a
 * virtual-backed column gets its syntax checked here and its type checked there.
 *
 * <p><b>The ref check is new, and narrow on purpose.</b> A view column's {@code ref} is not resolved
 * against its table's schema anywhere today ("grid columns are unchecked too" — {@code validateChart}).
 * A publish-time type check whose premise is an unresolved ref validates nothing while appearing to
 * validate everything, so a column that declares a {@code format} must have a {@code ref} that resolves.
 * Columns with no format are untouched; the general ref-checking work (T9) keeps its own ticket.
 */
final class ColumnFormats {

    /** The types a NUMBER pattern may be pointed at. */
    private static final Set<String> NUMERIC_TYPES = Set.of("int64", "float64", "decimal");

    /**
     * The types a DATE pattern may be pointed at.
     *
     * <p>{@code int64} appears in both sets, and that is the point: epoch microseconds in an integer
     * column is a real thing, which is why {@code kind: "time"} exists as an override on exactly that
     * type — and why the grammar cannot be read off the type alone there.
     */
    private static final Set<String> TEMPORAL_TYPES = Set.of("timestamp", "int64");

    /** ECMA-402 rounding modes (ADR-0034 §2), named for the client, where rendering happens. */
    private static final Set<String> ROUNDING_MODES = Set.of(
            "halfExpand", "halfEven", "halfTrunc", "halfCeil", "halfFloor",
            "expand", "trunc", "ceil", "floor");

    /** Keys the {@code pattern} shape allows. */
    private static final Set<String> PATTERN_KEYS =
            Set.of("pattern", "roundingMode", "currency", "kind", "timeZone");

    /** The `Intl.NumberFormat` options an author may pass through (ADR-0034 §2's allow-list). */
    private static final Set<String> INTL_NUMBER_KEYS = Set.of(
            "style", "unit", "unitDisplay", "currency", "currencySign", "signDisplay", "notation",
            "compactDisplay", "useGrouping", "roundingMode", "minimumIntegerDigits",
            "minimumFractionDigits", "maximumFractionDigits", "minimumSignificantDigits",
            "maximumSignificantDigits");

    /** The `Intl.DateTimeFormat` options an author may pass through. */
    private static final Set<String> INTL_DATE_KEYS = Set.of("dateStyle", "timeStyle", "timeZone");

    /** What this framework adds on top of `Intl`, in either grammar. */
    private static final Set<String> INTL_EXTRA_KEYS = Set.of("prefix", "suffix", "scale");

    /** Enumerated `Intl` values, so a typo is an error here rather than a throw in a cell. */
    private static final Set<String> STYLES = Set.of("decimal", "percent", "currency", "unit");
    private static final Set<String> NOTATIONS =
            Set.of("standard", "scientific", "engineering", "compact");
    private static final Set<String> COMPACT_DISPLAYS = Set.of("short", "long");
    private static final Set<String> UNIT_DISPLAYS = Set.of("short", "long", "narrow");
    private static final Set<String> SIGN_DISPLAYS =
            Set.of("auto", "never", "always", "exceptZero", "negative");
    private static final Set<String> CURRENCY_SIGNS = Set.of("standard", "accounting");
    private static final Set<String> STYLES_DATE = Set.of("full", "long", "medium", "short");
    private static final Set<String> USE_GROUPING = Set.of("always", "auto", "min2");

    /** The options whose value is one of a fixed set, each mapped to that set. */
    private static final Map<String, Set<String>> ENUMERATED_OPTIONS = Map.of(
            "style", STYLES,
            "notation", NOTATIONS,
            "compactDisplay", COMPACT_DISPLAYS,
            "unitDisplay", UNIT_DISPLAYS,
            "signDisplay", SIGN_DISPLAYS,
            "currencySign", CURRENCY_SIGNS,
            "roundingMode", ROUNDING_MODES,
            "dateStyle", STYLES_DATE,
            "timeStyle", STYLES_DATE);

    /**
     * The sanctioned ECMA-402 unit identifiers (Table: Single units).
     *
     * <p>Enumerated rather than shape-checked, because {@code Intl} raises a RangeError for anything
     * outside this list — {@code style: 'unit', unit: 'furlong'} is a throw in a cell, not a fallback.
     * The JDK has no equivalent register the way it does for currencies, so the list is written out;
     * it is fixed by the specification rather than by locale data, and
     * {@code metadata/vectors/format/intl.json} holds both ends to it.
     */
    private static final Set<String> UNITS = Set.of(
            "acre", "bit", "byte", "celsius", "centimeter", "day", "degree", "fahrenheit",
            "fluid-ounce", "foot", "gallon", "gigabit", "gigabyte", "gram", "hectare", "hour",
            "inch", "kilobit", "kilobyte", "kilogram", "kilometer", "liter", "megabit", "megabyte",
            "meter", "microsecond", "mile", "mile-scandinavian", "milliliter", "millimeter",
            "millisecond", "minute", "month", "nanosecond", "ounce", "percent", "petabyte", "pound",
            "second", "stone", "terabit", "terabyte", "week", "yard", "year");

    /**
     * Options that make an exact value INEXACT, and are therefore refused on a {@code DECIMAL}
     * column (ADR-0034 §6).
     *
     * <p>Compact notation and unit selection both divide by a magnitude the reader has to infer, and
     * {@code scale} multiplies. A {@code DECIMAL} is a value someone chose to keep exact; a column
     * wanting a compact summary of one wants a derived column, computed where the value still is.
     */
    private static final Set<String> INEXACT_ON_DECIMAL = Set.of("notation", "style", "scale");

    /** The grammars a {@code kind} may name (ADR-0034 §6). */
    private static final Set<String> KINDS = Set.of("number", "time");

    private static final String VERSION = "1.13";

    private ColumnFormats() {
    }

    /**
     * Check every {@code format} declared by a view's columns.
     *
     * @param view          the view node
     * @param base          its JSON-pointer-ish path, for error messages
     * @param tableColumns  column→type per SOURCE table; a virtual table is absent from this map
     * @param version       the document's {@code metadataVersion}
     * @param err           the error sink
     */
    static void check(final JsonNode view, final String base,
            final Map<String, Map<String, String>> tableColumns,
            final String version, final BiConsumer<String, String> err) {
        // A view's columns are a presentation overlay inside its `config`, not on the view itself —
        // the same place the interpreter reads them from. Reading `view.columns` finds nothing and
        // validates nothing, which is indistinguishable from a document with no formats.
        final JsonNode columns = view.path("config").path("columns");
        if (!columns.isArray()) {
            return;
        }
        final String table = view.path("table").asText("");
        // Null for a table absent from the map: a VIRTUAL table, whose output schema is derived.
        final @Nullable Map<String, String> schema = tableColumns.get(table);
        for (int i = 0; i < columns.size(); i++) {
            final JsonNode column = columns.get(i);
            final JsonNode format = column.path("format");
            if (format.isMissingNode() || format.isNull()) {
                continue;
            }
            checkOne(column, format, base + "/config/columns/" + i, schema, version, err);
        }
    }

    private static void checkOne(final JsonNode column, final JsonNode format, final String base,
            final @Nullable Map<String, String> schema, final String version,
            final BiConsumer<String, String> err) {
        if (versionBelow(version)) {
            err(err, base + "/format", "a column 'format' requires metadataVersion " + VERSION
                    + " or later (document declares " + version + ")");
            return;
        }
        final String pattern;
        String currency = null;
        if (format.isTextual()) {
            pattern = format.asText();
        } else if (format.isObject() && format.has("intl")) {
            // The other half of the discriminated union (ADR-0034 §2). Its own path entirely: an
            // `intl` format has no pattern to parse and no currency placeholder to match, and the
            // grammar still decides which allow-list applies.
            checkIntlForm(column, format, base, schema, err);
            return;
        } else if (format.isObject()) {
            pattern = readObjectForm(format, base, err);
            if (pattern == null) {
                return;
            }
            currency = format.path("currency").asText(null);
        } else {
            err(err, base + "/format",
                    "a 'format' is a pattern string or an object carrying a 'pattern'");
            return;
        }

        checkPattern(column, format, pattern, currency, base, schema, err);
    }

    /** A pattern-form {@code format}: its grammar, the pattern in that grammar, and its currency. */
    private static void checkPattern(final JsonNode column, final JsonNode format, final String pattern,
            final @Nullable String currency, final String base, final @Nullable Map<String, String> schema,
            final BiConsumer<String, String> err) {
        final String grammar = resolveGrammar(column, format, base, schema, err);
        if (grammar == null) {
            return; // already reported; nothing can be said about a pattern with no grammar
        }
        boolean needsCurrency = false;
        try {
            if ("time".equals(grammar)) {
                DatePattern.check(pattern);
            } else {
                needsCurrency = FormatPattern.check(pattern);
            }
        } catch (final IllegalArgumentException e) {
            err(err, base + "/format",
                    "invalid " + ("time".equals(grammar) ? "date" : "number") + " format pattern: "
                            + e.getMessage());
            return;
        }
        checkCurrency(needsCurrency, currency, base, err);
    }

    /** The {@code currency} a pattern's {@code ¤} needs, or must not have without one. */
    private static void checkCurrency(final boolean needsCurrency, final @Nullable String currency,
            final String base, final BiConsumer<String, String> err) {
        // `¤` resolves against the VIEWER's locale when no code is given, so the same amount would
        // render as a different currency — and, in a currency with no minor unit, a different value —
        // per reader. The code is required rather than defaulted (ADR-0034 §6).
        if (needsCurrency && (currency == null || currency.isBlank())) {
            err(err, base + "/format",
                    "a pattern containing '¤' requires a 'currency' (an ISO-4217 code)");
        }
        if (!needsCurrency && currency != null) {
            err(err, base + "/format/currency",
                    "'currency' is meaningless without a '¤' in the pattern");
        } else if (needsCurrency && currency != null && !currency.isBlank()
                && !isCurrencyCode(currency)) {
            // `else if`, so one mistake yields one error: a `currency` with no `¤` used to report
            // both "meaningless" and "not an ISO-4217 code", and a blank one reported a malformed
            // code naming nothing on top of the "required" error already recorded above.
            err(err, base + "/format/currency", "not an ISO-4217 currency code: " + currency);
        }
    }

    /**
     * Which grammar this column's {@code format} is written in — the rule both ends apply (§6).
     *
     * <p>A SOURCE table declares the column's type and that answers it, so a {@code kind} is refused:
     * one that agrees is a second source of truth for the same fact, and one that disagrees is a
     * contradiction. The single exception is {@code int64}, where epoch microseconds in an integer
     * column is a real thing and the type genuinely does not say.
     *
     * <p>A VIRTUAL table's output schema is derived, so nobody can infer it and {@code kind} is
     * REQUIRED. Publish knows the table is virtual even when it does not know the column's type, so
     * it can demand the one thing nobody else can supply.
     *
     * @param schema the source table's column→type, or null for a VIRTUAL table
     * @return {@code "number"}, {@code "time"}, or {@code null} when an error was reported
     */
    private static @Nullable String resolveGrammar(final JsonNode column, final JsonNode format,
            final String base, final @Nullable Map<String, String> schema,
            final BiConsumer<String, String> err) {
        final String kind = format.isObject() ? format.path("kind").asText(null) : null;
        if (kind != null && !KINDS.contains(kind)) {
            err(err, base + "/format/kind", "a 'kind' is 'number' or 'time': " + kind);
            return null;
        }
        if (schema == null) {
            if (kind == null) {
                err(err, base + "/format",
                        "a 'format' on a column of a VIRTUAL table requires a 'kind' ('number' or"
                                + " 'time'): the output schema is derived, so nothing else can say"
                                + " which grammar the pattern is written in");
                return null;
            }
            return kind;
        }
        return resolveDeclaredGrammar(column, kind, base, schema, err);
    }

    /** {@link #resolveGrammar} for a SOURCE table, whose declared column type answers the question. */
    private static @Nullable String resolveDeclaredGrammar(final JsonNode column, final @Nullable String kind,
            final String base, final Map<String, String> schema, final BiConsumer<String, String> err) {
        final String ref = column.path("ref").asText("");
        if (ref.isEmpty()) {
            err(err, base + "/ref", "a column declaring a 'format' requires a 'ref'");
            return null;
        }
        final String type = schema.get(ref);
        if (type == null) {
            err(err, base + "/ref",
                    "a column declaring a 'format' must reference a declared column: " + ref);
            return null;
        }
        final boolean numeric = NUMERIC_TYPES.contains(type);
        final boolean temporal = TEMPORAL_TYPES.contains(type);
        if (!numeric && !temporal) {
            err(err, base + "/format",
                    "a format pattern needs a numeric or timestamp column; '" + ref + "' is " + type);
            return null;
        }
        if (kind == null) {
            return temporal && !numeric ? "time" : "number";
        }
        // `int64` is the one type where a `kind` adds something the declaration does not carry.
        if ("int64".equals(type) && "time".equals(kind)) {
            return "time";
        }
        err(err, base + "/format/kind", "'kind' is redundant on a column whose type is declared ('"
                + ref + "' is " + type + "); it is only for a VIRTUAL table's derived columns, and"
                + " for an 'int64' carrying epoch microseconds (\"time\")");
        return null;
    }

    /**
     * The {@code intl} shape (ADR-0034 §2) — the escape hatch for what a fixed pattern cannot say.
     *
     * <p>Every key is checked against the allow-list for its GRAMMAR, and every enumerated value
     * against its own set, because {@code Intl} raises for a bad one at CONSTRUCTION — in the
     * browser, while painting a cell. Publish is where an author can still be told.
     */
    private static void checkIntlForm(final JsonNode column, final JsonNode format,
            final String base, final @Nullable Map<String, String> schema,
            final BiConsumer<String, String> err) {
        final var names = format.fieldNames();
        while (names.hasNext()) {
            final String name = names.next();
            if (!"intl".equals(name) && !"kind".equals(name)) {
                err(err, base + "/format/" + name, "'" + name
                        + "' does not belong beside 'intl'; exactly one of 'pattern' or 'intl'"
                        + " carries a format, and its options are nested inside it");
                return;
            }
        }
        final JsonNode intl = format.path("intl");
        if (!intl.isObject() || intl.isEmpty()) {
            err(err, base + "/format/intl", "'intl' requires a non-empty object of options");
            return;
        }
        final String grammar = resolveGrammar(column, format, base, schema, err);
        if (grammar == null) {
            return; // already reported
        }
        final boolean temporal = "time".equals(grammar);
        final @Nullable String type = schema == null ? null : schema.get(column.path("ref").asText(""));
        final var keys = intl.fieldNames();
        while (keys.hasNext()) {
            checkIntlKey(intl, keys.next(), temporal, type, base, err);
        }
        checkIntlCombinations(intl, base, err);
    }

    /** The {@code intl} options that are each legal and illegal together, which {@code Intl} raises for. */
    private static void checkIntlCombinations(final JsonNode intl, final String base,
            final BiConsumer<String, String> err) {
        if ("unit".equals(intl.path("style").asText("")) && !intl.has("unit")) {
            err(err, base + "/format/intl", "style 'unit' requires a 'unit'");
        }
        if ("currency".equals(intl.path("style").asText("")) && !intl.has("currency")) {
            err(err, base + "/format/intl", "style 'currency' requires a 'currency'");
        }
        checkPair(intl, "minimumFractionDigits", "maximumFractionDigits", base, err);
        checkPair(intl, "minimumSignificantDigits", "maximumSignificantDigits", base, err);
    }

    /**
     * One {@code intl} option: one of ours, or allowed by the grammar and, on a {@code decimal}
     * column, not one that makes the value inexact — and then a legal value for it.
     */
    private static void checkIntlKey(final JsonNode intl, final String key, final boolean temporal,
            final @Nullable String type, final String base, final BiConsumer<String, String> err) {
        if (INTL_EXTRA_KEYS.contains(key)) {
            checkIntlExtra(intl, key, base, type, err);
            return;
        }
        final Set<String> allowed = temporal ? INTL_DATE_KEYS : INTL_NUMBER_KEYS;
        if (!allowed.contains(key)) {
            err(err, base + "/format/intl/" + key, "unknown " + (temporal ? "date" : "number")
                    + " option: " + key + " (allowed: " + new java.util.TreeSet<>(allowed) + ")");
            return;
        }
        if ("decimal".equals(type) && INEXACT_ON_DECIMAL.contains(key)) {
            err(err, base + "/format/intl/" + key, "'" + key + "' makes an exact value inexact"
                    + " and is not allowed on a 'decimal' column; a column wanting a compact or"
                    + " rescaled summary of an exact value wants a derived column, computed"
                    + " where the value still is exact");
            return;
        }
        checkIntlValue(intl, key, base, err);
    }

    /**
     * A minimum above its maximum, which {@code Intl} raises for.
     *
     * <p>Both pairs, because a first draft checked only the fraction one and
     * {@code minimumSignificantDigits: 4} beside {@code maximumSignificantDigits: 2} published clean.
     * No allow-list can describe this: each key is legal, the combination is not.
     */
    private static void checkPair(final JsonNode intl, final String minKey, final String maxKey,
            final String base, final BiConsumer<String, String> err) {
        if (!intl.path(minKey).isIntegralNumber() || !intl.path(maxKey).isIntegralNumber()) {
            return;
        }
        if (intl.path(minKey).asInt() > intl.path(maxKey).asInt()) {
            err(err, base + "/format/intl", minKey + " is above " + maxKey);
        }
    }

    /**
     * {@code prefix}/{@code suffix}/{@code scale} — ours, not {@code Intl}'s. {@code type} is the
     * column's declared type, or null when it is not known (a VIRTUAL table's derived column).
     */
    private static void checkIntlExtra(final JsonNode intl, final String key, final String base,
            final @Nullable String type, final BiConsumer<String, String> err) {
        if (!"scale".equals(key)) {
            if (!intl.path(key).isTextual()) {
                err(err, base + "/format/intl/" + key, "'" + key + "' is a string");
            }
            return;
        }
        if (!intl.path("scale").isNumber()) {
            err(err, base + "/format/intl/scale", "'scale' is a number");
            return;
        }
        if ("decimal".equals(type)) {
            err(err, base + "/format/intl/scale", "'scale' multiplies, which is the one operation a"
                    + " 'decimal' column exists to avoid; rescale it in the pipeline, where the"
                    + " value is still exact");
        }
    }

    /** One enumerated or ranged option value. */
    private static void checkIntlValue(final JsonNode intl, final String key, final String base,
            final BiConsumer<String, String> err) {
        final JsonNode value = intl.path(key);
        final String path = base + "/format/intl/" + key;
        final Set<String> oneOf = ENUMERATED_OPTIONS.get(key);
        if (oneOf != null) {
            requireOneOf(value, oneOf, path, err);
            return;
        }
        switch (key) {
            case "currency" -> {
                if (!isText(value, ColumnFormats::isCurrencyCode)) {
                    err(err, path, "not an ISO-4217 currency code: " + value.asText(""));
                }
            }
            case "useGrouping" -> {
                // `Intl` raises for any other string. "a boolean or a string" was too loose, and
                // `useGrouping: "sometimes"` published clean and threw in a cell.
                if (!value.isBoolean() && !isText(value, USE_GROUPING::contains)) {
                    err(err, path, "'useGrouping' is a boolean or one of "
                            + new java.util.TreeSet<>(USE_GROUPING));
                }
            }
            case "minimumIntegerDigits", "minimumSignificantDigits", "maximumSignificantDigits" -> {
                // 1..21. A first draft applied "0..21 for all five" digit keys, called it one rule
                // rather than five near-identical ones, and was wrong twice over: `Intl` raises for
                // a significant-digit count of ZERO, and allows fraction digits far past 21. The
                // ranges are per-key because `Intl`'s are.
                requireIntegerIn(value, 1, 21, key, path, err);
            }
            case "minimumFractionDigits", "maximumFractionDigits" ->
                requireIntegerIn(value, 0, 100, key, path, err);
            case "timeZone" -> {
                if (!isText(value, ColumnFormats::isTimeZone)) {
                    err(err, path, "not a known IANA time zone: " + value.asText(""));
                }
            }
            case "unit" -> {
                if (!isText(value, UNITS::contains)) {
                    err(err, path, "not a sanctioned ECMA-402 unit: " + value.asText(""));
                }
            }
            default -> {
                // every allow-listed key is handled above
            }
        }
    }

    /** Whether {@code value} is a string {@code accepted} admits. */
    private static boolean isText(final JsonNode value, final Predicate<String> accepted) {
        return value.isTextual() && accepted.test(value.asText());
    }

    private static void requireIntegerIn(final JsonNode value, final int low, final int high,
            final String key, final String path, final BiConsumer<String, String> err) {
        if (!value.isIntegralNumber() || value.asInt() < low || value.asInt() > high) {
            err(err, path, "'" + key + "' is an integer in " + low + ".." + high);
        }
    }

    private static void requireOneOf(final JsonNode value, final Set<String> allowed,
            final String path, final BiConsumer<String, String> err) {
        if (!value.isTextual() || !allowed.contains(value.asText())) {
            err(err, path, "must be one of " + new java.util.TreeSet<>(allowed) + ": "
                    + value.asText(""));
        }
    }

    /** A zone the JDK knows. `Intl` raises a RangeError for an unknown one, in a cell. */
    private static boolean isTimeZone(final String zone) {
        return java.time.ZoneId.getAvailableZoneIds().contains(zone);
    }

    /** @return the pattern, or {@code null} when the object form is malformed (already reported). */
    private static @Nullable String readObjectForm(final JsonNode format, final String base,
            final BiConsumer<String, String> err) {
        final var names = format.fieldNames();
        while (names.hasNext()) {
            final String name = names.next();
            if (!PATTERN_KEYS.contains(name)) {
                err(err, base + "/format/" + name, "unknown format key: " + name
                        + " (allowed: " + new java.util.TreeSet<>(PATTERN_KEYS) + ")");
            }
        }
        final JsonNode pattern = format.path("pattern");
        if (!pattern.isTextual() || pattern.asText().isEmpty()) {
            err(err, base + "/format", "the object form of 'format' requires a 'pattern'");
            return null;
        }
        final String mode = format.path("roundingMode").asText(null);
        if (mode != null && !ROUNDING_MODES.contains(mode)) {
            err(err, base + "/format/roundingMode", "unknown rounding mode: " + mode
                    + " (known: " + new java.util.TreeSet<>(ROUNDING_MODES) + ")");
        }
        return pattern.asText();
    }

    /**
     * A REAL ISO-4217 code, not merely three capitals.
     *
     * <p>{@code [A-Z]{3}} accepts {@code ZZZ}, which is shaped like a code and is not one — and the
     * error message promises ISO-4217, so the check should mean it. {@code Currency.getInstance}
     * carries the actual register, and the client's {@code Intl.NumberFormat} will refuse the same
     * codes at render time; failing at publish is the difference between an author seeing it and a
     * viewer seeing it.
     */
    private static boolean isCurrencyCode(final String code) {
        if (!code.matches("[A-Z]{3}")) {
            return false; // cheap, and keeps the message honest for obviously-wrong input
        }
        try {
            java.util.Currency.getInstance(code);
            return true;
        } catch (final IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean versionBelow(final String version) {
        return MetadataVersions.below(version, 1, 13);
    }

    private static void err(final BiConsumer<String, String> sink, final String path, final String message) {
        sink.accept(path, message);
    }
}
