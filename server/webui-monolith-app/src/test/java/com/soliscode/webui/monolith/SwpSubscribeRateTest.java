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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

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
 * The SUBSCRIBE rate limit (doc 09): a session's subscribes are bounded per second, before any filter is
 * compiled. At one per second, a second SUBSCRIBE sent straight after the first finds the bucket empty.
 * The first carries a malformed filter, so it is refused on the cheap path, with no view built: the gap
 * between the two rate checks is then far under the bucket's one-second refill. It also pins that an
 * invalid-filter attempt still spends a token, since the rate check comes before the filter compile.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpSubscribeRateTest {

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void limits(final DynamicPropertyRegistry registry) {
        registry.add("webui.limits.subscribes-per-second", () -> 1.0);
    }

    @Test
    void aSubscribeBeyondTheRateIsRejected() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");

            // Back to back: the bucket holds one token and refills one per second.
            client.send(new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, 1, 0, Subscribe.newBuilder()
                    .setTableRef(MarketDataBackend.TABLE_REF)
                    .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                    .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                    .setCadenceMs(100)
                    .setFilter("{")
                    .build()));
            client.subscribe(2);
            final SwpFrame first = client.await(MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
            assertNotNull(first, "the first is refused for its filter");
            assertEquals(1, first.subId());
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_FILTER,
                    ((SubscribeReject) first.payload()).getCode(), "the first is within the rate");
            final SwpFrame reject = client.await(MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
            assertNotNull(reject, "the second is over it");
            assertEquals(2, reject.subId());
            final SubscribeReject payload = (SubscribeReject) reject.payload();
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_LIMIT_EXCEEDED, payload.getCode());
            assertEquals("subscribe rate exceeded", payload.getMessage());
        } finally {
            client.close();
        }
    }
}
