package com.soliscode.webui.monolith;

import java.util.Map;

import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import com.soliscode.webui.metadata.AppDefinition;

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

    @PostMapping("/dev/metadata/republish")
    public ResponseEntity<Map<String, String>> republish() {
        return run(MetadataService::publishBundledUpdate);
    }

    /** Re-publishes the baseline (dropping the added column and panel) — lets the e2e reset between runs. */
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
