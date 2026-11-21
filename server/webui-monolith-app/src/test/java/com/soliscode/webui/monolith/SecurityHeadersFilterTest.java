/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Response security headers (ADR-0025, #140).
 *
 * <p>The two assertions that matter are the negative ones: this server must NOT emit a CSP (it does
 * not serve the app shell — a second policy here would be a second implementation to drift), and it
 * must NOT emit HSTS over plain HTTP, where a stray pin against {@code localhost} is a genuinely
 * unpleasant thing to inflict on a developer.
 */
class SecurityHeadersFilterTest {

    private static MockHttpServletResponse filter(final boolean secure) throws Exception {
        final MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSecure(secure);
        final MockHttpServletResponse response = new MockHttpServletResponse();
        final MockFilterChain chain = new MockFilterChain();

        new SecurityHeadersFilter().doFilter(request, response, chain);

        assertNotNull(chain.getRequest(), "the filter must always continue the chain");
        return response;
    }

    @Test
    void setsTheHeadersThisServerOwns() throws Exception {
        final MockHttpServletResponse response = filter(false);

        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
        assertEquals("no-referrer", response.getHeader("Referrer-Policy"));
        assertEquals("DENY", response.getHeader("X-Frame-Options"));
    }

    @Test
    void emitsNoContentSecurityPolicy() throws Exception {
        // Deliberate: doc 09 scopes the CSP to the app shell, which this server does not serve. The
        // shell's policy is built once in tools/csp and emitted by whoever serves it. If
        // `with-client` ever makes this server a shell host, this assertion is where that decision
        // gets revisited rather than silently drifted past.
        assertNull(filter(false).getHeader("Content-Security-Policy"));
        assertNull(filter(true).getHeader("Content-Security-Policy"));
    }

    @Test
    void hstsOnlyOverTls() throws Exception {
        assertFalse(filter(false).containsHeader("Strict-Transport-Security"),
                "HSTS over plain http would pin localhost for a year");

        final String hsts = filter(true).getHeader("Strict-Transport-Security");
        assertNotNull(hsts);
        assertTrue(hsts.contains("max-age=31536000"), "expected a one-year max-age, got " + hsts);
        assertTrue(hsts.contains("includeSubDomains"), hsts);
    }
}
