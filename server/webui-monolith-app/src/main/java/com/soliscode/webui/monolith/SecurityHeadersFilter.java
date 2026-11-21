/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.stereotype.Component;

/**
 * Response security headers for everything this server serves (ADR-0025, #140).
 *
 * <p><b>Deliberately no Content-Security-Policy.</b> doc 09 §Server-side hardening scopes the CSP to
 * "the app shell", and this server does not serve it — {@code static/index.html} here is a readiness
 * page, and the {@code with-client} profile that would package the client is still a placeholder.
 * The shell's CSP is built once in {@code tools/csp} and emitted by whatever serves the shell (Vite
 * locally; the reverse proxy in the two-tier topology, per doc 11). Adding a second, necessarily
 * different policy here would create exactly the two-implementations drift #138 taught us about, for
 * a page with no scripts. Revisit when {@code with-client} makes this server a shell host.
 *
 * <p>A plain servlet {@link Filter} rather than Spring Security: nothing else on this server needs
 * that dependency, and these four headers do not justify pulling in a filter chain.
 */
@Component
public final class SecurityHeadersFilter implements Filter {

    /** One year, the usual floor for preload eligibility. */
    private static final long HSTS_MAX_AGE_SECONDS = 31_536_000L;

    /** Creates the filter; it is stateless, so one instance serves every request. */
    public SecurityHeadersFilter() {
        // Nothing to configure: the headers are fixed.
    }

    @Override
    public void doFilter(final ServletRequest request, final ServletResponse response, final FilterChain chain)
            throws IOException, ServletException {
        if (response instanceof HttpServletResponse http) {
            // Never let a browser sniff a response into a type it was not sent as.
            http.setHeader("X-Content-Type-Options", "nosniff");
            // No Referer to anywhere: this server's URLs can carry session-scoped ids.
            http.setHeader("Referrer-Policy", "no-referrer");
            // Nothing here is meant to be framed. Paired with the shell's `frame-ancestors 'none'`.
            http.setHeader("X-Frame-Options", "DENY");
            // HSTS only over TLS. Sent on a plain-HTTP response it is ignored by compliant browsers,
            // but asserting it there would also be a lie: local dev and the e2e run over http, and a
            // stray HSTS pin against `localhost` is a genuinely annoying thing to inflict on someone.
            // When TLS terminates at a proxy instead, the proxy owns this header (doc 11).
            if (request.isSecure()) {
                http.setHeader("Strict-Transport-Security", "max-age=" + HSTS_MAX_AGE_SECONDS + "; includeSubDomains");
            }
        }
        chain.doFilter(request, response);
    }
}
