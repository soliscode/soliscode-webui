/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.WsEntry;
import com.soliscode.webui.protocol.generated.v1.WsResult;

import ch.qos.logback.classic.Level;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WS_* owner-scoped resource round-trip (M3 task 13): PUT → GET → re-PUT (revision bump) → LIST →
 * DELETE → GET-empty, all over the wire with the correlation echoed. Owner isolation across distinct
 * subjects is unit-tested in WorkspaceRepositoryTest (dev mode authenticates every session as the same
 * synthetic principal, so it can't exercise two subjects here).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpWorkspaceIntegrationTest {

    @LocalServerPort
    private int port;

    @Test
    void savesListsAndDeletesAWorkspaceForTheAuthenticatedOwner() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");

            final String document = "{\"windows\":[],\"panels\":{}}";

            // PUT a new workspace → WS_RESULT with one entry at revision 1, the document echoed.
            client.wsPut("default", "Default", document, 1);
            final SwpFrame putReply = client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000);
            assertNotNull(putReply, "no WS_RESULT for PUT");
            assertEquals(1, putReply.correlation(), "correlation echoed");
            final WsResult put = (WsResult) putReply.payload();
            assertEquals("workspace", put.getResource());
            assertEquals(1, put.getEntriesCount());
            final WsEntry stored = put.getEntries(0);
            assertEquals("default", stored.getId());
            assertEquals("Default", stored.getName());
            assertEquals(document, stored.getDocument());
            assertEquals(1, stored.getRevision());
            assertTrue(stored.getModifiedMs() > 0, "modifiedMs stamped");

            // GET it back → one entry, document present.
            client.wsGet("default", 2);
            final WsResult got = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(1, got.getEntriesCount());
            assertEquals(document, got.getEntries(0).getDocument());

            // Re-PUT the same id → revision bumps (last-write-wins).
            client.wsPut("default", "Default", "{\"windows\":[1],\"panels\":{}}", 3);
            final WsResult rePut = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(2, rePut.getEntries(0).getRevision());

            // LIST → the entry is present; listings carry metadata but omit the document body.
            client.wsList(4);
            final WsResult list = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(1, list.getEntriesCount());
            assertEquals("default", list.getEntries(0).getId());
            assertTrue(list.getEntries(0).getDocument().isEmpty(), "list omits the document body");
            assertEquals(2, list.getEntries(0).getRevision());

            // DELETE → WS_RESULT; a follow-up GET finds nothing.
            client.wsDelete("default", 5);
            assertNotNull(client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000), "no WS_RESULT for DELETE");
            client.wsGet("default", 6);
            final WsResult afterDelete =
                    (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
            assertEquals(0, afterDelete.getEntriesCount(), "workspace is gone");
        } finally {
            client.close();
        }
    }

    /**
     * A rejected PUT logs the client's id escaped and quoted, on one line, for every resource that can
     * carry one (#267). Settings ids must be a scope path, so a hostile one never reaches its store; the
     * three share one log site, so none of them can be the one left logging the id raw.
     */
    @Test
    void aRejectedPutLogsTheClientsIdEscapedOnOneLine() throws Exception {
        final String hostile = "x\r\nFORGED level=ERROR \"q\"";
        final String oversizedName = "n".repeat(257);   // every store's name cap is 256 bytes
        try (CapturedLog captured = CapturedLog.of(SwpEndpoint.class, Level.DEBUG)) {
            final ResumeTestClient client = ResumeTestClient.connect(port);
            try {
                client.hello(null);
                assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
                int correlation = 0;
                for (final String resource : List.of("workspace", "theme")) {
                    client.wsPut(resource, hostile, oversizedName, "{}", ++correlation);
                    final WsResult put = (WsResult) client.await(MsgType.MSG_TYPE_WS_RESULT, 5_000).payload();
                    assertEquals(0, put.getEntriesCount(), resource + ": the oversized name is rejected");
                }
            } finally {
                client.close();
            }
            final List<String> rejected = captured.lines().stream().filter(l -> l.contains("WS_PUT")).toList();
            final String escaped = "\"x\\u000D\\u000AFORGED level=ERROR \\\"q\\\"\"";
            assertEquals(List.of(
                    "DEBUG WS_PUT workspace rejected (resource limit or content) for id " + escaped,
                    "DEBUG WS_PUT theme rejected (resource limit or content) for id " + escaped),
                    rejected);
        }
    }
}
