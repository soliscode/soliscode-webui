/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.monolith.notification.Audience;
import com.soliscode.webui.monolith.notification.NotificationAction;
import com.soliscode.webui.monolith.notification.NotificationEvent;
import com.soliscode.webui.monolith.notification.Severity;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Notification;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** End-to-end notification fan-out: NotificationService.raise → NOTIFICATION frame at a connected client. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class NotificationFanoutIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private NotificationGateway gateway;

    @Autowired
    private MetadataService metadata;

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

    private Session handshake(final Client client) throws Exception {
        final WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        final Session session = container.connectToServer(client, ClientEndpointConfig.Builder.create().build(),
                URI.create("ws://localhost:" + port + "/swp"));
        session.getBasicRemote().sendBinary(ByteBuffer.wrap(codec.encodeProto(
                SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                        .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(8)).build()))));
        assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
        return session;
    }

    private SwpFrame await(final Client client, final MsgType type, final long timeoutMs)
            throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            final SwpFrame frame = client.inbox.poll(Math.max(1, remaining), TimeUnit.MILLISECONDS);
            if (frame != null && frame.type() == type) {
                return frame;
            }
        }
        return null;
    }

    @Test
    void raiseDeliversNotificationFrameToEntitledSession() throws Exception {
        final Client client = new Client();
        final Session session = handshake(client);
        try {
            gateway.raise(new NotificationEvent("n-1", Severity.WARNING, "Risk limit breached",
                    "Position over limit", "notification.risk", Audience.all(),
                    List.of(new NotificationAction("open-view", "Blotter", "view.blotter")),
                    1_718_000_000_000_000L, metadata.activeAppId()));

            final SwpFrame frame = await(client, MsgType.MSG_TYPE_NOTIFICATION, 5_000);
            assertNotNull(frame, "no NOTIFICATION frame");
            final Notification payload = (Notification) frame.payload();
            assertEquals("n-1", payload.getId());
            assertEquals("Risk limit breached", payload.getTitle());
            assertEquals("notification.risk", payload.getEventClass());
            assertSame(com.soliscode.webui.protocol.generated.v1.Severity.SEVERITY_WARNING, payload.getSeverity());
            assertEquals(1, payload.getActionsCount());
            assertEquals("view.blotter", payload.getActions(0).getTarget());
        } finally {
            session.close();
        }
    }
}
