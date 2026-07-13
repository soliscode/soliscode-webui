package com.soliscode.webui.monolith;

import java.util.Map;

import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dev-only workspace controls. Exposes a reset so the Playwright e2e can clear the shared owner-scoped
 * workspace between tests (the harness runs one worker sharing a single {@code default} workspace, so a
 * layout autosaved by one spec would otherwise restore into the next — see the dev-harness test isolation
 * fix). Gated to {@code dev & !demo} (like {@link DevMetadataController}); production and the demo
 * profile have no path to it (WS_* otherwise stays strictly owner-scoped).
 */
@RestController
@Profile("dev & !demo")
public final class DevWorkspaceController {

    /** Clears every subject's workspaces so the next test starts from the app's first-run layout. */
    @PostMapping("/dev/workspace/reset")
    public ResponseEntity<Map<String, String>> reset() {
        final WorkspaceService service = WorkspaceService.instance();
        if (service == null) {
            return ResponseEntity.status(503).build();
        }
        service.clearAll();
        return ResponseEntity.ok(Map.of("status", "cleared"));
    }
}
