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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.SortDir;
import com.soliscode.webui.protocol.generated.v1.SortKey;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.SubscribeReject;
import com.soliscode.webui.protocol.generated.v1.SubscribeRejectCode;
import com.soliscode.webui.protocol.generated.v1.Viewport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * A virtual table republished with a DIFFERENT output schema terminates active subscriptions with a
 * SUBSCRIBE_REJECT STALE so the client re-subscribes to the new schema (#45): the server serves a fresh
 * output table on a schema change, and the old subscribers would otherwise stall on the detached table.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
// BEFORE_CLASS, not AFTER_CLASS: force a fresh dev context immediately before this class so its dev-mode
// AuthService re-registers the process-wide AuthService.instance right before we connect. An OIDC
// integration test (SwpAuthIntegrationTest/SwpRbacIntegrationTest — no @DirtiesContext) leaves that static
// pointing at a JWT-validating AuthService; a dev test that then REUSES a cached dev context would have its
// HELLO's "dev" token rejected as a malformed JWT. Rebuilding here re-asserts dev auth (and re-seeds the
// metadata baseline) deterministically, regardless of suite ordering.
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpVirtualTableSchemaChangeTest {

    private static final int SUB_ID = 7;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort
    private int port;

    @Test
    void aValueSchemaChangeStaleRejectsActiveSubscribers() throws Exception {
        publishVtable("9.9.1", derive("colA")); // v = derive prices + colA
        final ResumeTestClient client = subscribeToV();
        try {
            // Republish v with a DIFFERENT output column (colA → colB) — a schema VALUE change.
            publishVtable("9.9.2", derive("colB"));
            assertStaleReject(client);
        } finally {
            client.close();
        }
    }

    @Test
    void aColumnReorderAlsoStaleRejectsActiveSubscribers() throws Exception {
        publishVtable("9.9.3", project("\"symbol\",\"price\"")); // v = project prices [symbol, price]
        final ResumeTestClient client = subscribeToV();
        try {
            // Republish v with the SAME columns/types in a different ORDER — still a schema change, so the
            // server serves a fresh output table and the order-sensitive compare must STALE-reject the sub.
            publishVtable("9.9.4", project("\"price\",\"symbol\""));
            assertStaleReject(client);
        } finally {
            client.close();
        }
    }

    private ResumeTestClient subscribeToV() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        client.hello(null);
        assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
        client.send(new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, SUB_ID, 0, Subscribe.newBuilder()
                .setTableRef("v")
                .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                .setCadenceMs(100)
                .build()));
        assertNotNull(client.await(MsgType.MSG_TYPE_SUBSCRIBED, 5_000), "no SUBSCRIBED for v");
        return client;
    }

    private static void assertStaleReject(final ResumeTestClient client) throws Exception {
        final SwpFrame reject = client.await(MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
        assertNotNull(reject, "the schema change did not terminate the active subscription");
        assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_STALE,
                ((SubscribeReject) reject.payload()).getCode(),
                "a schema change rejects with STALE (re-subscribe), not another code");
    }

    private static String derive(final String column) {
        return """
                { "id":"v", "type":"virtual", "key":["symbol"],
                  "pipeline":[ {"op":"derive","input":"prices",
                    "columns":[{"id":"%s","type":"int64","expr":"bidSize + askSize"}]} ] }""".formatted(column);
    }

    private static String project(final String columns) {
        return """
                { "id":"v", "type":"virtual", "key":["symbol"],
                  "pipeline":[ {"op":"project","input":"prices","columns":[%s]} ] }""".formatted(columns);
    }

    /** Publish (replacing any prior) the given virtual-table `v` definition at {@code version}. */
    private void publishVtable(final String version, final String vtableJson) throws Exception {
        final MetadataService metadata = MetadataService.instance();
        final ObjectNode root = (ObjectNode) MAPPER.readTree(metadata.active(metadata.activeAppId()).orElseThrow()
                .json());
        ((ObjectNode) root.get("app")).put("version", version);
        final ArrayNode tables = (ArrayNode) root.get("tables");
        for (int i = tables.size() - 1; i >= 0; i--) {
            if ("v".equals(tables.get(i).path("id").asText())) {
                tables.remove(i); // replace the prior definition
            }
        }
        tables.add(MAPPER.readTree(vtableJson));
        metadata.publishAndNotify(MAPPER.writeValueAsString(root));
    }
}
