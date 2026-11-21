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
 * The shipped forwarded-header policy, booted AS KUBERNETES (ADR-0053 D2): there Spring Boot would turn on
 * {@code native} by itself, so it is application.yaml's explicit {@code none} that keeps X-Forwarded-For
 * untrusted. Remove that line and {@link #xForwardedForIsNotTrustedByDefaultEvenOnKubernetes} fails.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.main.cloud-platform=kubernetes")
@ActiveProfiles("dev")
class SwpSourceAddressIntegrationTest {

    private static final String LOOPBACK = "127.0.0.1";

    @LocalServerPort
    private int port;

    @Autowired
    private DataSource dataSource;

    private String recorded(final Map<String, List<String>> headers) throws Exception {
        return new SourceAddressSockets(port, dataSource).sessionStartAddress(headers);
    }

    @Test
    void aSessionStartRecordsTheSocketsAddress() throws Exception {
        assertEquals(LOOPBACK, recorded(Map.of()));
    }

    @Test
    void aClientCopyOfTheCarrierHeaderIsNotRecorded() throws Exception {
        // The test knows the per-boot name, which a client cannot; even so its copy is replaced.
        assertEquals(LOOPBACK, recorded(Map.of(SourceAddress.HEADER, List.of("6.6.6.6"))));
    }

    /** ADR-0053 D5: every row the endpoint writes names its own socket, not only session.start. */
    @Test
    void everyRowTheEndpointWritesNamesItsSocket() throws Exception {
        assertEquals(Map.of(
                "session.start", LOOPBACK,
                "panel.open", LOOPBACK,
                "command.submit", LOOPBACK,
                "subscription.refresh", LOOPBACK,
                "session.end", LOOPBACK), new SourceAddressSockets(port, dataSource).everyEndpointRow(Map.of()));
    }

    @Test
    void xForwardedForIsNotTrustedByDefaultEvenOnKubernetes() throws Exception {
        assertEquals(LOOPBACK, recorded(Map.of("X-Forwarded-For", List.of("203.0.113.9"))));
    }
}
