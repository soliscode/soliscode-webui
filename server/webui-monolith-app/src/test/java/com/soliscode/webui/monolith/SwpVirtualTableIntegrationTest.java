/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.ColumnSchema;
import com.soliscode.webui.protocol.generated.v1.Delta;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Row;
import com.soliscode.webui.protocol.generated.v1.SortDir;
import com.soliscode.webui.protocol.generated.v1.SortKey;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.Subscribed;
import com.soliscode.webui.protocol.generated.v1.Viewport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * End-to-end (#45): a metadata-defined virtual table is served over SWP exactly like a source table. A
 * {@code derive} virtual table over the sim-fed {@code prices} is published at runtime; the
 * VirtualTableService taps {@code prices}, computes the output, and registers it, so a SUBSCRIBE to the
 * virtual-table ref returns SUBSCRIBED with the computed schema and live DELTAs carrying the derived column —
 * proving the whole path (metadata → VirtualTableService → tap → output table → SwpEndpoint → wire).
 *
 * <p>The derive runs directly over {@code prices} even though it carries a {@code timestamp} column
 * ({@code lastUpdate}): an unsupported-type column in scope no longer blocks an expression that ignores it,
 * and it passes through to the served output schema.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
// AFTER_CLASS: publishAndNotify mutates the shared singleton MetadataService (a fresh active version), so
// evict the mutated context afterwards — otherwise a later test sharing it would see the spliced 9.9.0
// definition rather than the bundled baseline. (The test reads the active definition dynamically, so it
// tolerates a non-pristine starting version and needs no BEFORE_CLASS eviction.)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SwpVirtualTableIntegrationTest {

    private static final int SUB_ID = 7;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // A derive over prices adding a computed `size` — directly, without projecting away the timestamp column.
    // Output columns: the prices columns (incl. lastUpdate) plus size.
    private static final String TOP_OF_BOOK = """
            { "id":"top-of-book", "type":"virtual", "key":["symbol"],
              "pipeline":[
                {"op":"derive","input":"prices",
                 "columns":[{"id":"size","type":"int64","expr":"bidSize + askSize"}]}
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
            // The announced schema is the COMPUTED output: the derived `size` is present on top of the
            // passed-through source columns (incl. the `lastUpdate` timestamp) — proving it is the virtual
            // table's output, not something else (only the virtual table carries `size`).
            final Set<String> columns = ((Subscribed) subscribed.payload()).getSchemaList().stream()
                    .map(ColumnSchema::getId).collect(Collectors.toSet());
            assertEquals(Set.of("symbol", "price", "bidSize", "askSize", "lastUpdate", "size"), columns,
                    "the computed schema: the prices columns (incl. the passed-through timestamp) plus size");

            // A DELTA whose upsert row carries the derived `size` == bidSize + askSize — proving the pipeline
            // actually computed the tapped source's live rows (not an empty/passthrough table).
            final Row row = awaitUpsertRow(client, 5_000);
            assertNotNull(row, "no upsert DELTA — the virtual table isn't pipelining the tapped source's rows");
            assertEquals(row.getFieldsOrThrow("bidSize").getInt64Value()
                            + row.getFieldsOrThrow("askSize").getInt64Value(),
                    row.getFieldsOrThrow("size").getInt64Value(),
                    "the derived `size` equals bidSize + askSize — the derive ran over the tapped source");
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

    /** Awaits the first DELTA for the subscription that carries an upsert row, or null on timeout. */
    private static Row awaitUpsertRow(final ResumeTestClient client, final long timeoutMs)
            throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final SwpFrame frame = client.await(MsgType.MSG_TYPE_DELTA, (deadline - System.nanoTime()) / 1_000_000L);
            if (frame != null && ((Delta) frame.payload()).getUpsertsCount() > 0) {
                return ((Delta) frame.payload()).getUpserts(0);
            }
        }
        return null;
    }
}
