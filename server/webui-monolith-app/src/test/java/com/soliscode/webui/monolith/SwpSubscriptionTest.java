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
import com.soliscode.webui.protocol.v1.Delta;
import com.soliscode.webui.protocol.v1.Hello;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.ProtocolVersion;
import com.soliscode.webui.protocol.v1.Row;
import com.soliscode.webui.protocol.v1.SortDir;
import com.soliscode.webui.protocol.v1.SortKey;
import com.soliscode.webui.protocol.v1.Subscribe;
import com.soliscode.webui.protocol.v1.SubscribeReject;
import com.soliscode.webui.protocol.v1.SubscribeRejectCode;
import com.soliscode.webui.protocol.v1.SubscribeUpdate;
import com.soliscode.webui.protocol.v1.Subscribed;
import com.soliscode.webui.protocol.v1.Unsubscribe;
import com.soliscode.webui.protocol.v1.Viewport;
import com.soliscode.webui.protocol.v1.ViewportUpdate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end M1 slice: subscribe to the simulator-fed table and receive SUBSCRIBED + DELTAs. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpSubscriptionTest {

    private static final int SUB_ID = 7;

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

    /** Polls for the next frame of a given type and subId, or null on timeout. */
    private SwpFrame await(final Client client, final MsgType type, final int subId,
            final long timeoutMs) throws InterruptedException {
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

    @Test
    void subscribeReceivesSchemaThenStreamingDeltas() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");

            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, SUB_ID, 0,
                    Subscribe.newBuilder()
                            .setTableRef(MarketDataBackend.TABLE_REF)
                            .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                            .setCadenceMs(100)
                            .build()));

            final SwpFrame subscribed = await(client, MsgType.MSG_TYPE_SUBSCRIBED, SUB_ID, 5_000);
            assertNotNull(subscribed, "no SUBSCRIBED");
            assertEquals(5, ((Subscribed) subscribed.payload()).getSchemaCount(), "prices schema");

            // The initial viewport arrives as the first DELTA's upserts (full rows).
            final Row seedRow = awaitUpsertRow(client, 5_000);
            assertNotNull(seedRow, "no DELTA upsert with the seed rows");
            assertTrue(seedRow.containsFields("symbol"), "row carries symbol");
            assertTrue(seedRow.containsFields("price"), "row carries price");
            assertTrue(seedRow.getFieldsOrThrow("price").hasDecimalValue(), "price is a decimal");

            // Ongoing simulator ticks produce further conflated DELTAs.
            assertNotNull(await(client, MsgType.MSG_TYPE_DELTA, SUB_ID, 5_000), "no streaming DELTA");

            send(session, new SwpFrame(3, MsgType.MSG_TYPE_UNSUBSCRIBE, SUB_ID, 0,
                    Unsubscribe.getDefaultInstance()));
        } finally {
            session.close();
        }
    }

    @Test
    void rejectsUnknownTableAndHandlesViewportSortAndUnsubscribe() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                    Hello.newBuilder().setToken("dev")
                            .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 5_000), "no WELCOME");

            // Unknown table is rejected.
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, 8, 0,
                    Subscribe.newBuilder().setTableRef("does-not-exist").build()));
            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 8, 5_000);
            assertNotNull(reject, "no SUBSCRIBE_REJECT");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNKNOWN_TABLE,
                    ((SubscribeReject) reject.payload()).getCode());

            // A valid subscription, then scroll the viewport, re-sort, and unsubscribe.
            send(session, new SwpFrame(3, MsgType.MSG_TYPE_SUBSCRIBE, 9, 0,
                    Subscribe.newBuilder()
                            .setTableRef(MarketDataBackend.TABLE_REF)
                            .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_ASC))
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(4))
                            .build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, 9, 5_000), "no SUBSCRIBED");
            assertNotNull(await(client, MsgType.MSG_TYPE_DELTA, 9, 5_000), "no initial DELTA");

            send(session, new SwpFrame(4, MsgType.MSG_TYPE_VIEWPORT, 9, 0, ViewportUpdate.newBuilder()
                    .setViewport(Viewport.newBuilder().setFirst(5).setLast(9)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_DELTA, 9, 5_000), "no DELTA after scroll");

            send(session, new SwpFrame(5, MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, 9, 0,
                    SubscribeUpdate.newBuilder()
                            .addSort(SortKey.newBuilder().setColumn("symbol").setDir(SortDir.SORT_DIR_DESC))
                            .build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_DELTA, 9, 5_000), "no DELTA after re-sort");

            send(session, new SwpFrame(6, MsgType.MSG_TYPE_UNSUBSCRIBE, 9, 0,
                    Unsubscribe.getDefaultInstance()));
        } finally {
            session.close();
        }
    }

    /** Awaits the first DELTA carrying at least one upsert and returns that row. */
    private Row awaitUpsertRow(final Client client, final long timeoutMs) throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final SwpFrame frame = await(client, MsgType.MSG_TYPE_DELTA, SUB_ID,
                    (deadline - System.nanoTime()) / 1_000_000L);
            if (frame != null && ((Delta) frame.payload()).getUpsertsCount() > 0) {
                return ((Delta) frame.payload()).getUpserts(0);
            }
        }
        return null;
    }
}
