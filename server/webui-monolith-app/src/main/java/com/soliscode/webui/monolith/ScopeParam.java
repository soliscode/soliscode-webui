package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;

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
                case "decimal" -> new java.math.BigDecimal(text.trim());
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
     * <p>Checked against the value that ARRIVED, not against the declaration — which is the whole
     * point. A `values` enumeration or a `pattern` that publish merely confirmed to be well-formed
     * constrains nothing until something compares a real value to it.
     */
    public boolean permits(final String value) {
        if (!values.isEmpty() && !values.contains(value)) {
            return false;
        }
        return pattern == null || pattern.matcher(value).matches();
    }
}
