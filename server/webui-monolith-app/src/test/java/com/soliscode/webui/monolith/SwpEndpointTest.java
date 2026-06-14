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

import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.v1.Hello;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.Ping;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SwpEndpointTest {

    @LocalServerPort
    private int port;

    private final SwpCodec codec = new SwpCodec();

    @Test
    void helloIsAnsweredWithWelcomeAndPingWithPong() throws Exception {
        final BlockingQueue<SwpFrame> inbox = new LinkedBlockingQueue<>();
        final WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        final Endpoint client = new Endpoint() {
            @Override
            public void onOpen(final Session session, final EndpointConfig config) {
                session.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) buf -> {
                    final byte[] bytes = new byte[buf.remaining()];
                    buf.get(bytes);
                    inbox.add(codec.decodeProto(bytes));
                });
            }
        };

        final Session session = container.connectToServer(
                client, ClientEndpointConfig.Builder.create().build(),
                URI.create("ws://localhost:" + port + "/swp"));
        try {
            session.getBasicRemote().sendBinary(ByteBuffer.wrap(codec.encodeProto(
                    SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev").build()))));
            final SwpFrame welcome = inbox.poll(5, TimeUnit.SECONDS);
            assertNotNull(welcome, "no WELCOME received");
            assertEquals(MsgType.MSG_TYPE_WELCOME, welcome.type());

            session.getBasicRemote().sendBinary(ByteBuffer.wrap(codec.encodeProto(
                    SwpFrame.of(2, MsgType.MSG_TYPE_PING, Ping.newBuilder().setTs(42L).build()))));
            final SwpFrame pong = inbox.poll(5, TimeUnit.SECONDS);
            assertNotNull(pong, "no PONG received");
            assertEquals(MsgType.MSG_TYPE_PONG, pong.type());
            assertTrue(welcome.seq() < pong.seq(), "server seq must advance across frames");
        } finally {
            session.close();
        }
    }
}
