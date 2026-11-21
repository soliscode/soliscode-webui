/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.FieldValue;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.Hierarchy;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.SubscribeReject;
import com.soliscode.webui.protocol.generated.v1.SubscribeRejectCode;
import com.soliscode.webui.protocol.generated.v1.Viewport;
import com.soliscode.webui.protocol.generated.v1.Welcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A SCOPED subscription over the wire (ADR-0035): the `threads` table, which declares a `pid` param.
 *
 * <p><strong>This covers the wire CONTRACT, not the data.</strong> The refusals are assertable here
 * because they need no rows. What a scoped subscription actually RECEIVES is asserted in the
 * demo-system e2e suite instead, and that placement is not a preference: no `@SpringBootTest` in this
 * module runs the `demo-system` profile, and one written to do so gets a live subscription over an
 * empty table — the OSHI source sweeps, but its records do not reach the UI tier in this harness. An
 * earlier version of this class asserted on rows and failed for that reason, including when pointed at
 * the unscoped `processes` table, which proved the harness rather than the feature.
 *
 * <p>The distinction that matters for the SUBSCRIBE_UPDATE bug: it is invisible until TWO scopes are
 * live, because a scope's rows only reach the shared store when something demands that scope. One
 * subscription cannot see a missing predicate. That is an e2e-shaped assertion, and it lives there.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"dev", "demo-system"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpScopedSubscriptionTest {

    private static final String THREADS = "threads";
    private static final int SUB_A = 11;
    /** Generous: a scope must reach the adapter through demand before any row can exist. */
    private static final long AWAIT_MS = 20_000;

    @LocalServerPort
    private int port;

    private final SwpCodec codec = new SwpCodec();

    private final class Client extends Endpoint {
        private final BlockingQueue<SwpFrame> inbox = new LinkedBlockingQueue<>();

        @Override
        public void onOpen(final Session session, final EndpointConfig config) {
            session.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) buf -> {
                final byte[] bytes = new byte[buf.remaining()];
                buf.get(bytes);
                inbox.add(codec.decodeProto(bytes));
            });
        }
    }

    private Session connect(final Client client) throws Exception {
        final WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        return container.connectToServer(client, ClientEndpointConfig.Builder.create().build(),
                URI.create("ws://localhost:" + port + "/swp"));
    }

    private void send(final Session session, final SwpFrame frame) throws Exception {
        session.getBasicRemote().sendBinary(ByteBuffer.wrap(codec.encodeProto(frame)));
    }

    private SwpFrame await(final Client client, final MsgType type, final int subId, final long timeoutMs)
            throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            final SwpFrame frame = client.inbox.poll(Math.max(1, remaining), TimeUnit.MILLISECONDS);
            if (frame != null && frame.type() == type && frame.subId() == subId) {
                return frame;
            }
        }
        return null;
    }

    private Welcome handshake(final Client client, final Session session) throws Exception {
        send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(18)).build()));
        final SwpFrame welcome = await(client, MsgType.MSG_TYPE_WELCOME, 0, AWAIT_MS);
        assertNotNull(welcome, "no WELCOME");
        return (Welcome) welcome.payload();
    }

    /**
     * The deployment advertises scoped subscriptions.
     *
     * <p>Without the capability a params-carrying SUBSCRIBE to an older server is served the table
     * UNSCOPED rather than rejected — proto3 discards an unknown field — so the advertisement is what
     * stops a client sending params somewhere they will be silently ignored.
     */
    @Test
    void theDeploymentAdvertisesScopedSubscriptions() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            assertTrue(handshake(client, session).getCapabilitiesList().contains("table-params"),
                    "a scoped table is served here, so the capability must be advertised");
        } finally {
            session.close();
        }
    }

    /** A required param that ARRIVED missing is refused — never served unscoped (ADR-0035 §7). */
    @Test
    void aSubscribeWithoutTheRequiredParamIsRejected() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            handshake(client, session);
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, SUB_A, 0,
                    Subscribe.newBuilder().setTableRef(THREADS)
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9)).build()));

            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SUB_A, AWAIT_MS);
            assertNotNull(reject, "expected a reject, not an unscoped serve");
            final SubscribeReject payload = (SubscribeReject) reject.payload();
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_PARAMS, payload.getCode());
            assertTrue(payload.getMessage().contains("required"), payload.getMessage());
        } finally {
            session.close();
        }
    }

    /** An undeclared param is refused too — a client cannot invent a scope dimension. */
    @Test
    void aSubscribeWithAnUndeclaredParamIsRejected() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            handshake(client, session);
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, SUB_A, 0,
                    Subscribe.newBuilder().setTableRef(THREADS)
                            .putParams("nosuch", FieldValue.newBuilder().setStringValue("x").build())
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9)).build()));

            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SUB_A, AWAIT_MS);
            assertNotNull(reject, "expected a reject");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_PARAMS,
                    ((SubscribeReject) reject.payload()).getCode());
        } finally {
            session.close();
        }
    }

    /**
     * A scoped table cannot be subscribed as a TREE: a tree's membership is its parent/child closure and
     * takes no predicate, so the scope could not be applied. Refused, with the scope's own param supplied.
     */
    @Test
    void aScopedTableIsRefusedAsAHierarchyView() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            handshake(client, session);
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, SUB_A, 0,
                    Subscribe.newBuilder().setTableRef(THREADS)
                            .putParams("pid", FieldValue.newBuilder().setInt64Value(1).build())
                            .setHierarchy(Hierarchy.newBuilder().setParentKey("pid"))
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9)).build()));

            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SUB_A, AWAIT_MS);
            assertNotNull(reject, "expected a reject, not an unscoped tree");
            final SubscribeReject payload = (SubscribeReject) reject.payload();
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_PARAMS, payload.getCode());
            assertTrue(payload.getMessage().startsWith("invalid params: a table that declares params cannot be"
                    + " subscribed as a hierarchy view"), payload.getMessage());
        } finally {
            session.close();
        }
    }
}
