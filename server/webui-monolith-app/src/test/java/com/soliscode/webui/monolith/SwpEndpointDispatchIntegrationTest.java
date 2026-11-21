/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import jakarta.websocket.CloseReason;
import jakarta.websocket.Session;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.observability.Metrics;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.ClientMetricSample;
import com.soliscode.webui.protocol.generated.v1.ClientMetrics;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Ping;
import com.soliscode.webui.protocol.generated.v1.Pong;
import com.soliscode.webui.protocol.generated.v1.Resume;

import ch.qos.logback.classic.Level;
import io.micrometer.core.instrument.MeterRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The endpoint's open and dispatch edges that the feature suites do not reach (#358): a socket opened in
 * the startup window, the telemetry lane, a frame type the server knows and does not handle, and a HELLO
 * whose resume names no session.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpEndpointDispatchIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private MarketDataBackend backend;

    @Autowired
    private AuthService auth;

    @Autowired
    private SessionManager sessions;

    @Autowired
    private SessionLimits limits;

    @Autowired
    private MeterRegistry meters;

    /** What a stub socket was asked to do: its closes and its binary buffer cap. */
    private static final class Opened {
        private final List<CloseReason> closes = new ArrayList<>();
        private final List<Integer> bufferCaps = new ArrayList<>();
        private final Session socket = (Session) Proxy.newProxyInstance(Session.class.getClassLoader(),
                new Class<?>[] {Session.class}, (self, method, args) -> switch (method.getName()) {
                    case "close" -> {
                        closes.add((CloseReason) args[0]);
                        yield null;
                    }
                    case "setMaxBinaryMessageBufferSize" -> {
                        bufferCaps.add((Integer) args[0]);
                        yield null;
                    }
                    case "getUserProperties" -> Map.of();
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    case "toString" -> "Session@stub";
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /**
     * A socket opened while any one required service is not up is refused 4400 "service unavailable", and
     * its buffer is never capped; with all four up it is capped at the SWP frame limit and kept.
     */
    @Test
    void aSocketOpenedWithoutEveryRequiredServiceIsRefused() {
        final List<Opened> refused = List.of(new Opened(), new Opened(), new Opened(), new Opened());
        new SwpEndpoint().open(refused.get(0).socket, null, auth, sessions, limits);
        new SwpEndpoint().open(refused.get(1).socket, backend, null, sessions, limits);
        new SwpEndpoint().open(refused.get(2).socket, backend, auth, null, limits);
        new SwpEndpoint().open(refused.get(3).socket, backend, auth, sessions, null);
        for (final Opened opened : refused) {
            assertEquals(1, opened.closes.size(), "one close, the refusal");
            assertEquals(4400, opened.closes.get(0).getCloseCode().getCode());
            assertEquals("service unavailable", opened.closes.get(0).getReasonPhrase());
            assertEquals(List.of(), opened.bufferCaps, "a refused socket is not configured");
        }

        final Opened kept = new Opened();
        new SwpEndpoint().open(kept.socket, backend, auth, sessions, limits);
        assertEquals(List.of(), kept.closes);
        assertEquals(List.of(limits.maxFrameBytes()), kept.bufferCaps);
    }

    /** CLIENT_METRICS is recorded, with no reply: a sample outside the catalog is counted as dropped. */
    @Test
    void clientMetricsAreRecordedWithoutAReply() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            final double before = dropped();
            client.send(SwpFrame.of(2, MsgType.MSG_TYPE_CLIENT_METRICS, ClientMetrics.newBuilder()
                    .addSamples(ClientMetricSample.newBuilder().setName("client.not-in-the-catalog").setValue(1))
                    .build()));
            // Frames from one socket are handled in order, so the PONG proves the metrics were.
            client.send(SwpFrame.of(3, MsgType.MSG_TYPE_PING, Ping.newBuilder().setTs(1).build()));
            assertNotNull(client.await(MsgType.MSG_TYPE_PONG, 5_000), "the socket is still open");
            assertEquals(before + 1, dropped());
        } finally {
            client.close();
        }
    }

    /** A frame of a known type the server has no handler for (a PONG, which only a server sends) is ignored. */
    @Test
    void aKnownTypeWithNoHandlerIsIgnoredAndTheSocketKept() throws Exception {
        try (CapturedLog captured = CapturedLog.of(SwpEndpoint.class, Level.DEBUG)) {
            final ResumeTestClient client = ResumeTestClient.connect(port);
            try {
                client.hello(null);
                assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
                client.send(SwpFrame.of(2, MsgType.MSG_TYPE_PONG, Pong.newBuilder().setTs(1).build()));
                client.send(SwpFrame.of(3, MsgType.MSG_TYPE_PING, Ping.newBuilder().setTs(2).build()));
                assertNotNull(client.await(MsgType.MSG_TYPE_PONG, 5_000), "the socket is still open");
            } finally {
                client.close();
            }
            assertTrue(captured.lines().contains("DEBUG SWP ignoring MSG_TYPE_PONG"), captured.lines().toString());
        }
    }

    /**
     * A resume that names no session (an empty token) starts a fresh one. WELCOME is the fresh path's
     * greeting; a resumed session is answered RESUMED instead.
     */
    @Test
    void aResumeWithAnEmptyTokenStartsAFreshSession() throws Exception {
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(Resume.newBuilder().setSessionToken("").setControlSeq(5).build());
            assertNotNull(client.await(MsgType.MSG_TYPE_WELCOME, 5_000), "a fresh session is WELCOMEd");
            client.send(SwpFrame.of(2, MsgType.MSG_TYPE_PING, Ping.newBuilder().setTs(1).build()));
            assertNotNull(client.await(MsgType.MSG_TYPE_PONG, 5_000));
        } finally {
            client.close();
        }
    }

    private double dropped() {
        final io.micrometer.core.instrument.Counter counter = meters.find(Metrics.CLIENT_METRICS_DROPPED)
                .tag(Metrics.TAG_REASON, Metrics.REASON_UNKNOWN_NAME).counter();
        return counter == null ? 0 : counter.count();
    }
}
