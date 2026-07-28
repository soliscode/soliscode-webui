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
import com.soliscode.webui.protocol.v1.Subscribed;
import com.soliscode.webui.protocol.v1.Viewport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * End-to-end (#45): a metadata-defined virtual table is served over SWP exactly like a source table. A
 * {@code project → derive} virtual table over the sim-fed {@code prices} is published at runtime; the
 * VirtualTableService taps {@code prices}, computes the output, and registers it, so a SUBSCRIBE to the
 * virtual-table ref returns SUBSCRIBED with the computed schema and live DELTAs — proving the whole path
 * (metadata → VirtualTableService → tap → output table → SwpEndpoint → wire).
 *
 * <p>The leading {@code project} drops {@code prices}' {@code timestamp} column: the CEL checker binds every
 * column in scope and rejects a TIMESTAMP/BYTES/ENUM binding, so the {@code derive} expression only compiles
 * once those columns are projected away.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpVirtualTableIntegrationTest {

    private static final int SUB_ID = 7;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // A project (drops the timestamp `lastUpdate` so the derive compiles over the remaining columns) then a
    // derive adding a computed `size`. Output: symbol, price, bidSize, askSize, size (5 columns).
    private static final String TOP_OF_BOOK = """
            { "id":"top-of-book", "type":"virtual", "key":["symbol"],
              "pipeline":[
                {"op":"project","input":"prices","columns":["symbol","price","bidSize","askSize"]},
                {"op":"derive","columns":[{"id":"size","type":"int64","expr":"bidSize + askSize"}]}
              ] }""";

    @LocalServerPort
    private int port;

    @Test
    void servesAMetadataDefinedVirtualTableOverSwp() throws Exception {
        publishTopOfBookVirtualTable();

        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");

            client.send(new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, SUB_ID, 0, Subscribe.newBuilder()
                    .setTableRef("top-of-book")
                    .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                    .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                    .setCadenceMs(100)
                    .build()));

            final SwpFrame subscribed = client.await(MsgType.MSG_TYPE_SUBSCRIBED, 5_000);
            assertNotNull(subscribed, "no SUBSCRIBED for the virtual table");
            assertEquals(5, ((Subscribed) subscribed.payload()).getSchemaCount(),
                    "the virtual table's computed schema: symbol, price, bidSize, askSize, size");

            assertNotNull(client.await(MsgType.MSG_TYPE_DELTA, 5_000),
                    "no DELTA — the virtual table isn't pipelining the tapped source's live rows");
        } finally {
            client.close();
        }
    }

    /** Splice the top-of-book virtual table into the active definition and republish (VirtualTableService runs it). */
    private static void publishTopOfBookVirtualTable() throws Exception {
        final MetadataService metadata = MetadataService.instance();
        final String activeJson = metadata.active(metadata.activeAppId()).orElseThrow().json();
        final ObjectNode root = (ObjectNode) MAPPER.readTree(activeJson);
        ((ObjectNode) root.get("app")).put("version", "9.9.0"); // a fresh (immutable) version to publish
        ((ArrayNode) root.get("tables")).add(MAPPER.readTree(TOP_OF_BOOK));
        metadata.publishAndNotify(MAPPER.writeValueAsString(root));
    }
}
