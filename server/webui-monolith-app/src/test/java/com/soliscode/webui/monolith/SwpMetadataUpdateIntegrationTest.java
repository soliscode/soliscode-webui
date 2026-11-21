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
import com.soliscode.webui.protocol.generated.v1.Metadata;
import com.soliscode.webui.protocol.generated.v1.MetadataUpdate;
import com.soliscode.webui.protocol.generated.v1.MsgType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * METADATA_UPDATE live adoption (M3 task 14): publishing a new active version pushes METADATA_UPDATE to
 * connected sessions, and the new definition (with the added view) is then served over METADATA_GET.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpMetadataUpdateIntegrationTest {

    @LocalServerPort
    private int port;

    @Test
    void pushesMetadataUpdateOnPublishAndServesTheNewDefinition() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");

            // Baseline: the bundled v0.1.0 has only the prices view.
            client.metadataGet("", "", 1);
            final Metadata initial = (Metadata) client.await(MsgType.MSG_TYPE_METADATA, 5_000).payload();
            assertEquals("0.1.0", initial.getVersion());
            assertTrue(initial.getDefinition().contains("panel.prices"));
            assertTrue(!initial.getDefinition().contains("panel.top-movers"), "no new view yet");

            // Publish a new active version (adds view.top-movers) — broadcasts METADATA_UPDATE.
            MetadataService.instance().publishBundledUpdate();

            final SwpFrame pushed = client.await(MsgType.MSG_TYPE_METADATA_UPDATE, 5_000);
            assertNotNull(pushed, "no METADATA_UPDATE pushed");
            final MetadataUpdate update = (MetadataUpdate) pushed.payload();
            assertEquals("dev-harness", update.getAppId());
            assertEquals("0.2.0", update.getVersion());
            assertTrue(!update.getEtag().isBlank(), "etag set");

            // Re-fetch (the client presents no etag) — the new definition carries the added view.
            client.metadataGet("", "", 2);
            final Metadata updated = (Metadata) client.await(MsgType.MSG_TYPE_METADATA, 5_000).payload();
            assertEquals("0.2.0", updated.getVersion());
            assertTrue(updated.getDefinition().contains("panel.top-movers"), "new view served");
        } finally {
            client.close();
        }
    }
}
