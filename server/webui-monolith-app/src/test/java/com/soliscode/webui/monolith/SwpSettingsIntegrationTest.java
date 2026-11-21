/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.WsResult;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Per-user settings WS_* round-trip over the wire (issue #54): PUT → GET → re-PUT (revision bump) → LIST
 * → DELETE → GET-empty, with the {@code resource="settings"} discriminator and the correlation echoed.
 * Proves the wiring end to end: Spring Boot auto-configures the DataSource AND runs Flyway, so
 * {@code V3__user_setting.sql} is applied and the {@link SettingsService}/{@code SqlSettingsRepository}
 * bean is reachable from the endpoint — a missing schema or unwired service would fail the PUT. The
 * document is a scope-path map ({@code {settingId: value}}); the LIST must carry the full body (like
 * themes, unlike workspaces) so the client hydrates its whole cascade in one round trip. Cross-user
 * isolation is unit-tested in the repository contract suite (dev mode authenticates every session as the
 * same synthetic principal, so it can't exercise two tenancies here).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpSettingsIntegrationTest {

    @LocalServerPort
    private int port;

    @Test
    void savesListsAndDeletesUserSettingsOverTheWire() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");

            final String document = "{\"theme.mode\":\"dark\",\"grid.flashDurationMs\":250}";

            // PUT the global scope-path document → WS_RESULT with one entry at revision 1, body echoed.
            client.wsPut("settings", "global", "", document, 1);
            final SwpFrame putReply = client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000);
            assertNotNull(putReply, "no WS_RESULT for PUT");
            assertEquals(1, putReply.correlation(), "correlation echoed");
            final WsResult put = (WsResult) putReply.payload();
            assertEquals("settings", put.getResource());
            assertEquals(1, put.getEntriesCount());
            assertEquals("global", put.getEntries(0).getId());
            assertEquals(document, put.getEntries(0).getDocument());
            assertEquals(1, put.getEntries(0).getRevision());
            assertTrue(put.getEntries(0).getModifiedMs() > 0, "modifiedMs stamped");

            // GET it back → one entry, document present.
            client.wsGet("settings", "global", 2);
            final WsResult got = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(1, got.getEntriesCount());
            assertEquals(document, got.getEntries(0).getDocument());

            // Re-PUT the same scope path → revision bumps (last-writer-wins).
            client.wsPut("settings", "global", "", "{\"theme.mode\":\"light\"}", 3);
            final WsResult rePut = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(2, rePut.getEntries(0).getRevision());

            // A second scope path (app-scoped) coexists under the same owner. It must be the ACTIVE
            // app's scope — the server only honours `global` and `app:<activeAppId>`, so the previous
            // `app:market-app` here is now (correctly) refused: under the `dev` profile the active app is
            // `dev-harness`, and a client does not get to address another app's settings.
            client.wsPut("settings", "app:dev-harness", "", "{\"blotter.rows\":40}", 4);
            assertNotNull(client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000), "no WS_RESULT for app PUT");

            // LIST → both scope paths, EACH carrying its full document (the client needs the bodies).
            client.wsList("settings", 5);
            final WsResult list = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(2, list.getEntriesCount());
            for (int i = 0; i < list.getEntriesCount(); i++) {
                assertFalse(list.getEntries(i).getDocument().isEmpty(),
                        "settings listing carries the document body");
            }

            // DELETE the global doc → WS_RESULT; a follow-up GET finds nothing.
            client.wsDelete("settings", "global", 6);
            assertNotNull(client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000), "no WS_RESULT for DELETE");
            client.wsGet("settings", "global", 7);
            final WsResult afterDelete =
                    (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(0, afterDelete.getEntriesCount(), "global settings doc is gone");
        } finally {
            client.close();
        }
    }

    /**
     * The settings scope path is a CLIENT-supplied id, so the server must only honour the scopes this
     * session may address: {@code global} and the ACTIVE app. Without this a client could read, overwrite
     * or delete another app's settings within its own subject, and a LIST would return every app's
     * documents for that user (sweep finding on #87's boundary).
     *
     * <p>That {@code global} stays addressable is already proven end-to-end by
     * {@link #savesListsAndDeletesUserSettingsOverTheWire} above — deliberately not re-asserted here,
     * because dev mode authenticates every session as the SAME synthetic principal, so a second write to
     * {@code global} would bump the revision that test pins.
     */
    @Test
    void refusesASettingsScopePathForAnAppThisSessionMayNotAddress() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");

            // A PUT into some OTHER app's scope path must not store anything.
            client.wsPut("settings", "app:some-other-app", "", "{\"a\":1}", 7);
            final SwpFrame putReply = client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000);
            assertNotNull(putReply, "no WS_RESULT for the refused PUT");
            assertEquals(7, putReply.correlation(), "correlation echoed");
            assertTrue(((WsResult) putReply.payload()).getEntriesList().isEmpty(),
                    "a non-addressable scope path must store nothing");

            // ...and a GET of it must return nothing, whether or not anything was ever stored there.
            client.wsGet("settings", "app:some-other-app", 8);
            final SwpFrame getReply = client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000);
            assertNotNull(getReply, "no WS_RESULT for the refused GET");
            assertTrue(((WsResult) getReply.payload()).getEntriesList().isEmpty(),
                    "a non-addressable scope path must never be readable");
        } finally {
            client.close();
        }
    }

}
