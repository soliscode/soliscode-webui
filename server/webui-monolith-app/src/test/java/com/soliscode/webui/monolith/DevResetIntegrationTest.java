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

import com.soliscode.webui.repository.SettingDoc;
import com.soliscode.webui.repository.ThemeDoc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The dev reset seam clears ALL user-scoped state (#105): the e2e harness runs one worker against one
 * server as one synthetic principal, and {@code reuseExistingServer} keeps that server across suite
 * runs — so a leftover user theme (or settings/workspace write) from one run breaks the next unless
 * {@code POST /dev/workspace/reset} wipes every store, not just workspaces. Seeds each of the three
 * stores across two subjects, resets over HTTP, and requires all of them empty.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class DevResetIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private WorkspaceService workspaces;
    @Autowired
    private ThemeService themes;
    @Autowired
    private SettingsService settings;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void resetClearsWorkspacesThemesAndSettingsForEverySubject() throws Exception {
        workspaces.put("user-a", "default", "Default", "{\"layout\":1}");
        workspaces.put("user-b", "default", "Default", "{\"layout\":2}");
        assertTrue(themes.put("user-a", "app-x", theme("my-dark")).isPresent());
        assertTrue(themes.put("user-b", "app-y", theme("my-light")).isPresent());
        assertTrue(settings.put("user-a", setting("global")).isPresent());
        assertTrue(settings.put("user-b", setting("app:app-x")).isPresent());

        final HttpResponse<String> reply = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/dev/workspace/reset"))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, reply.statusCode());

        assertFalse(workspaces.get("user-a", "default").isPresent());
        assertFalse(workspaces.get("user-b", "default").isPresent());
        assertTrue(themes.list("user-a", "app-x").isEmpty());
        assertTrue(themes.list("user-b", "app-y").isEmpty());
        assertTrue(settings.list("user-a").isEmpty());
        assertTrue(settings.list("user-b").isEmpty());
    }

    private static ThemeDoc theme(final String id) {
        return new ThemeDoc(id, id, "{\"kind\":\"color\",\"mode\":\"dark\",\"tokens\":{}}", 0L, 0L);
    }

    private static SettingDoc setting(final String id) {
        return new SettingDoc(id, id, "{\"theme.mode\":\"dark\"}", 0L, 0L);
    }
}
