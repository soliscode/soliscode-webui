package com.soliscode.webui.metadata;

import java.math.BigInteger;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;

/**
 * Whether a value is assignable to a setting declaration: its type, enum membership and numeric bounds
 * (#271, ADR-0045 D7).
 *
 * <p>This is the server's copy of the client's {@code valueMatchesDeclaration}
 * ({@code client/packages/settings/src/settings-service.ts}), which the settings service applies to every
 * write, load and revalidation. Both run {@code metadata/vectors/setting-values/setting-values.json}, so
 * they cannot drift. The client rule is the reference: where JavaScript is surprising (a {@code decimal}
 * string is anything {@code Number()} parses, hex included), this reproduces it rather than tidying it,
 * because a stricter server would refuse a default the client renders and a looser one would publish a
 * default the client discards.
 *
 * <p>{@code soundRef} and {@code action} are not covered: a {@code soundRef}'s value is checked by
 * {@link AssetRef}, and an {@code action} has no value (ADR-0023).
 */
final class SettingValues {

    /** The types this rule covers. */
    static final Set<String> COVERED_TYPES =
            Set.of("boolean", "string", "color", "enum", "integer", "number", "duration", "decimal");

    /** JavaScript's StrDecimalLiteral without {@code Infinity}, which is never finite. */
    private static final Pattern JS_DECIMAL =
            Pattern.compile("[+-]?(?:[0-9]+\\.?[0-9]*|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?");

    /** JavaScript's NonDecimalIntegerLiteral: no sign, no separators. */
    private static final Pattern JS_NON_DECIMAL =
            Pattern.compile("0(?:[xX][0-9a-fA-F]+|[oO][0-7]+|[bB][01]+)");

    private SettingValues() {
    }

    /**
     * @param declaration the raw declaration object ({@code type}, {@code values}, {@code minimum},
     *                    {@code maximum})
     * @param value       the candidate value; a Java {@code null} is treated as JSON null
     * @return whether the value is assignable; false for a type this rule does not cover
     */
    static boolean matches(final JsonNode declaration, final JsonNode value) {
        final JsonNode v = value == null ? NullNode.getInstance() : value;
        return switch (declaration.path("type").asText("")) {
            case "boolean" -> v.isBoolean();
            case "string", "color" -> v.isTextual();
            case "enum" -> enumMember(declaration.path("values"), v);
            case "integer" -> v.isNumber() && isFinite(v.asDouble())
                    && v.asDouble() == Math.rint(v.asDouble()) && withinBounds(declaration, v.asDouble());
            case "number", "duration" -> v.isNumber() && isFinite(v.asDouble())
                    && withinBounds(declaration, v.asDouble());
            case "decimal" -> decimal(declaration, v);
            default -> false;
        };
    }

    /**
     * Publish check: a declared {@code default} must be a value its own declaration accepts. Called from
     * {@code MetadataValidator.validateSettings} at EVERY metadata version, for the {@code soundRef}
     * reason recorded there: the client reads {@code settings[]} at every version, and from #271 it
     * DROPS a default that fails this rule, so a document publishing one would declare a default nobody
     * sees. Absent or null means no default. Types outside {@link #COVERED_TYPES} are skipped:
     * {@code soundRef} is {@link AssetRef}'s, {@code action} has no value, and an unknown type is
     * dropped whole by the client.
     */
    static void checkDefault(final JsonNode declaration, final String path,
            final BiConsumer<String, String> err) {
        final JsonNode value = declaration.path("default");
        final String type = declaration.path("type").asText("");
        if (value.isMissingNode() || value.isNull() || !COVERED_TYPES.contains(type)) {
            return;
        }
        if (!matches(declaration, value)) {
            err.accept(path + "/default", "setting default " + value + " is not a valid '" + type
                    + "' value for this declaration (type, enum values or minimum/maximum)");
        }
    }

    private static boolean decimal(final JsonNode declaration, final JsonNode v) {
        final double n;
        if (v.isNumber()) {
            n = v.asDouble();
        } else if (v.isTextual()) {
            n = jsNumber(v.asText());
        } else {
            return false;
        }
        return isFinite(n) && withinBounds(declaration, n);
    }

    /** JavaScript {@code === } over JSON primitives: objects and arrays never match, numbers by value. */
    private static boolean enumMember(final JsonNode values, final JsonNode v) {
        if (!values.isArray()) {
            return false;
        }
        for (final JsonNode candidate : values) {
            if (strictEquals(candidate, v)) {
                return true;
            }
        }
        return false;
    }

    private static boolean strictEquals(final JsonNode a, final JsonNode b) {
        if (a.isNumber() && b.isNumber()) {
            return a.asDouble() == b.asDouble();
        }
        if (a.isTextual() && b.isTextual()) {
            return a.asText().equals(b.asText());
        }
        if (a.isBoolean() && b.isBoolean()) {
            return a.asBoolean() == b.asBoolean();
        }
        return a.isNull() && b.isNull();
    }

    private static boolean withinBounds(final JsonNode declaration, final double n) {
        final JsonNode min = declaration.path("minimum");
        if (min.isNumber() && isFinite(min.asDouble()) && n < min.asDouble()) {
            return false;
        }
        final JsonNode max = declaration.path("maximum");
        return !(max.isNumber() && isFinite(max.asDouble()) && n > max.asDouble());
    }

    private static boolean isFinite(final double d) {
        return !Double.isNaN(d) && !Double.isInfinite(d);
    }

    /**
     * JavaScript {@code Number(s)} for a string, as the client calls it: NaN for a blank string (the
     * client rejects blank before calling {@code Number}, where {@code Number("")} would be 0).
     */
    static double jsNumber(final String s) {
        final String t = jsTrim(s);
        if (t.isEmpty()) {
            return Double.NaN;
        }
        if (JS_NON_DECIMAL.matcher(t).matches()) {
            final int radix = switch (Character.toLowerCase(t.charAt(1))) {
                case 'x' -> 16;
                case 'o' -> 8;
                default -> 2;
            };
            return new BigInteger(t.substring(2), radix).doubleValue();
        }
        if (JS_DECIMAL.matcher(t).matches()) {
            return Double.parseDouble(t);
        }
        return Double.NaN;
    }

    /** {@code String.prototype.trim}: WhiteSpace and LineTerminator code points at either end. */
    private static String jsTrim(final String s) {
        int start = 0;
        int end = s.length();
        while (start < end && isJsWhitespace(s.charAt(start))) {
            start++;
        }
        while (end > start && isJsWhitespace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(start, end);
    }

    /** ECMAScript WhiteSpace (TAB, VT, FF, ZWNBSP, any Zs) and LineTerminator (LF, CR, LS, PS). */
    private static boolean isJsWhitespace(final char c) {
        return c == 0x09 || c == 0x0B || c == 0x0C || c == 0xFEFF
                || c == 0x0A || c == 0x0D || c == 0x2028 || c == 0x2029
                || Character.getType(c) == Character.SPACE_SEPARATOR;
    }
}
