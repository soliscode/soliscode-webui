/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The {@code Origin} check's decisions, request by request (#389, doc 09 §Browser-side considerations). */
class SwpOriginFilterTest {

    private static final Set<String> ALLOWED = Set.of("https://app.example.com", "http://localhost:4174");

    private final AtomicInteger refusals = new AtomicInteger();

    /** The pre-auth budget is JVM-wide: another class in the fork may have spent it. */
    @BeforeEach
    @AfterEach
    void resetBudget() {
        SwpEndpoint.PRE_AUTH_LOG.reset();
    }

    private MockHttpServletResponse filter(final Set<String> allowed, final MockFilterChain chain,
            final String... origins) throws Exception {
        final MockHttpServletRequest request = new MockHttpServletRequest("GET", "/swp");
        for (final String origin : origins) {
            request.addHeader("Origin", origin);
        }
        final MockHttpServletResponse response = new MockHttpServletResponse();
        new SwpOriginFilter(allowed, refusals::incrementAndGet).doFilter(request, response, chain);
        return response;
    }

    private void assertPassed(final Set<String> allowed, final String... origins) throws Exception {
        final MockFilterChain chain = new MockFilterChain();
        assertEquals(200, filter(allowed, chain, origins).getStatus());
        assertNotNull(chain.getRequest(), "the request went on to WsFilter");
        assertEquals(0, refusals.get());
    }

    private void assertRefused(final String... origins) throws Exception {
        final MockFilterChain chain = new MockFilterChain();
        final MockHttpServletResponse response = filter(ALLOWED, chain, origins);
        assertEquals(403, response.getStatus());
        assertEquals("", response.getContentAsString(), "no body");
        assertNull(chain.getRequest(), "never reaches WsFilter, so never upgraded");
        assertEquals(1, refusals.get());
    }

    @Test
    void anEmptyListPassesEveryOrigin() throws Exception {
        assertPassed(Set.of(), "https://evil.example");
        assertPassed(Set.of(), "https://evil.example", "https://app.example.com");
    }

    @Test
    void aListedOriginPasses() throws Exception {
        assertPassed(ALLOWED, "https://app.example.com");
        assertPassed(ALLOWED, "http://localhost:4174");
    }

    /** Scheme and host are case-insensitive; a browser sends them lower-case, but a value is compared lowered. */
    @Test
    void aListedOriginPassesInAnyCase() throws Exception {
        assertPassed(ALLOWED, "HTTPS://App.Example.com");
    }

    @Test
    void noOriginPasses() throws Exception {
        assertPassed(ALLOWED);
    }

    @Test
    void anUnlistedOriginIsRefused() throws Exception {
        assertRefused("https://evil.example");
    }

    /** A near miss is compared, never parsed: each of these differs from a listed origin. */
    @Test
    void aNearMissIsRefused() throws Exception {
        for (final String origin : new String[] {"https://app.example.com:443", "https://app.example.com/",
            "http://app.example.com", "https://app.example.com.", "https://app.example.com.evil.example",
            "http://localhost:4175", "null", "", " https://app.example.com"}) {
            refusals.set(0);
            assertRefused(origin);
        }
    }

    @Test
    void twoOriginHeadersAreRefusedEvenIfBothAreListed() throws Exception {
        assertRefused("https://app.example.com", "https://app.example.com");
    }

    /** One line on the pre-authentication budget, the client's text escaped and quoted. */
    @Test
    void aRefusalIsLoggedEscaped() throws Exception {
        try (CapturedLog captured = CapturedLog.of(SwpEndpoint.class)) {
            assertRefused("https://evil.example\r\nINFO forged");
            assertEquals(1, captured.lines().size(), String.valueOf(captured.lines()));
            assertEquals("INFO SWP upgrade refused (403): origin not allowed: "
                    + "\"https://evil.example\\u000D\\u000AINFO forged\"", captured.lines().get(0));
        }
    }

    @Test
    void theBootLineSaysWhetherTheCheckIsOn() {
        try (CapturedLog captured = CapturedLog.of(SwpOriginFilter.class)) {
            new SwpOriginFilter(Set.of(), () -> { });
            new SwpOriginFilter(ALLOWED, () -> { });
            assertEquals(java.util.List.of("INFO SWP Origin check: off (webui.swp.allowed-origins is empty)",
                    "INFO SWP Origin check: on, 2 origins"), captured.lines());
        }
    }

    /** Spent budget hides the line, never the refusal or its count (ADR-0044): 20 lines for 25 refusals. */
    @Test
    void aRefusalPastTheBudgetIsStillRefusedAndCountedButNotLogged() throws Exception {
        try (CapturedLog captured = CapturedLog.of(SwpEndpoint.class)) {
            for (int i = 0; i < 25; i++) {
                final MockFilterChain chain = new MockFilterChain();
                assertEquals(403, filter(ALLOWED, chain, "https://evil.example").getStatus());
                assertNull(chain.getRequest());
            }
            assertEquals(25, refusals.get());
            assertEquals(20, captured.lines().size(), String.valueOf(captured.lines()));
        }
    }
}
