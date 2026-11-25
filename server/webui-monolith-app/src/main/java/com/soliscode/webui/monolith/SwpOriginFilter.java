/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Set;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The {@code Origin} check on {@code /swp} (#389, doc 09 §Browser-side considerations): defense in depth
 * against a cross-site page opening the socket, since the {@code HELLO} token is the authentication.
 *
 * <p>Opt-in: with no allowed origins it passes every request. Otherwise a request whose {@code Origin},
 * lower-cased, is not one of them is answered {@code 403} with no body and never reaches Tomcat's
 * {@code WsFilter}, which runs after every filter the application registers (ADR-0053, Facts); two or
 * more {@code Origin} headers are refused too. A request with none is passed: a browser always sends
 * one on a WebSocket upgrade, and any other client can send what it likes. Every request on the path is
 * checked, whatever its {@code Upgrade} headers, so there is no second upgrade test to drift from
 * Tomcat's.
 */
final class SwpOriginFilter implements Filter {

    /** The {@code swp.handshake.refused} reason (ADR-0044 D2): the one tag outside {@code Refusal}. */
    static final String REFUSAL_TAG = "origin_not_allowed";

    private static final Logger LOG = LoggerFactory.getLogger(SwpOriginFilter.class);
    private static final String ORIGIN = "Origin";

    private final Set<String> allowed;
    private final Runnable refused;

    /**
     * @param allowedOrigins the stored origins ({@link AllowedOrigins#bind}); empty turns the check off
     * @param onRefused counts one refusal
     */
    SwpOriginFilter(final Set<String> allowedOrigins, final Runnable onRefused) {
        this.allowed = Set.copyOf(allowedOrigins);
        this.refused = onRefused;
        LOG.info("SWP Origin check: {}", AllowedOrigins.describe(allowed));
    }

    @Override
    public void doFilter(final ServletRequest request, final ServletResponse response, final FilterChain chain)
            throws IOException, ServletException {
        if (allowed.isEmpty() || !(request instanceof HttpServletRequest http)
                || !(response instanceof HttpServletResponse httpResponse)) {
            chain.doFilter(request, response);
            return;
        }
        final String refusal = refusal(http.getHeaders(ORIGIN));
        if (refusal == null) {
            chain.doFilter(request, response);
            return;
        }
        httpResponse.setStatus(HttpServletResponse.SC_FORBIDDEN);
        refused.run();
        SwpEndpoint.preAuthLine("SWP upgrade refused (403): " + refusal, null);
    }

    /** Null to pass the request; otherwise why it is refused, for the log, the client's text escaped. */
    private @Nullable String refusal(final @Nullable Enumeration<String> values) {
        if (values == null || !values.hasMoreElements()) {
            return null;
        }
        final String origin = values.nextElement();
        if (values.hasMoreElements()) {
            return "two or more Origin headers";
        }
        return allowed.contains(origin.toLowerCase(Locale.ROOT)) ? null
                : "origin not allowed: \"" + UntrustedText.forLog(origin, UntrustedText.LOG_LIMIT) + "\"";
    }
}
