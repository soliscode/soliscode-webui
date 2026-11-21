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
 * User-owned theme WS_* round-trip over the wire (M6.31 slice 2): PUT → GET → re-PUT (revision bump) →
 * LIST → DELETE → GET-empty, with the {@code resource="theme"} discriminator and the correlation echoed.
 * This also proves the wiring end to end: Spring Boot auto-configures the DataSource AND runs Flyway, so
 * {@code V2__user_theme.sql} is applied and the {@link ThemeService}/{@code SqlThemeRepository} bean is
 * reachable from the endpoint — a missing schema or unwired service would fail the PUT. Cross-user and
 * cross-app isolation is unit-tested in the repository contract suite (dev mode authenticates every
 * session as the same synthetic principal + app, so it can't exercise two tenancies here).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpThemeIntegrationTest {

    @LocalServerPort
    private int port;

    @Test
    void savesListsAndDeletesAUserThemeOverTheWire() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");

            final String document = "{\"id\":\"sunset\",\"kind\":\"color\",\"mode\":\"dark\",\"tokens\":{}}";

            // PUT a new theme → WS_RESULT with one entry at revision 1, the document echoed.
            client.wsPut("theme", "sunset", "Sunset", document, 1);
            final SwpFrame putReply = client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000);
            assertNotNull(putReply, "no WS_RESULT for PUT");
            assertEquals(1, putReply.correlation(), "correlation echoed");
            final WsResult put = (WsResult) putReply.payload();
            assertEquals("theme", put.getResource());
            assertEquals(1, put.getEntriesCount());
            assertEquals("sunset", put.getEntries(0).getId());
            assertEquals("Sunset", put.getEntries(0).getName());
            assertEquals(document, put.getEntries(0).getDocument());
            assertEquals(1, put.getEntries(0).getRevision());
            assertTrue(put.getEntries(0).getModifiedMs() > 0, "modifiedMs stamped");

            // GET it back → one entry, document present.
            client.wsGet("theme", "sunset", 2);
            final WsResult got = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(1, got.getEntriesCount());
            assertEquals(document, got.getEntries(0).getDocument());

            // Re-PUT the same id → revision bumps (last-writer-wins).
            client.wsPut("theme", "sunset", "Sunset v2", document, 3);
            final WsResult rePut = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(2, rePut.getEntries(0).getRevision());

            // LIST → present AND carries the full document (unlike the workspace listing, which omits it).
            client.wsList("theme", 4);
            final WsResult list = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(1, list.getEntriesCount());
            assertEquals("sunset", list.getEntries(0).getId());
            assertFalse(list.getEntries(0).getDocument().isEmpty(), "theme listing carries the document");

            // DELETE → WS_RESULT; a follow-up GET finds nothing.
            client.wsDelete("theme", "sunset", 5);
            assertNotNull(client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000), "no WS_RESULT for DELETE");
            client.wsGet("theme", "sunset", 6);
            final WsResult afterDelete =
                    (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(0, afterDelete.getEntriesCount(), "theme is gone");
        } finally {
            client.close();
        }
    }

    @Test
    void refusesAUserThemeWhoseTokenCouldInjectCss() throws Exception {
        // #310: the measured AntD breakout, as a user theme. Refused like a resource-limit rejection (no
        // entry), and nothing is stored.
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            final String hostile = "{\"id\":\"evil\",\"kind\":\"color\",\"mode\":\"light\",\"tokens\":"
                    + "{\"semantic\":{\"--sc-color-text\":\"red;}body{display:none}.x{color:red\"}}}";
            client.wsPut("theme", "evil", "Evil", hostile, 1);
            final WsResult put = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(0, put.getEntriesCount(), "a hostile theme is not saved");
            client.wsGet("theme", "evil", 2);
            final WsResult got = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(0, got.getEntriesCount(), "nothing stored");
            client.wsPut("theme", "broken", "Broken", "not json", 3);
            final WsResult broken = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(0, broken.getEntriesCount(), "a document that is not JSON is not saved");
            client.wsPut("theme", "trailing", "Trailing",
                    "{\"id\":\"t\",\"kind\":\"color\",\"mode\":\"light\",\"tokens\":{}} garbage", 4);
            final WsResult trailing = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(0, trailing.getEntriesCount(), "an object followed by trailing content is not saved");
        } finally {
            client.close();
        }
    }
}
