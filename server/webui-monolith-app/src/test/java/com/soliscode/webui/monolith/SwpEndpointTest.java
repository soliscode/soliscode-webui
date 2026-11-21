/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.CloseReason;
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
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Ping;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpEndpointTest {

    @LocalServerPort
    private int port;

    private final SwpCodec codec = new SwpCodec();

    /** One test client: collects decoded inbound frames and signals on close. */
    private final class Client extends Endpoint {
        private final BlockingQueue<SwpFrame> inbox = new LinkedBlockingQueue<>();
        private final CountDownLatch closed = new CountDownLatch(1);

        @Override
        public void onOpen(final Session session, final EndpointConfig config) {
            session.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) buf -> {
                final byte[] bytes = new byte[buf.remaining()];
                buf.get(bytes);
                inbox.add(codec.decodeProto(bytes));
            });
        }

        @Override
        public void onClose(final Session session, final CloseReason reason) {
            closed.countDown();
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

    @Test
    void helloIsAnsweredWithWelcomeAndPingWithPong() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            final SwpFrame welcome = client.inbox.poll(5, TimeUnit.SECONDS);
            assertNotNull(welcome, "no WELCOME received");
            assertEquals(MsgType.MSG_TYPE_WELCOME, welcome.type());

            // A duplicate HELLO after the handshake is ignored (no second WELCOME).
            send(session, SwpFrame.of(2, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));

            send(session, SwpFrame.of(3, MsgType.MSG_TYPE_PING, Ping.newBuilder().setTs(42L).build()));
            final SwpFrame pong = client.inbox.poll(5, TimeUnit.SECONDS);
            assertNotNull(pong, "no PONG received");
            assertEquals(MsgType.MSG_TYPE_PONG, pong.type());
            assertTrue(welcome.seq() < pong.seq(), "server seq must advance across frames");
        } finally {
            session.close();
        }
    }

    @Test
    void frameBeforeHelloClosesTheConnection() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            // PING before the HELLO handshake is a protocol violation ⇒ server closes.
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_PING, Ping.newBuilder().setTs(1L).build()));
            assertTrue(client.closed.await(5, TimeUnit.SECONDS), "server should close on pre-HELLO frame");
        } finally {
            session.close();
        }
    }

    /**
     * The refusal's text prints the client's uint32 version fields as sent: a major of {@code 2^32-1}
     * arrives in Java as {@code -1}, and naming it as such would misreport what the client said (#319).
     */
    @Test
    void theUnsupportedVersionMessagePrintsTheClientsVersionUnsigned() {
        assertEquals("unsupported protocol version 4294967295.7: this server speaks protocol 1",
                SwpEndpoint.unsupportedVersionMessage(-1, 7));
        assertEquals("unsupported protocol version 2.0: this server speaks protocol 1",
                SwpEndpoint.unsupportedVersionMessage(2, 0));
    }
}
