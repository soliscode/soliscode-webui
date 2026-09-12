package com.soliscode.webui.metadata;

import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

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

    /** Keys belonging to a later slice; refused by NAME, so the message says "not yet". */
    private static final Set<String> DEFERRED_KEYS = Set.of("intl");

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
        final Map<String, String> schema = tableColumns.get(table);
        for (int i = 0; i < columns.size(); i++) {
            final JsonNode column = columns.get(i);
            final JsonNode format = column.path("format");
            if (format.isMissingNode() || format.isNull()) {
                continue;
            }
            checkOne(column, format, base + "/config/columns/" + i, schema, schema == null,
                    version, err);
        }
    }

    private static void checkOne(final JsonNode column, final JsonNode format, final String base,
            final Map<String, String> schema, final boolean virtual, final String version,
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

        final String grammar = resolveGrammar(column, format, base, schema, virtual, err);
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
     * @return {@code "number"}, {@code "time"}, or {@code null} when an error was reported
     */
    private static String resolveGrammar(final JsonNode column, final JsonNode format,
            final String base, final Map<String, String> schema, final boolean virtual,
            final BiConsumer<String, String> err) {
        final String kind = format.isObject() ? format.path("kind").asText(null) : null;
        if (kind != null && !KINDS.contains(kind)) {
            err(err, base + "/format/kind", "a 'kind' is 'number' or 'time': " + kind);
            return null;
        }
        if (virtual) {
            if (kind == null) {
                err(err, base + "/format",
                        "a 'format' on a column of a VIRTUAL table requires a 'kind' ('number' or"
                                + " 'time'): the output schema is derived, so nothing else can say"
                                + " which grammar the pattern is written in");
                return null;
            }
            return kind;
        }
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

    /** @return the pattern, or {@code null} when the object form is malformed (already reported). */
    private static String readObjectForm(final JsonNode format, final String base,
            final BiConsumer<String, String> err) {
        for (final String deferred : new java.util.TreeSet<>(DEFERRED_KEYS)) {
            if (format.has(deferred)) {
                // Refused BY NAME, so the message says "not yet" rather than "never". A generic
                // unknown-key error would send an author looking for a typo in a key the ADR
                // documents, and an allow-list entry with no enforcement behind it would accept the
                // request and drop it.
                err(err, base + "/format/" + deferred, "'" + deferred
                        + "' is not supported in metadataVersion " + VERSION
                        + " (it belongs to the date grammar, which arrives with its own slice)");
                return null;
            }
        }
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

    /** Lexical comparison is wrong across a two-digit minor ("1.10" &lt; "1.9"), so compare numerically. */
    private static boolean versionBelow(final String version) {
        final String[] parts = version.split("\\.", -1);
        if (parts.length < 2) {
            return true;
        }
        try {
            final int major = Integer.parseInt(parts[0]);
            final int minor = Integer.parseInt(parts[1]);
            return major < 1 || (major == 1 && minor < 13);
        } catch (final NumberFormatException e) {
            return true;
        }
    }

    private static void err(final BiConsumer<String, String> sink, final String path, final String message) {
        sink.accept(path, message);
    }
}
