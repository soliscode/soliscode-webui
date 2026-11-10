package com.soliscode.webui.metadata;

import java.util.Arrays;
import java.util.Map;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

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
    private static final Pattern HEX = Pattern.compile("#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6})");
    private static final Pattern RGB_CALL = Pattern.compile("(rgba?)\\(([^()]*)\\)");
    private static final Pattern ARGUMENT_SEPARATORS = Pattern.compile("[ \\t\\n\\r\\f,/]+");
    private static final Pattern LENGTH = Pattern.compile("(?:0|[0-9]+(?:\\.[0-9]+)?px)");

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
     * position the client reads (interpreter.ts, resolve.ts): a color theme's top-level {@code series}
     * (preferred, as the resolver reads it) and {@code ref.series}, {@code ref.seeds} (literal colours,
     * names the seed-name rule), {@code ref.ramps}, {@code semantic} and {@code component}; a density
     * theme's {@code tokens}. Non-string and empty values are skipped, as the client's {@code strRecord}
     * drops them.
     */
    public static @Nullable String themeTokenError(final JsonNode theme) {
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

    private static @Nullable String mapError(final Kind kind, final JsonNode map, final String where) {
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

    private static @Nullable String seriesError(final JsonNode series, final String where) {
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

    private static @Nullable String seedsError(final JsonNode seeds) {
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

    /**
     * A colour the client theme package's own parser reads (the contrast advisory and the ramp generator)
     * and AntD and ECharts take as given: {@code #rgb}, {@code #rrggbb}, or a lowercase
     * {@code rgb()}/{@code rgba()} of three or four plain numbers. Widening it later is additive.
     */
    private static boolean isColour(final String value) {
        if (HEX.matcher(value).matches()) {
            return true;
        }
        final var call = RGB_CALL.matcher(value);
        if (!call.matches()) {
            return false;
        }
        final String[] parts = Arrays.stream(ARGUMENT_SEPARATORS.split(call.group(2), -1))
                .filter(part -> !part.isEmpty())
                .toArray(String[]::new);
        return (parts.length == 3 || parts.length == 4) && Arrays.stream(parts).allMatch(ThemeTokenValues::isNumber);
    }

    /** A plain decimal: an optional sign, digits, at most one point with a digit after it (a character scan). */
    private static boolean isNumber(final String part) {
        int digits = 0;
        int points = 0;
        for (int i = 0; i < part.length(); i++) {
            final char c = part.charAt(i);
            if (c >= '0' && c <= '9') {
                digits++;
            } else if (c == '.') {
                points++;
                // CSS needs a digit after the point ({@code 3.} is not a number there).
                if (i + 1 >= part.length() || part.charAt(i + 1) < '0' || part.charAt(i + 1) > '9') {
                    return false;
                }
            } else if (!(i == 0 && (c == '+' || c == '-'))) {
                return false;
            }
        }
        return digits > 0 && points <= 1;
    }
}
