/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An operator behind a proxy turns on {@code native} (doc 11): Tomcat's RemoteIpValve then rewrites
 * {@code getRemoteAddr()} from X-Forwarded-For sent by a trusted peer (here 127.0.0.1, in the default
 * internal proxies), and the audit row records what it resolved, normalised (ADR-0053 D2, D3).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.forward-headers-strategy=native")
@ActiveProfiles("dev")
class SwpForwardedSourceAddressIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private DataSource dataSource;

    private String forwardedFor(final String value) throws Exception {
        return new SourceAddressSockets(port, dataSource)
                .sessionStartAddress(Map.of("X-Forwarded-For", List.of(value)));
    }

    @Test
    void aTrustedProxysForwardedAddressIsRecorded() throws Exception {
        assertEquals("203.0.113.9", forwardedFor("203.0.113.9"));
    }

    @Test
    void theRightmostUntrustedHopIsRecorded() throws Exception {
        assertEquals("198.51.100.7", forwardedFor("203.0.113.9, 198.51.100.7"));
    }

    @Test
    void aForwardedPortIsStripped() throws Exception {
        assertEquals("203.0.113.9", forwardedFor("203.0.113.9:4711"));
    }

    @Test
    void junkTheValvePassesThroughIsRecordedAsInvalid() throws Exception {
        // Measured: the valve hands this to getRemoteAddr() verbatim (ADR-0053, Facts).
        assertEquals(SourceAddress.INVALID, forwardedFor("<script>" + "x".repeat(200)));
    }
}
