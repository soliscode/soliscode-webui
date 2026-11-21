/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Map;

import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.MetadataValidationException;

/**
 * Dev-only metadata controls. Exposes a republish trigger so the live-adoption flow (METADATA_UPDATE →
 * client re-fetch, M3 task 14) can be exercised end to end: it publishes the baseline plus two additive
 * deltas — an added column and an added panel, derived by
 * {@link MetadataService#bundledUpdateJson(String)} — and pushes METADATA_UPDATE to connected clients.
 * Gated to the {@code dev} Spring profile with the demo baselines excluded, which is also what makes the
 * derivation's dev-harness-specific anchors safe: a real, RBAC-gated publish API is a later milestone,
 * so this never exists in production.
 */
@RestController
@Profile("dev & !demo & !demo-system")
public final class DevMetadataController {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Creates the controller; it reaches the metadata service through {@link MetadataService#instance()}. */
    public DevMetadataController() {
        // Stateless: each request looks the service up afresh.
    }

    /**
     * Publishes the baseline plus the two additive deltas, and pushes METADATA_UPDATE.
     *
     * @return 200 with the published {@code appId}, {@code version} and {@code etag}, or 503 if the
     *         metadata service is not up
     */
    @PostMapping("/dev/metadata/republish")
    public ResponseEntity<Map<String, String>> republish() {
        return run(MetadataService::publishBundledUpdate);
    }

    /**
     * Publishes the baseline plus the given panels (#275): {@code {"panels": [...]}}. A refused document is
     * a 422 carrying the validation errors, so the spec that sent it reads why, not a bare 500.
     *
     * @param body the request body, a JSON object whose {@code panels} array holds the panels to add
     * @return 200 with the published {@code appId} and {@code version}; 400 if the body is not JSON or its
     *         {@code panels} is not an array; 422 with the validation errors; 503 if the service is not up
     */
    @PostMapping("/dev/metadata/extend")
    public ResponseEntity<Map<String, Object>> extend(@RequestBody final String body) {
        final MetadataService service = MetadataService.instance();
        if (service == null) {
            return ResponseEntity.status(503).build();
        }
        final JsonNode panels;
        try {
            panels = MAPPER.readTree(body).path("panels");
        } catch (final JsonProcessingException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "the body is not JSON"));
        }
        try {
            final AppDefinition published = service.publishBundledExtended(panels);
            return ResponseEntity.ok(Map.of("appId", published.appId(), "version", published.version()));
        } catch (final MetadataValidationException e) {
            return ResponseEntity.unprocessableContent()
                    .body(Map.of("errors", e.errors().stream().map(String::valueOf).toList()));
        } catch (final IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Re-publishes the baseline (dropping the added column and panel) — lets the e2e reset between runs.
     *
     * @return 200 with the published {@code appId}, {@code version} and {@code etag}, or 503 if the
     *         metadata service is not up
     */
    @PostMapping("/dev/metadata/reset")
    public ResponseEntity<Map<String, String>> reset() {
        return run(MetadataService::publishBundledBaseline);
    }

    private static ResponseEntity<Map<String, String>> run(
            final java.util.function.Function<MetadataService, AppDefinition> action) {
        final MetadataService service = MetadataService.instance();
        if (service == null) {
            return ResponseEntity.status(503).build();
        }
        final AppDefinition published = action.apply(service);
        return ResponseEntity.ok(Map.of(
                "appId", published.appId(),
                "version", published.version(),
                "etag", published.etag()));
    }
}
