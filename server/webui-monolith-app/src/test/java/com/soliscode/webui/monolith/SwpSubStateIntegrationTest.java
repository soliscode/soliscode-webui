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

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.v1.FieldValue;
import com.soliscode.webui.protocol.v1.Hello;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.ProtocolVersion;
import com.soliscode.webui.protocol.v1.SortDir;
import com.soliscode.webui.protocol.v1.SortKey;
import com.soliscode.webui.protocol.v1.SubState;
import com.soliscode.webui.protocol.v1.Subscribe;
import com.soliscode.webui.protocol.v1.Viewport;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * A subscription's own data state reaches a CLIENT (`SUB_STATE`, ADR-0035 §4).
 *
 * <p>Run against the demo-system profile because that is where the only PULL table lives, and a pull
 * table is the only thing this frame is about: a push stream has no refresh to be in the middle of
 * and no truncation to report. The whole server chain is exercised — the scope's materialisation
 * records the state, the host answers a read for it, the session finds the subscriptions on that
 * scope and sends.
 *
 * <p>What is asserted is deliberately the least interesting thing: that a frame ARRIVES, and that a
 * subscription on a table with no materialisation gets none. Slice 4b's whole finding was that a
 * signal with a decoder, a codec entry and a document can have no sender at all.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"dev", "demo-system"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpSubStateIntegrationTest {

    private static final int SUB_ID = 41;
    private static final int PUSH_SUB = 42;

    @LocalServerPort
    private int port;

    private final SwpCodec codec = new SwpCodec();

    private final class Client extends Endpoint {
        private final BlockingQueue<SwpFrame> inbox = new LinkedBlockingQueue<>();

        @Override
        public void onOpen(final Session session, final EndpointConfig config) {
            session.setMaxBinaryMessageBufferSize(1_048_576);
            session.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) buf -> {
                final byte[] bytes = new byte[buf.remaining()];
                buf.get(bytes);
                inbox.add(codec.decodeProto(bytes));
            });
        }
    }

    private Session connect(final Client client) throws Exception {
        return ContainerProvider.getWebSocketContainer().connectToServer(client,
                ClientEndpointConfig.Builder.create().build(),
                URI.create("ws://localhost:" + port + "/swp"));
    }

    private void send(final Session session, final SwpFrame frame) throws Exception {
        session.getBasicRemote().sendBinary(ByteBuffer.wrap(codec.encodeProto(frame)));
    }

    private SwpFrame await(final Client client, final MsgType type, final int subId,
            final long timeoutMs) throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final SwpFrame frame = client.inbox.poll(
                    Math.max(1, (deadline - System.nanoTime()) / 1_000_000L), TimeUnit.MILLISECONDS);
            if (frame != null && frame.type() == type && frame.subId() == subId) {
                return frame;
            }
        }
        return null;
    }

    @Test
    void aPullTablesSubscriptionIsToldItsDataState() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(19)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");

            // This JVM's own threads: a scope that certainly exists, so the materialisation runs.
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, SUB_ID, 0,
                    Subscribe.newBuilder().setTableRef("threads")
                            .putParams("pid", FieldValue.newBuilder()
                                    .setInt64Value(ProcessHandle.current().pid()).build())
                            .addSort(SortKey.newBuilder().setColumn("tid").setDir(SortDir.SORT_DIR_ASC))
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                            .setCadenceMs(100).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, SUB_ID, 15_000), "no SUBSCRIBED");

            final SwpFrame state = await(client, MsgType.MSG_TYPE_SUB_STATE, SUB_ID, 15_000);
            assertNotNull(state, "a pull table's subscription was never told its data state");
            // Whatever it says, it must be a claim about THIS scope's materialisation rather than a
            // default: an unmaterialised scope sends nothing at all (see the push case below).
            final SubState payload = (SubState) state.payload();
            assertFalse(payload.getIncomplete(),
                    "this scope was not truncated, so nothing should say it was");
        } finally {
            session.close();
        }
    }

    @Test
    void aPushTablesSubscriptionIsToldNothing() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(19)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, PUSH_SUB, 0,
                    Subscribe.newBuilder().setTableRef("processes")
                            .addSort(SortKey.newBuilder().setColumn("pid").setDir(SortDir.SORT_DIR_ASC))
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                            .setCadenceMs(100).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, PUSH_SUB, 15_000), "no SUBSCRIBED");

            // A push stream is always live: it has no refresh to be in the middle of and no
            // truncation to report. Sending it {false,false} would invite a reader to render "not
            // refreshing" as a fact about a table that will never refresh.
            assertNull(await(client, MsgType.MSG_TYPE_SUB_STATE, PUSH_SUB, 2_000),
                    "a push table's subscription must not be told a data state");
        } finally {
            session.close();
        }
    }
}
