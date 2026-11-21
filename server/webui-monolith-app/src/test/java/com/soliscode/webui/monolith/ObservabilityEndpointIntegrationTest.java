/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The observability surface (doc 10 / M6.24 slice 1): proves the Prometheus scrape endpoint serves the
 * UI-server metric catalog with live values, and that the readiness probe reflects the drain flag (doc
 * 11 rolling upgrade — a drain flips readiness DOWN ahead of shutdown). This is the demonstrable AC core
 * ("SLO dashboard shows live data"): the dashboards in {@code deploy/observability/} read exactly these
 * series off {@code /actuator/prometheus}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class ObservabilityEndpointIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private DrainState drainState;

    private final HttpClient http = HttpClient.newHttpClient();

    private HttpResponse<String> get(final String path) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void exposesTheSwpMetricCatalogAndDrainAwareReadiness() throws Exception {
        // Prometheus scrape carries the UI-server catalog (Micrometer renders dots as underscores). The
        // gauges register at startup and the frame counters are pre-registered per lane, so all series
        // are present with live values even before any client connects.
        final HttpResponse<String> scrape = get("/actuator/prometheus");
        assertEquals(200, scrape.statusCode());
        final String body = scrape.body();
        assertTrue(body.contains("swp_sessions_active"), "missing swp.sessions.active");
        assertTrue(body.contains("swp_subscriptions_active"), "missing swp.subscriptions.active");
        assertTrue(body.contains("swp_subscriptions_rows"), "missing swp.subscriptions.rows");
        assertTrue(body.contains("swp_frames_out"), "missing swp.frames.out");
        assertTrue(body.contains("lane=\"control\""), "swp.frames.out missing its lane tag");

        // Readiness is UP on a fresh, non-draining instance.
        assertEquals(200, get("/actuator/health/readiness").statusCode());

        // A drain (graceful shutdown) flips readiness DOWN so the LB stops routing new sessions.
        drainState.beginDraining();
        final HttpResponse<String> draining = get("/actuator/health/readiness");
        assertEquals(503, draining.statusCode());
        assertTrue(draining.body().contains("OUT_OF_SERVICE") || draining.body().contains("DOWN"),
                "draining readiness should report not-serving");
    }
}
