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
import com.soliscode.webui.protocol.v1.Hello;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.ProtocolVersion;
import com.soliscode.webui.protocol.v1.SortDir;
import com.soliscode.webui.protocol.v1.SortKey;
import com.soliscode.webui.protocol.v1.Subscribe;
import com.soliscode.webui.protocol.v1.TableHealth;
import com.soliscode.webui.protocol.v1.Viewport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Source health reaches a CLIENT (doc 08 `TABLE_STATUS`).
 *
 * <p>This existed on paper and nowhere else. The frame is in the proto, registered in `SwpCodec`,
 * documented in doc 08 as driving "panel staleness UX", decoded and routed by the client, and
 * exercised by a client test against synthetic frames — and no server code ever sent one. The adapter
 * published health onto the transport and the UI server's feed logged it and stopped. A failing source
 * was indistinguishable from a healthy one in every panel.
 *
 * <p>So what is asserted here is deliberately the least interesting thing: that a frame ARRIVES. The
 * halves either side of the gap were already built and tested; the sender is what was missing.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpTableStatusIntegrationTest {

    private static final int SUB_ID = 31;
    private static final int OTHER_SUB = 32;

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

    private SwpFrame await(final Client client, final MsgType type, final int subId, final long ms)
            throws InterruptedException {
        final long deadline = System.nanoTime() + ms * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            final SwpFrame frame = client.inbox.poll(Math.max(1, remaining), TimeUnit.MILLISECONDS);
            if (frame != null && frame.type() == type && frame.subId() == subId) {
                return frame;
            }
        }
        return null;
    }

    private void subscribe(final Session session, final int subId, final String tableRef)
            throws Exception {
        send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0,
                Subscribe.newBuilder().setTableRef(tableRef)
                        .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                        .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                        .setCadenceMs(100).build()));
    }

    /**
     * A status change reaches the subscription that is reading the table.
     *
     * <p>Addressed to the SUB, not the session: the frame rides a `sub_id` so a client routes it to
     * the panel that owns that subscription, which is what lets one panel show staleness while
     * another shows none.
     */
    @Test
    void sourceHealthReachesASubscriptionOnThatTable() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(18)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribe(session, SUB_ID, MarketDataBackend.TABLE_REF);
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, SUB_ID, 10_000), "no SUBSCRIBED");

            SessionManager.instance().publishTableStatus(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.stale("the source is lagging"));

            final SwpFrame status = await(client, MsgType.MSG_TYPE_TABLE_STATUS, SUB_ID, 10_000);
            assertNotNull(status, "no TABLE_STATUS — the sender is missing again");
            final com.soliscode.webui.protocol.v1.TableStatus payload =
                    (com.soliscode.webui.protocol.v1.TableStatus) status.payload();
            assertEquals(TableHealth.TABLE_HEALTH_STALE, payload.getHealth());
            assertEquals("the source is lagging", payload.getDetail(), "the reason travels with it");
        } finally {
            session.close();
        }
    }

    /**
     * ...and a subscription on a DIFFERENT table is told nothing.
     *
     * <p>The half that keeps the routing honest: a broadcast to every session would pass the test
     * above just as well, and would put a staleness banner on a panel whose source is fine.
     */
    @Test
    void aSubscriptionOnAnotherTableIsNotTold() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(18)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribe(session, OTHER_SUB, MarketDataBackend.TABLE_REF);
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, OTHER_SUB, 10_000));

            SessionManager.instance().publishTableStatus("some.other.table",
                    com.soliscode.webui.transport.spi.TableStatus.error("unrelated"));

            assertNull(await(client, MsgType.MSG_TYPE_TABLE_STATUS, OTHER_SUB, 1_000),
                    "a subscription on another table must not be told about this one");
        } finally {
            session.close();
        }
    }
}
