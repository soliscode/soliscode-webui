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

import com.soliscode.webui.command.CommandCatalog;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.ColumnSchema;
import com.soliscode.webui.protocol.generated.v1.Metadata;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.SortDir;
import com.soliscode.webui.protocol.generated.v1.SortKey;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.Subscribed;
import com.soliscode.webui.protocol.generated.v1.Viewport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code demo} profile swaps the bundled Application Definition to {@code demo.json} (via the
 * {@code webui.metadata.bundled} property) without disturbing the default dev-harness app. Proves, over
 * a REAL SWP session, that a client requesting metadata with a blank appId is served the active (demo)
 * app — the fix without which the demo client (HELLO label "dev-harness") would receive nothing — and
 * that the demo's order command compiles into the catalog (so it is routable).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({ "dev", "demo" })
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class DemoProfileIntegrationTest {

    @LocalServerPort
    private int port;

    @Test
    void servesTheDemoAppOverABlankAppIdMetadataGet() throws Exception {
        assertEquals("demo", MetadataService.instance().activeAppId(), "demo profile makes demo active");

        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");

            // Blank appId ⇒ the server's active app (demo) — NOT the HELLO client label.
            client.metadataGet("", "", 1);
            final Metadata md = (Metadata) client.await(MsgType.MSG_TYPE_METADATA, 5_000).payload();
            assertEquals("demo", md.getAppId());
            assertEquals("1.0.0", md.getVersion());
            assertTrue(md.getDefinition().contains("panel.watchlist"), "demo views served");
            assertTrue(md.getDefinition().contains("Market Data"), "column group served");
        } finally {
            client.close();
        }

        // The order command compiles from the active (demo) definition — the same catalog the backend
        // compiles at startup — so it is routable under the demo app.
        final AppDefinition def = MetadataService.instance().active("demo").orElseThrow();
        assertTrue(CommandCatalog.compile(def).find("cmd.order").isPresent(), "cmd.order routable");
    }

    @Test
    void servesTheBundledDemoVirtualTableAtStartup() throws Exception {
        // The demo defines a `top-of-book` virtual table (derive totalSize = bidSize + askSize over prices);
        // VirtualTableService runs it from the active metadata at startup, so a client can subscribe to it.
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");

            client.send(new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, 7, 0, Subscribe.newBuilder()
                    .setTableRef("top-of-book")
                    .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                    .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                    .setCadenceMs(100)
                    .build()));

            final SwpFrame subscribed = client.await(MsgType.MSG_TYPE_SUBSCRIBED, 5_000);
            assertNotNull(subscribed, "the bundled demo virtual table is not served over SWP");
            final Set<String> columns = ((Subscribed) subscribed.payload()).getSchemaList().stream()
                    .map(ColumnSchema::getId).collect(Collectors.toSet());
            assertTrue(columns.contains("totalSize"),
                    "the derived column proves the virtual table's computed schema is served: " + columns);
        } finally {
            client.close();
        }
    }
}
