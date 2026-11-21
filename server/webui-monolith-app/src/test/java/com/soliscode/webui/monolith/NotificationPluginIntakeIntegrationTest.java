/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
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
import com.soliscode.webui.protocol.generated.v1.Command;
import com.soliscode.webui.protocol.generated.v1.CommandReject;
import com.soliscode.webui.protocol.generated.v1.FieldValue;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Notification;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * End-to-end plugin intake: a client submits an over-limit order; the simulator (a plugin) rejects it
 * AND raises a notification via PluginContext, which the host rate-caps and the monolith fans out — so
 * the client receives both the COMMAND_REJECT and the NOTIFICATION frame.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class NotificationPluginIntakeIntegrationTest {

    private static final int SUB_ID = 7;

    @LocalServerPort
    private int port;

    private final SwpCodec codec = new SwpCodec();

    private final class Client extends Endpoint {
        private final BlockingQueue<SwpFrame> inbox = new LinkedBlockingQueue<>();
        private final List<SwpFrame> buffer = new ArrayList<>();

        @Override
        public void onOpen(final Session session, final EndpointConfig config) {
            session.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) buf -> {
                final byte[] bytes = new byte[buf.remaining()];
                buf.get(bytes);
                inbox.add(codec.decodeProto(bytes));
            });
        }
    }

    private Session handshake(final Client client) throws Exception {
        final WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        final Session session = container.connectToServer(client, ClientEndpointConfig.Builder.create().build(),
                URI.create("ws://localhost:" + port + "/swp"));
        send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(8)).build()));
        assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
        return session;
    }

    private void send(final Session session, final SwpFrame frame) throws Exception {
        session.getBasicRemote().sendBinary(ByteBuffer.wrap(codec.encodeProto(frame)));
    }

    /** Awaits a frame of {@code type}, buffering other frames so a later await can still find them. */
    private SwpFrame await(final Client client, final MsgType type, final long timeoutMs)
            throws InterruptedException {
        for (final SwpFrame buffered : client.buffer) {
            if (buffered.type() == type) {
                client.buffer.remove(buffered);
                return buffered;
            }
        }
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            final SwpFrame frame = client.inbox.poll(Math.max(1, remaining), TimeUnit.MILLISECONDS);
            if (frame == null) {
                continue;
            }
            if (frame.type() == type) {
                return frame;
            }
            client.buffer.add(frame); // not what we're waiting for now — keep it for a later await
        }
        return null;
    }

    @Test
    void overLimitOrderRejectAlsoRaisesAPluginNotification() throws Exception {
        final Client client = new Client();
        final Session session = handshake(client);
        try {
            // A schema-valid order whose qty exceeds the simulator's position limit (server-only rule).
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_COMMAND, SUB_ID, 70, Command.newBuilder()
                    .setCommandId("cmd.order")
                    .putParams("symbol", FieldValue.newBuilder().setStringValue("AAPL").build())
                    .putParams("qty", FieldValue.newBuilder().setInt64Value(2_000_000L).build())
                    .build()));

            final SwpFrame reject = await(client, MsgType.MSG_TYPE_COMMAND_REJECT, 5_000);
            assertNotNull(reject, "no COMMAND_REJECT");
            assertEquals("POSITION_LIMIT", ((CommandReject) reject.payload()).getCode(),
                    "the simulator (not validation) must have rejected, so it raised the notification");
            final SwpFrame frame = await(client, MsgType.MSG_TYPE_NOTIFICATION, 5_000);
            assertNotNull(frame, "no NOTIFICATION raised by the plugin");
            final Notification payload = (Notification) frame.payload();
            assertEquals("notification.order-reject", payload.getEventClass());
        } finally {
            session.close();
        }
    }
}
