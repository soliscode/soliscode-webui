package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.soliscode.webui.common.field.ScopeValues;

/**
 * A source table's declared param, as the UI-SERVER tier needs it at subscribe time (ADR-0035 §6, §7).
 *
 * <p>Publish has already checked that this declaration is well-formed. This is the other half, and the
 * ADR was corrected to say so: <strong>publish constrains the DECLARATION; the server validates the
 * VALUE.</strong> The only values a {@code client} param ever has are typed by a user long after
 * publish, so a constraint that is only checked at publish is not checked at all.
 *
 * @param id         the name a value travels under — what the client sends and the source receives
 * @param column     the column a row carries it in, and what a view param binds to; defaults to id
 * @param type       the declared scalar type, which the incoming value is coerced to
 * @param required   whether a subscription without it can exist at all
 * @param provenance where the value may come from: {@code client}, {@code literal} or {@code principal}
 * @param values     the enumeration the value must belong to, or empty for unconstrained
 * @param pattern    the regex the value must match, or null for unconstrained
 */
public record ScopeParam(String id, String column, String type, boolean required,
        String provenance, List<String> values, Pattern pattern) {

    /** A param whose value comes from the session and from nothing else (§6). */
    public static final String PROVENANCE_PRINCIPAL = "principal";

    /**
     * The largest precision and scale magnitude a decimal scope value may carry (ADR-0035 §7).
     *
     * <p>A param is untrusted input reaching a plugin, and `1E+2000000000` is thirteen bytes on the
     * wire whose `toPlainString()` is a two-billion-character String. Canonicalising renders through
     * exactly that, so without a bound the canonical form is an amplifier on every subscribe. A param
     * must be a key column and is a user-supplied identity value, so this refuses nothing legitimate;
     * a source's own high-scale NUMERIC is a ROW concern, and rows are never canonicalised.
     */
    static final int MAX_DECIMAL_DIGITS = 128;

    public ScopeParam {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(column, "column");
        values = List.copyOf(values);
    }

    /** Parse one declared param. Publish has already validated the shape; this reads it. */
    static ScopeParam of(final JsonNode node) {
        final String id = node.path("id").asText("");
        final List<String> enumeration = node.path("values").isArray()
                ? node.path("values").valueStream().map(JsonNode::asText).toList()
                : List.of();
        final String regex = node.path("pattern").asText("");
        return new ScopeParam(id, node.path("column").asText(id), node.path("type").asText("string"),
                node.path("required").asBoolean(false),
                node.path("provenance").asText("client"), enumeration,
                regex.isEmpty() ? null : Pattern.compile(regex));
    }

    /**
     * Value equality, because {@link Pattern} has IDENTITY equality.
     *
     * <p>A record's generated {@code equals} would make two parses of the same document unequal the
     * moment a param declares a {@code pattern} — and {@code VirtualTableCatalog.Compiled} carries
     * these, so {@code VirtualTableService.unchanged()} would answer false on every activation and
     * tear down and rebuild every virtual table (fencing their subscribers on the way) when nothing
     * had changed. Invisible in slice 5a, which serves none of these tables; live the moment 5b does.
     */
    @Override
    public boolean equals(final Object other) {
        if (!(other instanceof final ScopeParam that)) {
            return false;
        }
        return required == that.required && id.equals(that.id) && column.equals(that.column)
                && Objects.equals(type, that.type) && Objects.equals(provenance, that.provenance)
                && values.equals(that.values) && Objects.equals(regex(), that.regex());
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, column, type, required, provenance, values, regex());
    }

    /** The pattern as its SOURCE, which is the part that carries meaning. */
    private String regex() {
        return pattern == null ? null : pattern.pattern();
    }

    /** Whether a client may supply this param's value at all (§6: a principal param's may not). */
    public boolean clientSuppliable() {
        return !PROVENANCE_PRINCIPAL.equals(provenance);
    }

    /**
     * Coerce an incoming value to this param's DECLARED type, or null when it cannot be.
     *
     * <p>The declared type is the authority, not the wire carrier: a client may send a pid as the
     * string "4821" and the param says int64, so the scope must hold 4821L or it will never equal the
     * int64 a row carries. Comparing 4821L to "4821" is the shape of bug that renders an empty panel
     * and explains nothing.
     */
    public Object coerce(final Object raw) {
        if (raw == null) {
            return null;
        }
        final String text = String.valueOf(raw);
        try {
            return switch (type) {
                // NOT `Number.longValue()`, which TRUNCATES: a float64 1.9 sent for an int64 param
                // would become 1 and scope the subscription to a process nobody named, and 1e100 would
                // become some arbitrary long. A value that is not an integer is not a narrower scope,
                // it is a different value — so it is refused rather than rounded into one.
                case "int64", "timestamp" -> exactLong(raw, text);
                case "float64" -> raw instanceof final Number number
                        ? number.doubleValue() : Double.valueOf(text.trim());
                // #186: canonical by CONSTRUCTION, so one logical scope is one map key. Inside this
                // try on purpose — `stripTrailingZeros()` throws ArithmeticException on a value like
                // 100E+2147483647, and an escape here leaves `VirtualScopes.compile` at reconcile,
                // taking the whole catalog down with an opaque message (#188's shape).
                case "decimal" -> boundedDecimal(text.trim());
                // NOT `Boolean.valueOf`, which maps EVERY non-"true" string to false: "lol-nope" would
                // resolve to a real scope of `false`, and a `values`/`pattern` constraint would then
                // check that fabricated value rather than what arrived.
                case "bool" -> exactBool(raw, text);
                default -> text;
            };
        } catch (final NumberFormatException | ArithmeticException e) {
            return null;   // a value that is not of its declared type is not a narrower scope
        }
    }

    /**
     * A canonical decimal within bounds, or null.
     *
     * <p>The bound sits between the STRIP and the RENDER, and the order is the whole point.
     * {@code stripTrailingZeros()} neither expands digits nor throws on the amplifying value, so it is
     * safe to run first — and running it first is what lets a spelling the canonical form erases pass:
     * `1.` followed by 130 zeros has scale 131 and is just `1`. But {@code toPlainString()}, the second
     * half of the canonical form, is the amplifier itself: `1E+2000000000` renders as a
     * two-billion-character String. Bounding "after canonicalisation" therefore means after the whole
     * value has already been built, which is an OutOfMemoryError rather than a rejection — found by
     * running it.
     */
    private static Object boundedDecimal(final String text) {
        final java.math.BigDecimal stripped = new java.math.BigDecimal(text).stripTrailingZeros();
        if (stripped.precision() > MAX_DECIMAL_DIGITS
                || Math.abs((long) stripped.scale()) > MAX_DECIMAL_DIGITS) {
            return null;
        }
        return ScopeValues.canonical(stripped);
    }

    /** A long, or null — never a truncation and never an overflow. */
    private static Object exactLong(final Object raw, final String text) {
        if (raw instanceof final Long value) {
            return value;
        }
        if (raw instanceof final Integer value) {
            return value.longValue();
        }
        if (raw instanceof final Number number) {
            // Round-trip through BigDecimal so a non-integral or out-of-range value throws rather
            // than silently narrowing: `longValueExact` is the whole point of this branch.
            return new java.math.BigDecimal(number.toString()).longValueExact();
        }
        return Long.valueOf(text.trim());
    }

    /** A boolean, or null for anything that is not exactly `true` or `false`. */
    private static Object exactBool(final Object raw, final String text) {
        if (raw instanceof final Boolean value) {
            return value;
        }
        final String trimmed = text.trim();
        if ("true".equalsIgnoreCase(trimmed)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(trimmed)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * Whether {@code value} satisfies this param's declared constraints.
     *
     * <p><strong>Renamed from {@code permits(String)} on purpose.</strong> Widening the parameter to
     * {@code Object} would not have broken a single caller — {@code String.valueOf(x)} satisfies it
     * silently — so every one of the three would have gone on comparing a rendering while believing it
     * compared a value. The rename is what makes a missed call site a compile error instead of a
     * remembering exercise, which matters most at the virtual boundary, where a caller that forgot
     * would silently disagree with the resolver about what a source may see.
     *
     * <p>Checked against the value that ARRIVED, not against the declaration — which is the whole
     * point. A `values` enumeration or a `pattern` that publish merely confirmed to be well-formed
     * constrains nothing until something compares a real value to it.
     */
    public boolean permitsValue(final Object value) {
        if (!values.isEmpty() && values.stream().noneMatch(entry -> admits(entry, value))) {
            return false;
        }
        return pattern == null || pattern.matcher(text(value)).matches();
    }

    /**
     * Whether one declared `values` entry admits this value.
     *
     * <p>Numerically for a decimal, because #186 made two spellings ONE scope: an enumeration that
     * admitted `1.50` and refused `1.5` would be the same defect displaced into the constraint layer.
     * Entries are declared as strings, so the comparison parses the entry — an entry that is not a
     * decimal cannot match a decimal value under any rendering, which is why publish refuses one.
     */
    private static boolean admits(final String entry, final Object value) {
        if (value instanceof final java.math.BigDecimal decimal) {
            try {
                return new java.math.BigDecimal(entry.trim()).compareTo(decimal) == 0;
            } catch (final NumberFormatException notANumber) {
                return false;
            }
        }
        return entry.equals(text(value));
    }

    /**
     * The text a `pattern` is matched against.
     *
     * <p>`toPlainString()` for a decimal, NOT `String.valueOf`: the canonical `0.0000001` renders as
     * `1E-7` through `toString()` and `0.0000001` through `toPlainString()`, and leaving each caller to
     * pick would reintroduce the drift this typed signature exists to remove. Every other type is
     * unchanged from `String.valueOf` — said out loud because a rule pinned for one type of four is
     * half-pinned. A pattern on a numeric param therefore constrains the canonical form and not the
     * digits a client typed; an author who needs to constrain the spelling wants a `string` param.
     */
    private static String text(final Object value) {
        return value instanceof final java.math.BigDecimal decimal
                ? decimal.toPlainString()
                : String.valueOf(value);
    }
}
