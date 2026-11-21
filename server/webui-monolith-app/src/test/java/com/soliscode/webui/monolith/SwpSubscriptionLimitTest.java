/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.SubscribeReject;
import com.soliscode.webui.protocol.generated.v1.SubscribeRejectCode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Resource limit (doc 09): a session may hold at most the configured number of subscriptions. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
class SwpSubscriptionLimitTest {

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void limits(final DynamicPropertyRegistry registry) {
        registry.add("webui.limits.max-subscriptions", () -> 2);
        registry.add("webui.limits.subscribes-per-second", () -> 1000.0); // isolate the count cap
    }

    @Test
    void subscribingBeyondTheLimitIsRejected() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");

            client.subscribe(1);
            assertNotNull(client.await(MsgType.MSG_TYPE_SUBSCRIBED, 5_000), "sub 1 should succeed");
            client.subscribe(2);
            assertNotNull(client.await(MsgType.MSG_TYPE_SUBSCRIBED, 5_000), "sub 2 should succeed");

            // The third exceeds max-subscriptions=2 ⇒ typed reject.
            client.subscribe(3);
            final SwpFrame reject = client.await(MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
            assertNotNull(reject, "sub 3 should be rejected");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_LIMIT_EXCEEDED,
                    ((SubscribeReject) reject.payload()).getCode());
        } finally {
            client.close();
        }
    }
}
