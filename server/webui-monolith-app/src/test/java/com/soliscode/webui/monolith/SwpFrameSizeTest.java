/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Resource limit (doc 09): an oversized inbound frame is a protocol violation and is closed. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
class SwpFrameSizeTest {

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void limits(final DynamicPropertyRegistry registry) {
        registry.add("webui.limits.max-frame-bytes", () -> 64);
    }

    @Test
    void anOversizedFrameClosesTheConnection() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        // A HELLO with a huge token easily exceeds the 64-byte cap ⇒ the server closes before decode.
        client.send(SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder()
                .setToken("x".repeat(500))
                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(3))
                .build()));
        assertTrue(client.closed.await(5, TimeUnit.SECONDS), "oversized frame should close the socket");
        assertEquals(1009, client.closeCode, "oversized frame closes with TOO_BIG (1009)");
    }
}
