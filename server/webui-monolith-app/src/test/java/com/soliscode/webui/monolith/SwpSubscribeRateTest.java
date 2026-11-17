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
import com.soliscode.webui.protocol.generated.v1.SubscribeReject;
import com.soliscode.webui.protocol.generated.v1.SubscribeRejectCode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The SUBSCRIBE rate limit (doc 09): a session's subscribes are bounded per second, before any filter is
 * compiled. At one per second, a second SUBSCRIBE sent straight after the first finds the bucket empty.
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
            client.subscribe(1);
            client.subscribe(2);
            assertNotNull(client.await(MsgType.MSG_TYPE_SUBSCRIBED, 5_000), "the first is within the rate");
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
