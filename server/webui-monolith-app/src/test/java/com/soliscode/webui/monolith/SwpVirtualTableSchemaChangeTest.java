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
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.SortDir;
import com.soliscode.webui.protocol.v1.SortKey;
import com.soliscode.webui.protocol.v1.Subscribe;
import com.soliscode.webui.protocol.v1.SubscribeReject;
import com.soliscode.webui.protocol.v1.SubscribeRejectCode;
import com.soliscode.webui.protocol.v1.Viewport;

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
    void aSchemaChangingRepublishStaleRejectsActiveSubscribers() throws Exception {
        publishDerivedColumn("9.9.1", "colA"); // v = derive prices + colA
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");

            client.send(new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, SUB_ID, 0, Subscribe.newBuilder()
                    .setTableRef("v")
                    .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                    .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                    .setCadenceMs(100)
                    .build()));
            assertNotNull(client.await(MsgType.MSG_TYPE_SUBSCRIBED, 5_000), "no SUBSCRIBED for v");

            // Republish v with a DIFFERENT output column (colA → colB) — a schema change.
            publishDerivedColumn("9.9.2", "colB");

            final SwpFrame reject = client.await(MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
            assertNotNull(reject, "the schema change did not terminate the active subscription");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_STALE,
                    ((SubscribeReject) reject.payload()).getCode(),
                    "a schema change rejects with STALE (re-subscribe), not another code");
        } finally {
            client.close();
        }
    }

    /** Publish (replacing any prior) a virtual table `v` = derive over prices adding an int64 {@code column}. */
    private void publishDerivedColumn(final String version, final String column) throws Exception {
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
        tables.add(MAPPER.readTree("""
                { "id":"v", "type":"virtual", "key":["symbol"],
                  "pipeline":[ {"op":"derive","input":"prices",
                    "columns":[{"id":"%s","type":"int64","expr":"bidSize + askSize"}]} ] }"""
                .formatted(column)));
        metadata.publishAndNotify(MAPPER.writeValueAsString(root));
    }
}
