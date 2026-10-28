package com.soliscode.webui.metadata;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Theme token name and value syntax (#310; theme-engine.md, "Token values"), the server's copy of the
 * client's {@code token-values.ts}. A token value reaches AntD's generated {@code <style>} text, ECharts'
 * HTML {@code style} attributes and {@code :root} custom properties on every client of an app, so its
 * syntax is a security boundary: no accepted value contains {@code ; { } " ' < > \ * @ :} or
 * {@code url(}. {@code metadata/vectors/themes/token-values-v1.json} pins both copies.
 *
 * <p>Every check is a bounded scan: a value over {@link #MAX_VALUE_LENGTH} characters is refused before it
 * is parsed, and the patterns have no nested quantifiers. Whitespace is spelled out ({@code [ \t\n\r\f]}),
 * not {@code \s}, because Java's and JavaScript's {@code \s} differ.
 */
public final class ThemeTokenValues {

    /** No built-in value exceeds 30 characters; anything this long is refused unparsed. */
    public static final int MAX_VALUE_LENGTH = 200;

    private static final Pattern NAME = Pattern.compile("--sc-[a-z0-9-]+");
    private static final Pattern SEED_NAME = Pattern.compile("[a-z0-9-]+");
    private static final Pattern REFERENCE = Pattern.compile("var\\(--sc-[a-z0-9-]+\\)");
    private static final Pattern HEX = Pattern.compile(
            "#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})");
    private static final Pattern KEYWORD = Pattern.compile("[A-Za-z]+");
    private static final Pattern FUNCTION_CALL = Pattern.compile("([A-Za-z]+)\\(([^()]*)\\)");
    private static final Pattern ARGUMENT = Pattern.compile(
            "(?:none|[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?(?:%|deg|rad|grad|turn)?)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ARGUMENT_SEPARATORS = Pattern.compile("[ \\t\\n\\r\\f,/]+");
    private static final Pattern LENGTH = Pattern.compile("(?:0|[0-9]+(?:\\.[0-9]+)?px)");
    private static final Set<String> FUNCTIONS =
            Set.of("rgb", "rgba", "hsl", "hsla", "hwb", "lab", "lch", "oklab", "oklch");
    private static final Set<String> SPACES = Set.of(
            "srgb", "srgb-linear", "display-p3", "a98-rgb", "prophoto-rgb", "rec2020", "xyz", "xyz-d50", "xyz-d65");

    /** The kind of theme a value belongs to: a color theme's values are colours, a density theme's lengths. */
    public enum Kind { COLOR, DENSITY }

    private ThemeTokenValues() {
    }

    /** Whether {@code name} is a framework token name ({@code --sc-} and lowercase letters, digits, hyphens). */
    public static boolean isTokenName(final String name) {
        return name != null && NAME.matcher(name).matches();
    }

    /** Whether {@code name} may name a seed: its ramp's tokens are {@code --sc-ref-<seed>-<step>}. */
    public static boolean isSeedName(final String name) {
        return name != null && SEED_NAME.matcher(name).matches();
    }

    /** Whether {@code value} is exactly one {@code var(--sc-…)} reference. */
    public static boolean isReference(final String value) {
        return value != null && REFERENCE.matcher(value).matches();
    }

    /**
     * Whether {@code value} is a valid raw token value for a theme of {@code kind}: empty, exactly one
     * {@code var(--sc-…)} reference, or a literal of the kind (a colour, or a non-negative {@code px} length).
     */
    public static boolean isTokenValue(final Kind kind, final String value) {
        if (value == null || value.length() > MAX_VALUE_LENGTH) {
            return false;
        }
        if (value.isEmpty() || isReference(value)) {
            return true;
        }
        return kind == Kind.COLOR ? isColour(value) : LENGTH.matcher(value).matches();
    }

    /**
     * The first token name or value in a raw {@code themes[]} entry that breaks the rule, as a message
     * naming the token (never echoing the value, which may be hostile), or {@code null}. Checks every
     * position the client reads (interpreter.ts): a color theme's {@code ref.ramps}, {@code ref.series},
     * {@code ref.seeds} (literal colours, names the seed-name rule), {@code semantic} and
     * {@code component}, and a top-level {@code tokens.series} too (stricter than the client, which
     * ignores it); a density theme's {@code tokens}. Non-string and empty values are skipped, as the
     * client's {@code strRecord} drops them.
     */
    public static String themeTokenError(final JsonNode theme) {
        final JsonNode tokens = theme.path("tokens");
        if ("density".equals(theme.path("kind").asText("color"))) {
            return mapError(Kind.DENSITY, tokens, "tokens");
        }
        final JsonNode ref = tokens.path("ref");
        String error = seriesError(tokens.path("series"), "tokens.series");
        error = error != null ? error : seriesError(ref.path("series"), "tokens.ref.series");
        error = error != null ? error : seedsError(ref.path("seeds"));
        error = error != null ? error : mapError(Kind.COLOR, ref.path("ramps"), "tokens.ref.ramps");
        error = error != null ? error : mapError(Kind.COLOR, tokens.path("semantic"), "tokens.semantic");
        return error != null ? error : mapError(Kind.COLOR, tokens.path("component"), "tokens.component");
    }

    private static String mapError(final Kind kind, final JsonNode map, final String where) {
        if (!map.isObject()) {
            return null;
        }
        for (final Map.Entry<String, JsonNode> field : map.properties()) {
            if (!field.getValue().isTextual()) {
                continue;
            }
            if (!isTokenName(field.getKey())) {
                return where + ": a token name is not a valid --sc- name";
            }
            if (!isTokenValue(kind, field.getValue().asText())) {
                return where + ": invalid value for " + field.getKey();
            }
        }
        return null;
    }

    private static String seriesError(final JsonNode series, final String where) {
        if (!series.isArray()) {
            return null;
        }
        for (int i = 0; i < series.size(); i++) {
            final JsonNode entry = series.get(i);
            if (entry.isTextual() && !isTokenValue(Kind.COLOR, entry.asText())) {
                return where + ": invalid value at index " + i;
            }
        }
        return null;
    }

    private static String seedsError(final JsonNode seeds) {
        if (!seeds.isObject()) {
            return null;
        }
        for (final Map.Entry<String, JsonNode> field : seeds.properties()) {
            final JsonNode value = field.getValue();
            if (!value.isTextual() || value.asText().isEmpty()) {
                continue;
            }
            if (!isSeedName(field.getKey())) {
                return "tokens.ref.seeds: a seed name is not lowercase letters, digits and hyphens";
            }
            if (isReference(value.asText()) || !isTokenValue(Kind.COLOR, value.asText())) {
                return "tokens.ref.seeds: invalid value for seed " + field.getKey();
            }
        }
        return null;
    }

    private static boolean isColour(final String value) {
        if (HEX.matcher(value).matches() || KEYWORD.matcher(value).matches()) {
            return true;
        }
        final var call = FUNCTION_CALL.matcher(value);
        if (!call.matches()) {
            return false;
        }
        final String name = call.group(1).toLowerCase(Locale.ROOT);
        final String args = call.group(2);
        if ("color".equals(name)) {
            return isArgumentList(args, true);
        }
        return FUNCTIONS.contains(name) && isArgumentList(args, false);
    }

    private static boolean isArgumentList(final String args, final boolean firstIsSpace) {
        final String[] parts = Arrays.stream(ARGUMENT_SEPARATORS.split(args, -1))
                .filter(part -> !part.isEmpty())
                .toArray(String[]::new);
        if (parts.length == 0) {
            return false;
        }
        for (int i = 0; i < parts.length; i++) {
            final boolean ok = i == 0 && firstIsSpace
                    ? SPACES.contains(parts[i].toLowerCase(Locale.ROOT))
                    : ARGUMENT.matcher(parts[i]).matches();
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
