package com.soliscode.webui.monolith;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.Resume;
import com.soliscode.webui.protocol.v1.ResumeVerdict;
import com.soliscode.webui.protocol.v1.Resumed;
import com.soliscode.webui.protocol.v1.SubResume;
import com.soliscode.webui.protocol.v1.Welcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Buffer-overflow gap (M2.10 AC): a one-frame resume buffer overflows almost immediately while the
 * session is detached, so a reconnect that predates the eviction watermark gets RESUMED{GAP} and
 * must re-subscribe.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
// This test's one-frame resume buffer is a unique context; isolate it (like the sibling SWP integration
// tests) so the static SessionManager.instance() the SwpEndpoint resolves is THIS context's buffer-1
// manager at test time — otherwise another integration test's default-buffer context can win the static.
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpResumeGapTest {

    private static final int SUB = 7;

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void tinyResumeBuffer(final DynamicPropertyRegistry registry) {
        // One retained frame ⇒ a single flush during the disconnect evicts past the client's ack.
        registry.add("webui.session.resume-buffer-frames", () -> 1);
    }

    @Test
    void overflowWhileDetachedReportsGap() throws Exception {
        final ResumeTestClient c1 = ResumeTestClient.connect(port);
        c1.hello(null);
        final SwpFrame welcome = c1.await(MsgType.MSG_TYPE_WELCOME, 5_000);
        assertNotNull(welcome, "no WELCOME");
        final String token = ((Welcome) welcome.payload()).getResumeToken();

        c1.subscribe(SUB);
        assertNotNull(c1.await(MsgType.MSG_TYPE_SUBSCRIBED, 5_000), "no SUBSCRIBED");
        assertNotNull(c1.await(MsgType.MSG_TYPE_DELTA, 5_000), "no DELTA");
        final long lastSeq = c1.maxSeq(SUB);

        c1.close();
        assertTrue(c1.closed.await(5, TimeUnit.SECONDS), "socket did not close");

        // While detached the simulator keeps ticking and the session keeps flushing into a 1-frame
        // buffer, so every frame after the client's ack is evicted. parkNanos, per the test policy.
        LockSupport.parkNanos(800_000_000L);

        final ResumeTestClient c2 = ResumeTestClient.connect(port);
        c2.hello(Resume.newBuilder()
                .setSessionToken(token)
                .putAllLastSeq(Map.of(SUB, lastSeq))
                .build());
        final SwpFrame resumed = c2.await(MsgType.MSG_TYPE_RESUMED, 5_000);
        assertNotNull(resumed, "no RESUMED");
        assertEquals(ResumeVerdict.RESUME_VERDICT_GAP, verdict((Resumed) resumed.payload(), SUB));
        c2.close();
    }

    private static ResumeVerdict verdict(final Resumed resumed, final int subId) {
        return resumed.getSubsList().stream()
                .filter(s -> s.getSubId() == subId)
                .map(SubResume::getVerdict)
                .findFirst()
                .orElse(ResumeVerdict.RESUME_VERDICT_UNSPECIFIED);
    }
}
