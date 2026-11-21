/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.rest;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.soliscode.webui.common.field.FieldMap;

/**
 * A configured URL with {@code {param}} placeholders (server-apps-and-plugins.md, webui-plugin-rest).
 *
 * <p>A value is percent-encoded as ONE path segment: every byte but RFC 3986's unreserved characters
 * ({@code A-Z a-z 0-9 - . _ ~}) is encoded, so a value cannot add a segment, a query or a fragment.
 * The two values that are still meaningful as a whole segment, {@code .} and {@code ..}, are refused, as
 * is the empty value, which would collapse a segment. A placeholder before the end of an absolute URL's
 * authority is refused when the template is parsed, so a value can never choose the host.
 */
final class UrlTemplate {

    /** {@code ParamValues.MAX_DECIMAL_DIGITS}: the bound a scope decimal already arrives within. */
    static final int MAX_DECIMAL_DIGITS = 128;

    /** A placeholder: the param-id grammar ({@code MetadataIds}) between braces. */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z][A-Za-z0-9._-]*)}");
    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:");
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private final String template;
    private final List<String> params;
    private final List<String> pathParams;

    private UrlTemplate(final String text, final List<String> names, final List<String> inPath) {
        this.template = text;
        this.params = names;
        this.pathParams = inPath;
    }

    /** Parse {@code template}, refusing a stray brace and a placeholder inside the authority. */
    static UrlTemplate parse(final String template) {
        final Matcher matcher = PLACEHOLDER.matcher(template);
        final Set<String> names = new LinkedHashSet<>();
        final Set<String> inPath = new LinkedHashSet<>();
        final int queryStart = template.indexOf('?') < 0 ? template.length() : template.indexOf('?');
        final StringBuilder rest = new StringBuilder();
        int last = 0;
        while (matcher.find()) {
            rest.append(template, last, matcher.start());
            names.add(matcher.group(1));
            if (matcher.start() < queryStart) {
                inPath.add(matcher.group(1));
            }
            last = matcher.end();
        }
        rest.append(template, last, template.length());
        if (rest.indexOf("{") >= 0 || rest.indexOf("}") >= 0) {
            throw new IllegalStateException("endpoint '" + template + "' has a brace that is not a {param}");
        }
        final int first = template.indexOf('{');
        if (first >= 0 && first < authorityEnd(template)) {
            throw new IllegalStateException("endpoint '" + template + "' has a {param} in its scheme or host");
        }
        // A RELATIVE reference may not have a ':' in its first segment (RFC 3986 §4.2): with a value in
        // front of it, `{s}://{h}/x` reads as relative here and as absolute once filled, and with no
        // baseUrl nothing would then check the host the value chose.
        if (!SCHEME.matcher(template).find() && !template.startsWith("//")
                && template.substring(0, firstSegmentEnd(template)).indexOf(':') >= 0) {
            throw new IllegalStateException("endpoint '" + template + "' has a ':' in its first segment");
        }
        // A param used in both the path and the query IS a path param: whatever the service did with the
        // query use, it addressed the resource by the path one.
        return new UrlTemplate(template, List.copyOf(names), List.copyOf(inPath));
    }

    /** The template as configured. */
    String text() {
        return template;
    }

    /** The param ids this template consumes, in order of first use. */
    List<String> params() {
        return params;
    }

    /**
     * The param ids consumed by a placeholder in the PATH. Only these address the resource, so only
     * these may be stamped onto a row that lacks them; one that reaches the service only in the query
     * may have been ignored.
     */
    List<String> pathParams() {
        return pathParams;
    }

    /**
     * Fill every placeholder from {@code values}.
     *
     * @throws Missing if a placeholder's param is absent
     * @throws Invalid if a value is refused
     */
    String expand(final FieldMap values) {
        final Matcher matcher = PLACEHOLDER.matcher(template);
        final StringBuilder out = new StringBuilder();
        int last = 0;
        while (matcher.find()) {
            final String param = matcher.group(1);
            final Object value = values.get(param);   // null when absent: a FieldMap holds no null values
            if (value == null) {
                throw new Missing(param);
            }
            out.append(template, last, matcher.start()).append(segment(param, value));
            last = matcher.end();
        }
        return out.append(template, last, template.length()).toString();
    }

    /** The params of {@code values} this template does not consume, in their order. */
    List<String> unconsumed(final FieldMap values) {
        final List<String> rest = new ArrayList<>();
        for (final String column : values.columns()) {
            if (!params.contains(column)) {
                rest.add(column);
            }
        }
        return rest;
    }

    /**
     * The text form of a param value, or a refusal for a value that has none.
     *
     * <p>A decimal is bounded BEFORE it is rendered: {@code toPlainString} is the amplifier, and a
     * command decimal is bounded only by its text length, so {@code 1E-999999999} (twelve characters)
     * would render to a gigabyte. Stripping first lets a spelling the canonical form erases through.
     */
    static String text(final String param, final Object value) {
        return switch (value) {
            case String s -> s;
            case BigDecimal d -> boundedPlain(param, d);
            case Long l -> l.toString();
            case Double d -> d.toString();
            case Boolean b -> b.toString();
            default -> throw new Invalid(param);
        };
    }

    private static String boundedPlain(final String param, final BigDecimal value) {
        final BigDecimal stripped = value.stripTrailingZeros();
        if (stripped.precision() > MAX_DECIMAL_DIGITS || Math.abs((long) stripped.scale()) > MAX_DECIMAL_DIGITS) {
            throw new Invalid(param);
        }
        return stripped.toPlainString();
    }

    private static String segment(final String param, final Object value) {
        final String text = text(param, value);
        if (text.isEmpty() || ".".equals(text) || "..".equals(text)) {
            throw new Invalid(param);
        }
        return encode(text);
    }

    /** Percent-encode every byte of {@code text} but RFC 3986's unreserved characters. */
    static String encode(final String text) {
        final StringBuilder out = new StringBuilder();
        for (final byte b : text.getBytes(StandardCharsets.UTF_8)) {
            final int c = b & 0xFF;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~') {
                out.append((char) c);
            } else {
                out.append('%').append(HEX[c >> 4]).append(HEX[c & 0xF]);
            }
        }
        return out.toString();
    }

    private static int firstSegmentEnd(final String template) {
        int end = template.length();
        for (final char c : new char[] {'/', '?', '#'}) {
            final int at = template.indexOf(c);
            if (at >= 0 && at < end) {
                end = at;
            }
        }
        return end;
    }

    /** The index just past an absolute (or network-path) URL's authority, or 0 for a relative path. */
    private static int authorityEnd(final String template) {
        final Matcher scheme = SCHEME.matcher(template);
        final int start;
        if (scheme.find() && template.startsWith("//", scheme.end())) {
            start = scheme.end() + 2;
        } else if (template.startsWith("//")) {
            start = 2;
        } else if (scheme.find(0)) {
            return template.length();   // an opaque URI ("mailto:x"): nothing in it is a path
        } else {
            return 0;
        }
        int end = template.length();
        for (final char c : new char[] {'/', '?', '#'}) {
            final int at = template.indexOf(c, start);
            if (at >= 0 && at < end) {
                end = at;
            }
        }
        return end;
    }

    /** A placeholder whose param was not given. */
    static final class Missing extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final String param;

        Missing(final String name) {
            super("'" + name + "' is required", null, false, false);
            this.param = name;
        }

        String param() {
            return param;
        }
    }

    /** A value that cannot be one path segment. */
    static final class Invalid extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final String param;

        Invalid(final String name) {
            super("'" + name + "' is not a value this endpoint can be addressed by", null, false, false);
            this.param = name;
        }

        String param() {
            return param;
        }
    }
}
