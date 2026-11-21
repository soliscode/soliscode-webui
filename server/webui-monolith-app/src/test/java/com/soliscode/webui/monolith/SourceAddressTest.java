/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The source address's capture and normalisation (ADR-0053 D1, D3). */
class SourceAddressTest {

    @Test
    void anIpLiteralIsKeptAsItIs() {
        assertEquals("203.0.113.9", SourceAddress.normalise("203.0.113.9"));
        assertEquals("2001:db8::1", SourceAddress.normalise("2001:db8::1"));
        assertEquals("::ffff:203.0.113.9", SourceAddress.normalise("::ffff:203.0.113.9"));
        assertEquals("fe80::1%eth0", SourceAddress.normalise("fe80::1%eth0"));
        assertEquals("2001:DB8::A", SourceAddress.normalise("2001:DB8::A"));
    }

    @Test
    void aPortAndBracketsAreStripped() {
        assertEquals("203.0.113.9", SourceAddress.normalise("203.0.113.9:4711"));
        assertEquals("2001:db8::1", SourceAddress.normalise("[2001:db8::1]"));
        assertEquals("2001:db8::1", SourceAddress.normalise("[2001:db8::1]:443"));
    }

    @Test
    void anAbsentValueIsEmpty() {
        assertEquals("", SourceAddress.normalise(null));
        assertEquals("", SourceAddress.normalise(""));
    }

    @Test
    void anythingButAnIpLiteralIsInvalid() {
        final List<String> hostile = List.of(
                "<script>" + "x".repeat(200),        // the measured junk X-Forwarded-For (ADR-0053, Facts)
                "unknown", "evil-host", "cafe",       // no separator, or not hex
                "203.0.113.9 ", "203.0.113.9\n", "203.0.113.9,198.51.100.7",
                "[2001:db8::1", "[2001:db8::1]:x", "[2001:db8::1]:443:1", "203.0.113.9:44x",
                "203.0.113.9:44a", "1.2.3.4:ab", "203.0.113.9:", "[::1]:ab", // a hex suffix is no port
                "fe80::1%", "fe80::1%eth 0", "fe80::1%<b>",
                "\u0663.\u0663.\u0663.\u0663",        // Arabic-Indic digits: Character.digit accepts them
                "1.2.3.4:\u0663\u0663");              // likewise in a port
        for (final String value : hostile) {
            assertEquals(SourceAddress.INVALID, SourceAddress.normalise(value), value);
        }
    }

    /**
     * A zone id takes ASCII letters, digits, {@code _}, {@code .} and {@code -}, and nothing either side
     * of each range: the characters just outside one are where a range check goes wrong.
     */
    @Test
    void aZoneIdIsAsciiLettersDigitsAndThreeMarks() {
        for (final String zone : List.of("eth0", "ETH0", "en_0.1-a", "z", "Z", "9")) {
            assertEquals("fe80::1%" + zone, SourceAddress.normalise("fe80::1%" + zone), zone);
        }
        final List<String> outside = List.of("`", "{", "@", "[", "/", ":", "eth0+",
                "\u00e9");   // a Latin-1 letter: Character.isLetter accepts it, the zone alphabet does not
        for (final String zone : outside) {
            assertEquals(SourceAddress.INVALID, SourceAddress.normalise("fe80::1%" + zone), zone);
        }
    }

    @Test
    void aValueOverTheColumnWidthIsInvalidBeforeAnyNormalisation() {
        final String widest = "fe80:0000:0000:0000:0000:0000:0000:0001%" + "z".repeat(24);
        assertEquals(SourceAddress.MAX_LENGTH, widest.length());
        assertEquals(widest, SourceAddress.normalise(widest));
        assertEquals(SourceAddress.INVALID, SourceAddress.normalise(widest + "z"));
        // Bracketed, the bare address would fit; the bound is on what the container handed over.
        assertEquals(SourceAddress.INVALID, SourceAddress.normalise("[" + "a:".repeat(31) + "a]"));
    }

    @Test
    void theHeaderNameIsRandomPerBoot() {
        assertTrue(SourceAddress.HEADER.matches("X-Soliscode-Source-[0-9a-f]{32}"), SourceAddress.HEADER);
    }

    /** What the handshake would read: Tomcat builds its map from getHeaderNames() and getHeaders(name). */
    private static Map<String, List<String>> asHandshakeSees(final HttpServletRequest request) {
        final Map<String, List<String>> headers = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (final String name : Collections.list(request.getHeaderNames())) {
            headers.put(name, Collections.list(request.getHeaders(name)));
        }
        return headers;
    }

    private static HttpServletRequest wrapped(final MockHttpServletRequest request) throws Exception {
        final AtomicReference<HttpServletRequest> passed = new AtomicReference<>();
        new SourceAddress.CaptureFilter().doFilter(request, new MockHttpServletResponse(),
                (req, res) -> passed.set((HttpServletRequest) req));
        return passed.get();
    }

    @Test
    void aClientCopyOfTheHeaderIsReplacedByTheRemoteAddress() throws Exception {
        final MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("198.51.100.7");
        request.addHeader(SourceAddress.HEADER.toLowerCase(java.util.Locale.ROOT), "6.6.6.6");
        request.addHeader("Upgrade", "websocket");
        final HttpServletRequest carried = wrapped(request);

        final Map<String, List<String>> seen = asHandshakeSees(carried);
        assertEquals(List.of("198.51.100.7"), seen.get(SourceAddress.HEADER), "only the server's value");
        assertEquals(List.of("websocket"), seen.get("Upgrade"), "every other header passes through");
        assertEquals("198.51.100.7", SourceAddress.Handshake.carried(seen));
        assertEquals("198.51.100.7", carried.getHeader(SourceAddress.HEADER));
    }

    @Test
    void anUnwrappedRequestCarriesNothingEvenWithAGuessedName() {
        // The filter did not run (mis-wired): a client cannot know the per-boot name, so whatever it sent
        // under a guessed one is not read, and the socket records "" (ADR-0053 D1).
        final Map<String, List<String>> forged = Map.of(
                "X-Soliscode-Source-00000000000000000000000000000000", List.of("6.6.6.6"),
                "X-Soliscode-Source-Address", List.of("6.6.6.6"));
        assertNull(SourceAddress.Handshake.carried(forged));
        assertEquals("", SourceAddress.normalise(SourceAddress.Handshake.carried(forged)));
    }
}
