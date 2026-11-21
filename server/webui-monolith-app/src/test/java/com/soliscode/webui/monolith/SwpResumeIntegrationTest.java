/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Ping;
import com.soliscode.webui.protocol.generated.v1.Resume;
import com.soliscode.webui.protocol.generated.v1.ResumeVerdict;
import com.soliscode.webui.protocol.generated.v1.Resumed;
import com.soliscode.webui.protocol.generated.v1.SubResume;
import com.soliscode.webui.protocol.generated.v1.Welcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Session-resume E2E (M2.10): reconnect within the retention window replays continuously (L9). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpResumeIntegrationTest {

    private static final int SUB = 7;

    @LocalServerPort
    private int port;

    @Test
    void reconnectReplaysContinuouslyAndKeepsTheSession() throws Exception {
        final ResumeTestClient c1 = ResumeTestClient.connect(port);
        c1.hello(null);
        final SwpFrame welcome = c1.await(MsgType.MSG_TYPE_WELCOME, 5_000);
        assertNotNull(welcome, "no WELCOME");
        final String token = ((Welcome) welcome.payload()).getResumeToken();

        c1.subscribe(SUB);
        assertNotNull(c1.await(MsgType.MSG_TYPE_SUBSCRIBED, 5_000), "no SUBSCRIBED");
        assertNotNull(c1.await(MsgType.MSG_TYPE_DELTA, 5_000), "no DELTA");
        final long lastSeq = c1.maxSeq(SUB);
        final long controlSeq = c1.maxSeq(0);

        // Kill the socket; the session is retained.
        c1.close();
        assertTrue(c1.closed.await(5, java.util.concurrent.TimeUnit.SECONDS), "socket did not close");

        // Reconnect with the resume ack: the server should report CONTINUOUS and keep the session.
        final ResumeTestClient c2 = ResumeTestClient.connect(port);
        c2.hello(Resume.newBuilder()
                .setSessionToken(token)
                .putAllLastSeq(Map.of(SUB, lastSeq))
                .setControlSeq(controlSeq)
                .build());
        final SwpFrame resumed = c2.await(MsgType.MSG_TYPE_RESUMED, 5_000);
        assertNotNull(resumed, "no RESUMED");
        assertEquals(ResumeVerdict.RESUME_VERDICT_CONTINUOUS, verdict((Resumed) resumed.payload(), SUB));

        // The resumed session is live: a PING still gets a PONG.
        c2.send(SwpFrame.of(3, MsgType.MSG_TYPE_PING, Ping.newBuilder().setTs(1L).build()));
        assertNotNull(c2.await(MsgType.MSG_TYPE_PONG, 5_000), "resumed session should answer PING");
        c2.close();
    }

    @Test
    void anUnknownResumeTokenStartsAFreshSession() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        // A token for no live session ⇒ the server falls back to a fresh WELCOME, not RESUMED.
        client.hello(Resume.newBuilder().setSessionToken("r-does-not-exist").build());
        assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "expected a fresh WELCOME");
        client.close();
    }

    private static ResumeVerdict verdict(final Resumed resumed, final int subId) {
        return resumed.getSubsList().stream()
                .filter(s -> s.getSubId() == subId)
                .map(SubResume::getVerdict)
                .findFirst()
                .orElse(ResumeVerdict.RESUME_VERDICT_UNSPECIFIED);
    }
}
