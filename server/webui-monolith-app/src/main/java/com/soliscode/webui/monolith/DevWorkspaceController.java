/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Map;

import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dev-only user-state controls. Exposes a reset so the Playwright e2e can clear the SHARED user state
 * between tests: the harness runs one worker against one server as one synthetic principal, so anything
 * a spec persists — the autosaved workspace layout, a saved user theme, a settings write — would
 * otherwise leak into the next test (or, with {@code reuseExistingServer}, the next suite run; #105 was
 * exactly that: a leftover user theme breaking the theme editor's read-only assertion). The reset clears
 * ALL THREE user-scoped stores: workspaces, user themes, and settings. The historical
 * {@code /dev/workspace/reset} path is kept — the e2e fixture and docs reference it. Gated to
 * {@code dev & !demo} (like {@link DevMetadataController}); production and the demo profile have no
 * path to it (WS_* otherwise stays strictly owner-scoped).
 */
@RestController
@Profile("dev & !demo")
public final class DevWorkspaceController {

    /** Creates the controller; it reaches the three stores through their {@code instance()} holders. */
    public DevWorkspaceController() {
        // Stateless: each reset looks the services up afresh.
    }

    /**
     * Clears every subject's workspaces, user themes, and settings — the app's first-run state.
     *
     * @return 200 with {@code {"status": "cleared"}}, or 503 if any of the three services is not up
     */
    @PostMapping("/dev/workspace/reset")
    public ResponseEntity<Map<String, String>> reset() {
        final WorkspaceService workspaces = WorkspaceService.instance();
        final ThemeService themes = ThemeService.instance();
        final SettingsService settings = SettingsService.instance();
        if (workspaces == null || themes == null || settings == null) {
            return ResponseEntity.status(503).build();
        }
        workspaces.clearAll();
        themes.clearAll();
        settings.clearAll();
        return ResponseEntity.ok(Map.of("status", "cleared"));
    }
}
