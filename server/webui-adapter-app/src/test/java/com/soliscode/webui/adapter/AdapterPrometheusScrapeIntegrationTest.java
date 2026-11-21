/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Boots the REAL adapter web context and proves the {@code /actuator/prometheus} scrape the
 * {@code application.yaml} exposes is actually WIRED (#86): without {@code micrometer-registry-prometheus}
 * on the classpath the endpoint is absent and a scrape returns 404/empty — which reads as an idle service
 * rather than a broken target, staying invisible until an incident. This is the "configured ≠ wired" guard
 * (cf. {@code AuditWiringIntegrationTest} for the Boot 4 Flyway split, which this batch learned from).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = "webui.adapter.autostart=false")
class AdapterPrometheusScrapeIntegrationTest {

    @LocalServerPort
    private int port;

    @Test
    void prometheusEndpointServesANonEmptyScrape() throws Exception {
        final HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/prometheus")).build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode())
                .as("the exposed /actuator/prometheus must be wired (200), not absent (404)")
                .isEqualTo(200);
        // A real scrape carries Prometheus exposition-format metric families (every one has a `# TYPE`
        // line); the always-present JVM meters guarantee it's non-empty when the registry is wired.
        assertThat(response.body())
                .as("the scrape must carry Prometheus-format metric families, not be empty")
                .isNotBlank()
                .contains("# TYPE");
    }
}
