/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.Session;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpointConfig;

import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * A socket's source address, for the audit trail (ADR-0053).
 *
 * <p>Tomcat's WebSocket session exposes no remote address, so it is carried across the upgrade: the
 * {@link CaptureFilter} wraps every request so that one header, whose name is random per boot, carries
 * {@code getRemoteAddr()}; the endpoint's {@link Handshake} configurator copies it, normalised, into the
 * per-session config's user properties; and {@link #of} reads it from there. A copy the client sent is
 * dropped by the wrapper, and a request the filter did not wrap has no such header at all, since its
 * name cannot be guessed: the address is then {@code ""}, never a client value (D1).
 *
 * <p>{@code getRemoteAddr()} is what the container's forwarded-header policy made it: the TCP peer, or,
 * with Tomcat's {@code RemoteIpValve} installed, the {@code X-Forwarded-For} hop it trusts (D2,
 * {@link ForwardedHeaderPolicy}). Neither the header name nor the handshake's header names are ever
 * logged: a leaked name would lose the defence against a mis-wired filter.
 */
final class SourceAddress {

    /** What a value that is not an IP literal is recorded as (D3). */
    static final String INVALID = "invalid";
    /** The {@code audit_event.source_ip} column width, and the longest value kept. */
    static final int MAX_LENGTH = 64;

    /** The carrier header's name: a fixed prefix and 128 random bits, generated once per boot. */
    static final String HEADER = "X-Soliscode-Source-" + randomSuffix();
    /** The per-session user property the configurator writes and {@link #of} reads. */
    static final String PROPERTY = "com.soliscode.webui.sourceAddress";

    private SourceAddress() {
    }

    private static String randomSuffix() {
        final byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * The address recorded for a socket.
     *
     * @param socket a socket the endpoint's configurator handshook
     * @return its normalised address, {@code "invalid"}, or {@code ""} when it has none
     */
    static String of(final Session socket) {
        return socket.getUserProperties().get(PROPERTY) instanceof String s ? s : "";
    }

    /**
     * Normalise and validate a container address (D3). Not a full parse, on purpose: there is no DNS
     * path, and it is enough that the result is an IP literal's alphabet and fits the column.
     *
     * @param raw what {@code getRemoteAddr()} returned
     * @return {@code ""} for none, the bare address, or {@code "invalid"}
     */
    static String normalise(final @Nullable String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        if (raw.length() > MAX_LENGTH) {
            return INVALID;
        }
        final String bare = stripPort(raw);
        return bare != null && isLiteral(bare) ? bare : INVALID;
    }

    /**
     * {@code [v6]} and {@code [v6]:port} lose brackets and port; {@code a.b.c.d:port} loses its port. Null
     * when an IPv4 form's suffix is not a port: {@code :ab} or {@code :} would otherwise pass the alphabet.
     */
    private static @Nullable String stripPort(final String value) {
        if (value.startsWith("[")) {
            final int close = value.indexOf(']');
            if (close < 0) {
                return value; // malformed: fails validation on the '['
            }
            final String rest = value.substring(close + 1);
            return rest.isEmpty() || isPort(rest) ? value.substring(1, close) : value;
        }
        final int colon = value.indexOf(':');
        if (colon > 0 && colon == value.lastIndexOf(':') && value.substring(0, colon).indexOf('.') >= 0) {
            return isPort(value.substring(colon)) ? value.substring(0, colon) : null;
        }
        return value;
    }

    /** {@code :} followed by one to five digits. */
    private static boolean isPort(final String rest) {
        if (rest.length() < 2 || rest.length() > 6 || rest.charAt(0) != ':') {
            return false;
        }
        for (int i = 1; i < rest.length(); i++) {
            if (!Character.isDigit(rest.charAt(i)) || rest.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    /** Hex digits, {@code .} and {@code :}, then an optional {@code %zone}; at least one {@code .} or {@code :}. */
    private static boolean isLiteral(final String value) {
        final int zone = value.indexOf('%');
        final String address = zone < 0 ? value : value.substring(0, zone);
        return isAddress(address) && (zone < 0 || isZoneId(value.substring(zone + 1)));
    }

    /** Hex digits, {@code .} and {@code :}; at least one {@code .} or {@code :}. */
    private static boolean isAddress(final String address) {
        boolean separator = false;
        for (int i = 0; i < address.length(); i++) {
            final char c = address.charAt(i);
            if (c == '.' || c == ':') {
                separator = true;
            } else if (Character.digit(c, 16) < 0 || c > 'f') {
                return false;
            }
        }
        return separator;
    }

    /** A zone id: one or more ASCII letters, digits, {@code _}, {@code .} or {@code -}. */
    private static boolean isZoneId(final String id) {
        if (id.isEmpty()) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            final char c = id.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '.' || c == '-')) {
                return false;
            }
        }
        return true;
    }

    /**
     * Wraps every request so the carrier header holds {@code getRemoteAddr()}. Runs before Tomcat's
     * {@code WsFilter}, which Tomcat maps after every filter the application registers, so the wrapper is
     * the request the handshake reads its headers from (ADR-0053, Facts).
     */
    @Component
    static final class CaptureFilter implements Filter {

        /** Stateless: one instance serves every request. */
        CaptureFilter() {
            // Nothing to configure.
        }

        @Override
        public void doFilter(final ServletRequest request, final ServletResponse response, final FilterChain chain)
                throws IOException, ServletException {
            chain.doFilter(request instanceof HttpServletRequest http ? new Carrying(http) : request, response);
        }
    }

    /**
     * Answers the carrier header itself. Tomcat's handshake reads headers only through
     * {@code getHeaderNames} and {@code getHeaders}; {@code getHeader} is answered too, for any other reader.
     */
    private static final class Carrying extends HttpServletRequestWrapper {
        private final String address;

        Carrying(final HttpServletRequest request) {
            super(request);
            final String remote = request.getRemoteAddr();
            this.address = remote == null ? "" : remote;
        }

        @Override
        public @Nullable String getHeader(final String name) {
            return HEADER.equalsIgnoreCase(name) ? address : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(final String name) {
            return HEADER.equalsIgnoreCase(name)
                    ? Collections.enumeration(List.of(address))
                    : super.getHeaders(name);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            final List<String> names = new ArrayList<>();
            final Enumeration<String> own = super.getHeaderNames();
            while (own.hasMoreElements()) {
                final String name = own.nextElement();
                if (!HEADER.equalsIgnoreCase(name)) {
                    names.add(name);
                }
            }
            names.add(HEADER);
            return Collections.enumeration(names);
        }
    }

    /**
     * The {@code /swp} endpoint's configurator: copies the carrier header, normalised, into the
     * per-session config's user properties (Tomcat hands each upgrade its own copy of the config).
     */
    public static final class Handshake extends ServerEndpointConfig.Configurator {

        /** The container instantiates it, once per endpoint. */
        public Handshake() {
            // Stateless.
        }

        @Override
        public void modifyHandshake(final ServerEndpointConfig sec, final HandshakeRequest request,
                final HandshakeResponse response) {
            sec.getUserProperties().put(PROPERTY, normalise(carried(request.getHeaders())));
        }

        /** The carrier's value, matched without regard to case, or null if the request was not wrapped. */
        static @Nullable String carried(final Map<String, List<String>> headers) {
            for (final Map.Entry<String, List<String>> header : headers.entrySet()) {
                if (HEADER.equalsIgnoreCase(header.getKey()) && !header.getValue().isEmpty()) {
                    return header.getValue().get(0);
                }
            }
            return null;
        }
    }
}
