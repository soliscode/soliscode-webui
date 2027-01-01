/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import org.springframework.boot.context.properties.bind.BindResult;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationProperty;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.Environment;

/**
 * The browser origins {@code webui.swp.allowed-origins} lets open the socket (#389, doc 09 §Browser-side
 * considerations): each entry checked at boot and stored in the form a browser sends in {@code Origin}.
 *
 * <p>Only an entry with exactly one such form is accepted, so an entry that passes boot can match: an
 * {@code http} or {@code https} scheme; an ASCII host name, a dotted quad, or a bracketed IPv6 literal
 * stored as the WHATWG URL serialiser writes it; a port without a leading zero, the scheme's default
 * dropped; and nothing after it but a lone {@code /}. Anything else refuses boot, naming the entry:
 * dropping it could empty the list and turn the check off without a sign.
 */
final class AllowedOrigins {

    /** The setting. */
    static final String PROPERTY = "webui.swp.allowed-origins";

    private static final int MAX_LABEL = 63;
    private static final int MAX_PORT = 65_535;
    private static final int MAX_OCTET = 255;
    private static final int IPV6_PIECES = 8;

    private AllowedOrigins() {
    }

    /**
     * The setting's entries, stored. The form is decided as Spring's {@code Binder} decides it: the first
     * property source, highest priority first, that holds the plain key or indexed children gives the
     * setting, whole. A single value (an environment variable, a command-line argument) is split here,
     * keeping empty elements, so an empty one refuses boot whatever Spring's converter does with it; a
     * value blank as a whole is the empty list. A list (YAML, indexed properties) is bound as a list.
     *
     * @param environment the application's environment
     * @return the stored origins; empty when the setting is unset or blank
     * @throws IllegalStateException naming the first entry that is not an origin
     */
    static Set<String> bind(final Environment environment) {
        final ConfigurationPropertyName name = ConfigurationPropertyName.of(PROPERTY);
        // Each source through a Binder of its own, with the environment's resolver, so ${...} resolves as it
        // would anywhere else; only which source gives the setting is decided here.
        final PropertySourcesPlaceholdersResolver placeholders = new PropertySourcesPlaceholdersResolver(environment);
        for (final ConfigurationPropertySource source : ConfigurationPropertySources.get(environment)) {
            final Binder binder = new Binder(List.of(source), placeholders);
            final ConfigurationProperty single = source.getConfigurationProperty(name);
            if (single != null && single.getValue() instanceof CharSequence) {
                return stored(split(Objects.requireNonNullElse(
                        binder.bind(name, Bindable.of(String.class)).orElse(""), "")));
            }
            // A value that is not text (a collection set in code) is a list: flattened to a string, a lone
            // blank element would read as a blank value and turn the check off.
            final BindResult<List<String>> list = binder.bind(name, Bindable.listOf(String.class));
            if (list.isBound()) {
                return stored(list.get());
            }
        }
        return Set.of();
    }

    private static Set<String> stored(final List<String> entries) {
        final Set<String> origins = new LinkedHashSet<>();
        for (final String entry : entries) {
            origins.add(stored(entry));
        }
        return Set.copyOf(origins);
    }

    /** {@code value} split on {@code ,}, empty elements kept; a value blank as a whole is an empty list. */
    private static List<String> split(final String value) {
        return value.isBlank() ? List.of() : List.of(value.split(",", -1));
    }

    /**
     * One entry in the form a browser sends.
     *
     * @param entry what the operator wrote; surrounding white space is ignored
     * @return the stored origin
     * @throws IllegalStateException naming the entry, if it is not an origin
     */
    static String stored(final String entry) {
        final String trimmed = entry.strip();
        final int separator = trimmed.indexOf("://");
        if (trimmed.isEmpty()) {
            throw refused(entry, "it is empty");
        }
        if (separator < 0) {
            throw refused(entry, "it has no scheme; write it as https://host[:port]");
        }
        final String scheme = trimmed.substring(0, separator).toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw refused(entry, "its scheme is not http or https");
        }
        String rest = trimmed.substring(separator + 3);
        if (rest.endsWith("/")) {
            rest = rest.substring(0, rest.length() - 1);
        }
        if (rest.chars().anyMatch(c -> c == '/' || c == '?' || c == '#' || c == '@')) {
            throw refused(entry, "it has a path, query, fragment or user info; an origin is scheme, host and port");
        }
        return scheme + "://" + authority(entry, scheme, rest);
    }

    /** {@code host[:port]}, stored. */
    private static String authority(final String entry, final String scheme, final String rest) {
        final String host;
        final String after;
        if (rest.startsWith("[")) {
            final int close = rest.indexOf(']');
            if (close < 0) {
                throw refused(entry, "its IPv6 literal has no closing ']'");
            }
            host = "[" + ipv6(entry, rest.substring(1, close)) + "]";
            after = rest.substring(close + 1);
        } else {
            final int colon = rest.indexOf(':');
            host = hostName(entry, colon < 0 ? rest : rest.substring(0, colon));
            after = colon < 0 ? "" : rest.substring(colon);
        }
        if (after.isEmpty()) {
            return host;
        }
        if (after.charAt(0) != ':') {
            throw refused(entry, "something follows its IPv6 literal that is not a port");
        }
        final int port = port(entry, after.substring(1));
        return port == defaultPort(scheme) ? host : host + ":" + port;
    }

    private static int defaultPort(final String scheme) {
        return "https".equals(scheme) ? 443 : 80;
    }

    /** 1 to 65535 in decimal, without a leading zero. */
    private static int port(final String entry, final String digits) {
        if (digits.isEmpty() || digits.length() > 5 || digits.charAt(0) == '0' || !isDecimal(digits)) {
            throw refused(entry, "its port is not a number from 1 to 65535 without a leading zero");
        }
        final int port = Integer.parseInt(digits);
        if (port > MAX_PORT) {
            throw refused(entry, "its port is not a number from 1 to 65535 without a leading zero");
        }
        return port;
    }

    /**
     * An ASCII host name or a dotted quad, lower-cased. A host the browser would rewrite (a non-ASCII
     * name, a number that is not a dotted quad) is refused, and so is {@code _}, which browsers accept.
     */
    private static String hostName(final String entry, final String raw) {
        if (raw.isEmpty()) {
            throw refused(entry, "it has no host");
        }
        if (raw.chars().anyMatch(c -> c > 0x7f)) {
            throw refused(entry, "its host is not ASCII; use its punycode form (xn--...)");
        }
        final String host = raw.toLowerCase(Locale.ROOT);
        final String[] labels = host.split("\\.", -1);
        final String last = labels[labels.length - 1];
        if (isDecimal(last) || last.startsWith("0x")) {
            if (!isDottedQuad(labels)) {
                throw refused(entry, "its host is a number but not a dotted quad such as 127.0.0.1");
            }
            return host;
        }
        for (final String label : labels) {
            if (label.isEmpty() || label.length() > MAX_LABEL || !isLdh(label)) {
                throw refused(entry, "its host is not labels of letters, digits and '-' joined by single dots");
            }
        }
        return host;
    }

    /** Four decimal numbers from 0 to 255, without leading zeros. */
    private static boolean isDottedQuad(final String[] labels) {
        if (labels.length != 4) {
            return false;
        }
        for (final String label : labels) {
            if (label.isEmpty() || label.length() > 3 || !isDecimal(label)
                    || (label.length() > 1 && label.charAt(0) == '0') || Integer.parseInt(label) > MAX_OCTET) {
                return false;
            }
        }
        return true;
    }

    /** The literal between the brackets, as the WHATWG URL serialiser writes it; a zone id is refused. */
    private static String ipv6(final String entry, final String literal) {
        if (literal.indexOf('%') >= 0) {
            throw refused(entry, "its IPv6 literal has a zone id, which a browser does not send");
        }
        if (!isBrowserSyntax(literal)) {
            throw refused(entry, "its IPv6 literal is not one a browser accepts (1 to 4 hex digits a group, "
                    + "a dotted tail without leading zeros)");
        }
        final InetAddress address;
        try {
            address = Inet6Address.ofLiteral(literal);
        } catch (final IllegalArgumentException e) {
            throw refused(entry, "its IPv6 literal does not parse");
        }
        return serialise(pieces(address));
    }

    /**
     * What the WHATWG IPv6 parser refuses and {@code ofLiteral} accepts: a group of more than four hex digits
     * ({@code ::00001}), and a leading zero in a dotted tail ({@code ::ffff:01.2.3.4}).
     */
    private static boolean isBrowserSyntax(final String literal) {
        final String[] groups = literal.split(":", -1);
        final String last = groups[groups.length - 1];
        if (last.indexOf('.') >= 0 && !isDottedQuad(last.split("\\.", -1))) {
            return false;
        }
        for (int i = 0; i < groups.length - 1; i++) {
            if (groups[i].length() > 4) {
                return false;
            }
        }
        return last.indexOf('.') >= 0 || last.length() <= 4;
    }

    /**
     * The eight 16-bit pieces. {@code ofLiteral} answers an IPv4-mapped literal with its
     * {@link Inet4Address}, so the {@code ::ffff:} prefix is put back.
     */
    private static int[] pieces(final InetAddress address) {
        final byte[] bytes = address.getAddress();
        final byte[] full = new byte[2 * IPV6_PIECES];
        if (address instanceof Inet4Address) {
            full[10] = (byte) 0xff;
            full[11] = (byte) 0xff;
            System.arraycopy(bytes, 0, full, 12, 4);
        } else {
            System.arraycopy(bytes, 0, full, 0, full.length);
        }
        final int[] pieces = new int[IPV6_PIECES];
        for (int i = 0; i < IPV6_PIECES; i++) {
            pieces[i] = ((full[2 * i] & 0xff) << 8) | (full[2 * i + 1] & 0xff);
        }
        return pieces;
    }

    /**
     * The WHATWG URL IPv6 serialiser: lower-case hex without leading zeros, and the first longest run of
     * two or more zero pieces written {@code ::}.
     *
     * @param pieces eight 16-bit pieces
     * @return the address, without brackets
     */
    static String serialise(final int[] pieces) {
        final int compress = longestZeroRun(pieces);
        final StringBuilder out = new StringBuilder();
        boolean ignoreZero = false;
        for (int i = 0; i < IPV6_PIECES; i++) {
            if (ignoreZero && pieces[i] == 0) {
                continue;
            }
            ignoreZero = false;
            if (i == compress) {
                out.append(i == 0 ? "::" : ":");
                ignoreZero = true;
                continue;
            }
            out.append(Integer.toHexString(pieces[i]));
            if (i != IPV6_PIECES - 1) {
                out.append(':');
            }
        }
        return out.toString();
    }

    /** The index of the first longest run of two or more zero pieces, or -1 if there is none. */
    private static int longestZeroRun(final int[] pieces) {
        int best = -1;
        int bestLength = 1;
        int i = 0;
        while (i < IPV6_PIECES) {
            int end = i;
            while (end < IPV6_PIECES && pieces[end] == 0) {
                end++;
            }
            if (end - i > bestLength) {
                best = i;
                bestLength = end - i;
            }
            i = end == i ? i + 1 : end;
        }
        return best;
    }

    private static boolean isDecimal(final String text) {
        return !text.isEmpty() && text.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    private static boolean isLdh(final String label) {
        return label.chars().allMatch(c -> (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-');
    }

    private static IllegalStateException refused(final String entry, final String why) {
        return new IllegalStateException(PROPERTY + ": \"" + entry + "\" is not an origin: " + why
                + " (doc 11, §Browser origins allowed to open the socket)");
    }

    /** For a log line: how many origins, never the list. */
    static String describe(final Set<String> origins) {
        if (origins.isEmpty()) {
            return "off (" + PROPERTY + " is empty)";
        }
        return "on, " + origins.size() + (origins.size() == 1 ? " origin" : " origins");
    }
}
