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
import com.soliscode.webui.protocol.generated.v1.MsgType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** METADATA_GET → METADATA serving (M3 task 12): the active definition, then ETag not-modified. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpMetadataIntegrationTest {

    @LocalServerPort
    private int port;

    @Test
    void servesTheActiveDefinitionThenNotModifiedOnAMatchingEtag() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");

            // Empty appId ⇒ the server's ACTIVE (profile-selected) definition — NOT the HELLO client
            // label. Here they coincide ("dev-harness" is both the bundled app and the client label),
            // so this asserts the server-derived value; DemoProfileIntegrationTest pins the case where
            // they differ (active = "demo").
            client.metadataGet("", "", 42);
            final SwpFrame first = client.await(MsgType.MSG_TYPE_METADATA, 5_000);
            assertNotNull(first, "no METADATA");
            assertEquals(42, first.correlation(), "correlation echoed");
            final Metadata md = (Metadata) first.payload();
            assertEquals("dev-harness", md.getAppId());
            assertEquals("0.1.0", md.getVersion());
            assertFalse(md.getEtag().isBlank(), "etag set");
            assertFalse(md.getNotModified());
            assertTrue(md.getDefinition().contains("\"prices\""), "definition carries the table");

            // A second GET presenting the etag is answered not-modified, with no body.
            client.metadataGet("dev-harness", md.getEtag(), 43);
            final Metadata cached = (Metadata) client.await(MsgType.MSG_TYPE_METADATA, 5_000).payload();
            assertTrue(cached.getNotModified(), "matching etag ⇒ not modified");
            assertTrue(cached.getDefinition().isEmpty(), "not-modified omits the body");
        } finally {
            client.close();
        }
    }
}
