/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.UUID;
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
import com.soliscode.webui.monolith.notification.NotificationEvent;
import com.soliscode.webui.monolith.notification.Severity;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Notification;
import com.soliscode.webui.protocol.generated.v1.Notifications;
import com.soliscode.webui.protocol.generated.v1.NotificationsGet;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;
import com.soliscode.webui.protocol.generated.v1.Welcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end #51 recovery slice: WELCOME advertises {@code notification-recovery}, a raised
 * notification reaches the live session AND the history, and a correlated NOTIFICATIONS_GET returns it
 * (the drain barrier makes the just-persisted event visible to the immediately-following read).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpNotificationRecoveryIntegrationTest {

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

    private Session connect(final Client client) throws Exception {
        final WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        return container.connectToServer(client, ClientEndpointConfig.Builder.create().build(),
                URI.create("ws://localhost:" + port + "/swp"));
    }

    private void send(final Session session, final SwpFrame frame) throws Exception {
        session.getBasicRemote().sendBinary(ByteBuffer.wrap(codec.encodeProto(frame)));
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
    void welcomeAdvertisesRecoveryAndGetReturnsRaisedNotification() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(15)).build()));
            final SwpFrame welcomeFrame = await(client, MsgType.MSG_TYPE_WELCOME, 5_000);
            assertNotNull(welcomeFrame, "no WELCOME");
            final Welcome welcome = (Welcome) welcomeFrame.payload();
            assertTrue(welcome.getCapabilitiesList().contains("notification-recovery"),
                    "WELCOME advertises the recovery capability");

            final String id = "it-" + UUID.randomUUID();
            gateway.raise(new NotificationEvent(id, Severity.WARNING, "IT title", "IT body", "it.evt",
                    Audience.all(), List.of(), 123_456L, metadata.activeAppId()));

            final SwpFrame live = await(client, MsgType.MSG_TYPE_NOTIFICATION, 5_000);
            assertNotNull(live, "no live NOTIFICATION");
            assertEquals(id, ((Notification) live.payload()).getId());

            send(session, new SwpFrame(2, MsgType.MSG_TYPE_NOTIFICATIONS_GET, 0, 77,
                    NotificationsGet.newBuilder().setLimit(50).build()));
            final SwpFrame reply = await(client, MsgType.MSG_TYPE_NOTIFICATIONS, 5_000);
            assertNotNull(reply, "no NOTIFICATIONS reply");
            assertEquals(77, reply.correlation(), "reply echoes the request correlation");
            final Notifications notifications = (Notifications) reply.payload();
            assertTrue(notifications.getNotificationsList().stream()
                            .anyMatch(n -> n.getId().equals(id) && n.getTitle().equals("IT title")
                                    && n.getSeverity().name().equals("SEVERITY_WARNING")),
                    "history returned the raised notification");
        } finally {
            session.close();
        }
    }
}
