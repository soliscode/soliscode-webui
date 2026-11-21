/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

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

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;
import com.soliscode.webui.protocol.generated.v1.Resume;
import com.soliscode.webui.protocol.generated.v1.SortDir;
import com.soliscode.webui.protocol.generated.v1.SortKey;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.TableHealth;
import com.soliscode.webui.protocol.generated.v1.Viewport;
import com.soliscode.webui.protocol.generated.v1.Welcome;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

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

    /**
     * Await a TABLE_STATUS carrying {@code health}, skipping any others.
     *
     * <p>A subscription is told the CURRENT status as soon as it is confirmed, so the first frame is
     * usually the source's real health (LIVE in a working test app) rather than whatever this test is
     * about. Waiting for the health under test is the difference between asserting the transition and
     * asserting the greeting.
     */
    private com.soliscode.webui.protocol.generated.v1.TableStatus awaitHealth(final Client client,
            final int subId, final TableHealth health, final long ms) throws InterruptedException {
        final long deadline = System.nanoTime() + ms * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            final SwpFrame frame = await(client, MsgType.MSG_TYPE_TABLE_STATUS, subId,
                    Math.max(1, remaining));
            if (frame == null) {
                return null;
            }
            final com.soliscode.webui.protocol.generated.v1.TableStatus payload =
                    (com.soliscode.webui.protocol.generated.v1.TableStatus) frame.payload();
            if (payload.getHealth() == health) {
                return payload;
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

            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.stale("the source is lagging"));

            final com.soliscode.webui.protocol.generated.v1.TableStatus payload =
                    awaitHealth(client, SUB_ID, TableHealth.TABLE_HEALTH_STALE, 10_000);
            assertNotNull(payload, "no STALE TABLE_STATUS — the sender is missing again");
            // The DETAIL does not travel. It is operator-facing, written by plugin code, and routinely
            // carries a JDBC URL, an exception message, a host or a path — and this frame goes to
            // every entitled client. The state is what a panel renders; the reason stays in the log.
            assertEquals("", payload.getDetail(), "a source's health detail must not reach a client");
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
            // Drain the greeting — the current status of the table this subscription IS on.
            await(client, MsgType.MSG_TYPE_TABLE_STATUS, OTHER_SUB, 5_000);

            // A real, served table — not a name nothing feeds. Publishing to a table with no feed
            // would assert nothing: the frame this test forbids could not have been produced anyway.
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.BLOTTER_TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.error("unrelated"));
            // ...followed by a status this subscription MUST be told, on its own table. Waiting out a
            // window and calling the silence proof would pass just as well against a fan-out that is
            // merely slow; the terminator makes it an ordering claim instead — if the unrelated ERROR
            // were broadcast, it would be the frame that arrives first.
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.stale("its own table"));

            final SwpFrame next = await(client, MsgType.MSG_TYPE_TABLE_STATUS, OTHER_SUB, 10_000);
            assertNotNull(next, "the subscription's own table's status must still arrive");
            assertEquals(TableHealth.TABLE_HEALTH_STALE,
                    ((com.soliscode.webui.protocol.generated.v1.TableStatus) next.payload()).getHealth(),
                    "a subscription on another table must not be told about this one");
        } finally {
            session.close();
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.live());
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.BLOTTER_TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.live());
        }
    }

    /**
     * A subscription opened AFTER a status change is told the current state.
     *
     * <p>Only transitions were forwarded, so a client that subscribed to an already-failing source
     * believed it was live forever: there was no further change to report, and nothing had ever told
     * it the state. A status is a fact about now, not an event stream.
     */
    @Test
    void aNewSubscriptionLearnsTheCurrentStatus() throws Exception {
        MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                com.soliscode.webui.transport.spi.TableStatus.error("down before anyone looked"));
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(18)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribe(session, 33, MarketDataBackend.TABLE_REF);
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, 33, 10_000));

            final SwpFrame status = await(client, MsgType.MSG_TYPE_TABLE_STATUS, 33, 10_000);
            assertNotNull(status, "a new subscription must be told the state, not just future changes");
            assertEquals(TableHealth.TABLE_HEALTH_ERROR,
                    ((com.soliscode.webui.protocol.generated.v1.TableStatus) status.payload()).getHealth());
        } finally {
            session.close();
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.live());
        }
    }

    /**
     * A session that RESUMES is told the health as it is NOW, not as it was when it went away.
     *
     * <p>A detached session is skipped, because a status is a fact about the present and buffering one
     * would deliver a claim that has since expired. That alone leaves the other half open: a source
     * that recovers (or fails) during the disconnect has no transition left to report by the time the
     * client is back, so the client keeps rendering the last thing it heard — indefinitely, since
     * nothing further will change. Here the source goes STALE, the client acknowledges that, drops
     * its socket, the source recovers while it is gone, and the resumed session must hear LIVE.
     */
    @Test
    void aResumedSessionIsToldTheHealthAsItIsNow() throws Exception {
        final int sub = 34;
        final ResumeTestClient first = ResumeTestClient.connect(port);
        try {
            first.hello(null);
            final SwpFrame welcome = first.await(MsgType.MSG_TYPE_WELCOME, 10_000);
            assertNotNull(welcome, "no WELCOME");
            final String token = ((Welcome) welcome.payload()).getResumeToken();
            first.subscribe(sub);
            assertNotNull(first.await(MsgType.MSG_TYPE_SUBSCRIBED, 10_000), "no SUBSCRIBED");

            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.stale("lagging"));
            assertNotNull(awaitHealth(first, TableHealth.TABLE_HEALTH_STALE, 10_000),
                    "the live session was never told it went stale");
            final long lastSeq = first.maxSeq(sub);

            first.close();
            assertTrue(first.closed.await(5, TimeUnit.SECONDS), "socket did not close");
            // ...and wait for the SERVER to see it. The client's own close latch says only that the
            // close frame arrived here; publishing before the server has detached would buffer the
            // recovery like any other frame, and the replay would then deliver it — which is exactly
            // how the first version of this test passed with the fix removed.
            awaitDetached(token);

            // The source recovers while nobody is listening. Nothing is sent (and nothing buffered):
            // this is the transition the resuming client can never be told about by fan-out alone.
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.live());

            final ResumeTestClient second = ResumeTestClient.connect(port);
            try {
                second.hello(Resume.newBuilder().setSessionToken(token)
                        .putAllLastSeq(Map.of(sub, lastSeq)).build());
                assertNotNull(second.await(MsgType.MSG_TYPE_RESUMED, 10_000), "no RESUMED");
                assertNotNull(awaitHealth(second, TableHealth.TABLE_HEALTH_LIVE, 10_000),
                        "a resumed session was left believing the status it had when it disconnected");
            } finally {
                second.close();
            }
        } finally {
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.live());
        }
    }

    /**
     * A status is never REPLAYED: the resume buffer does not retain one.
     *
     * <p>Skipping detached sessions narrows the window; it does not close it, because a socket can go
     * away between the check and the write and an ordinary send would leave the frame buffered. What
     * comes back on reconnect would then be a claim that was true when it was made — here, STALE for
     * a source that has since recovered — arriving before the re-assert corrects it. So the frame is
     * sent unretained: it consumes no seq and leaves no entry unless a socket is actually bound.
     *
     * <p>The client resumes from a seq captured BEFORE the STALE arrived, so a retained frame would
     * be inside the replay window. The assertion is on the FIRST status after RESUMED, which is what
     * a panel would render: with the fix it is the current LIVE, and nothing stale is shown at all.
     */
    @Test
    void aStatusIsNotRetainedForReplay() throws Exception {
        final int sub = 37;
        final ResumeTestClient first = ResumeTestClient.connect(port);
        try {
            first.hello(null);
            final SwpFrame welcome = first.await(MsgType.MSG_TYPE_WELCOME, 10_000);
            assertNotNull(welcome, "no WELCOME");
            final String token = ((Welcome) welcome.payload()).getResumeToken();
            first.subscribe(sub);
            assertNotNull(first.await(MsgType.MSG_TYPE_SUBSCRIBED, 10_000), "no SUBSCRIBED");
            // Drain the GREETING first, then ack. Acking straight after SUBSCRIBED leaves the
            // greeting itself inside the replay window, and a replayed greeting would be the first
            // status a resumed client sees — which is the assertion below, satisfied by the wrong
            // frame. (That is not hypothetical: this test passed against the retaining mutant until
            // the greeting was drained out of the window.)
            assertNotNull(first.await(MsgType.MSG_TYPE_TABLE_STATUS, 10_000), "no greeting");
            final long lastSeq = first.maxSeq(sub);

            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.stale("lagging"));
            assertNotNull(awaitHealth(first, TableHealth.TABLE_HEALTH_STALE, 10_000),
                    "the live session was never told it went stale");

            first.close();
            assertTrue(first.closed.await(5, TimeUnit.SECONDS), "socket did not close");
            awaitDetached(token);
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.live());

            final ResumeTestClient second = ResumeTestClient.connect(port);
            try {
                second.hello(Resume.newBuilder().setSessionToken(token)
                        .putAllLastSeq(Map.of(sub, lastSeq)).build());
                assertNotNull(second.await(MsgType.MSG_TYPE_RESUMED, 10_000), "no RESUMED");
                final SwpFrame status = second.await(MsgType.MSG_TYPE_TABLE_STATUS, 10_000);
                assertNotNull(status, "the resumed session was told no health at all");
                assertEquals(TableHealth.TABLE_HEALTH_LIVE,
                        ((com.soliscode.webui.protocol.generated.v1.TableStatus) status.payload()).getHealth(),
                        "a stale status was replayed from the resume buffer");
            } finally {
                second.close();
            }
        } finally {
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.live());
        }
    }

    /** Polls for a TABLE_STATUS carrying {@code health} (others — e.g. the greeting — are skipped). */
    private static SwpFrame awaitHealth(final ResumeTestClient client, final TableHealth health,
            final long timeoutMs) throws Exception {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final long left = Math.max(1, (deadline - System.nanoTime()) / 1_000_000L);
            final SwpFrame frame = client.await(MsgType.MSG_TYPE_TABLE_STATUS, left);
            if (frame == null) {
                return null;
            }
            if (((com.soliscode.webui.protocol.generated.v1.TableStatus) frame.payload()).getHealth() == health) {
                return frame;
            }
        }
        return null;
    }

    /**
     * A source repeating the state it is already in costs no frames.
     *
     * <p>Health is reported on the source's cadence, not on transitions — a failing poller republishes
     * ERROR every tick — and one fan-out is {@code sessions x subscriptions} frames. The state is the
     * whole payload a client sees, so a repeat carries nothing it does not already hold.
     */
    @Test
    void aRepeatedStateIsNotFannedOutAgain() throws Exception {
        // A KNOWN status before subscribing, and the greeting it produces WAITED FOR, before anything is
        // published (#265). The SUBSCRIBED echo goes out before the subscription is registered and
        // greeted (one `subsLock` block), and the greeting reads the status when it is written. So a
        // client can see the echo and publish ERROR before the greeting reads: the greeting carries
        // ERROR, and the fan-out task that publish queued gets `subsLock` after the block, finds the
        // sub, and sends ERROR again — the second ERROR was taken below as "the next transition".
        // Pure timing: a warm JVM hit it, a cold single run rarely did, and a 300 ms pause before the
        // greeting made the class fail every time. Both frames are right; the client holds the latest.
        MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                com.soliscode.webui.transport.spi.TableStatus.live());
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(18)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribe(session, 35, MarketDataBackend.TABLE_REF);
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, 35, 10_000), "no SUBSCRIBED");
            // The FIRST status frame, not merely a LIVE one: if the greeting ever stops being first, this
            // fails here, naming the premise, rather than ten seconds later with a misleading message.
            final SwpFrame greeting = await(client, MsgType.MSG_TYPE_TABLE_STATUS, 35, 10_000);
            assertNotNull(greeting, "the greeting must have arrived before anything is published");
            assertEquals(TableHealth.TABLE_HEALTH_LIVE,
                    ((com.soliscode.webui.protocol.generated.v1.TableStatus) greeting.payload()).getHealth(),
                    "the greeting carries the status seeded before subscribing");

            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.error("poll failed"));
            assertNotNull(awaitHealth(client, 35, TableHealth.TABLE_HEALTH_ERROR, 10_000),
                    "the first report must reach the client");

            // The same state again, with a different reason — the detail never travelled anyway.
            final long before = MarketDataBackend.instance().statusFanOutsForTest();
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.error("poll failed again"));
            // Asserted at the DECISION, not on the wire. Neither shape works from out here: waiting
            // out a window and declaring silence passes against a fan-out that is merely slow, and a
            // terminator does not help either, because an unsuppressed task reads the current status
            // when IT sends — so it can carry the very value the terminator is waiting for and be
            // indistinguishable from it. The count is settled synchronously by the publish above.
            assertEquals(before, MarketDataBackend.instance().statusFanOutsForTest(),
                    "a repeat of the state the client already holds must not be fanned out");

            // ...and the next real transition still is, on the wire, where it matters.
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.stale("recovering"));
            final SwpFrame next = await(client, MsgType.MSG_TYPE_TABLE_STATUS, 35, 10_000);
            assertNotNull(next, "the state change after the repeat must still be sent");
            assertEquals(TableHealth.TABLE_HEALTH_STALE,
                    ((com.soliscode.webui.protocol.generated.v1.TableStatus) next.payload()).getHealth(),
                    "the transition after a suppressed repeat must reach the client");
        } finally {
            session.close();
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.live());
        }
    }

    /**
     * A sub id RE-SUBSCRIBED to another table is greeted with THAT table's health.
     *
     * <p>A sub id is not a constant: a client can point a live one at a different table without an
     * UNSUBSCRIBE, and from that moment every frame on it is about the new table. The binding is
     * therefore rebound under the same lock the status fan-out reads it through, so a task that
     * resolved the old table cannot deliver on the sub id after it has moved. The interleaving itself
     * is not reproducible from out here; what this pins is the contract either side of it — the
     * greeting a re-subscribe gets is the NEW table's, which is also what makes a mis-routed frame
     * self-correcting rather than permanent.
     */
    @Test
    void aReSubscribedSubIdIsGreetedWithItsNewTablesHealth() throws Exception {
        MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                com.soliscode.webui.transport.spi.TableStatus.stale("prices lagging"));
        MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.BLOTTER_TABLE_REF,
                com.soliscode.webui.transport.spi.TableStatus.error("blotter down"));
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(18)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribe(session, 36, MarketDataBackend.TABLE_REF);
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, 36, 10_000), "no SUBSCRIBED");
            assertNotNull(awaitHealth(client, 36, TableHealth.TABLE_HEALTH_STALE, 10_000),
                    "the first subscription was not greeted with its table's health");

            // The SAME sub id, now reading a different table — no UNSUBSCRIBE in between.
            subscribe(session, 36, MarketDataBackend.BLOTTER_TABLE_REF);
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, 36, 10_000), "no second SUBSCRIBED");

            assertNotNull(awaitHealth(client, 36, TableHealth.TABLE_HEALTH_ERROR, 10_000),
                    "a re-subscribed sub id must be greeted with the health of the table it now reads");

            // ...and the OLD table's health no longer reaches this sub id. The greeting on its own
            // would pass with the binding never rebound — it is handed the table just subscribed, not
            // the map — so this is the half that reads the binding: a later `prices` transition is
            // not delivered here, and the `blotter` transition after it still is, which makes the
            // absence an ordering claim rather than a wait.
            //
            // What this does NOT cover is the WINDOW between the teardown and the rebind, where the
            // old binding used to survive: closing that needs the fan-out to land between two
            // statements of one method, which no socket test can arrange. The binding is cleared
            // under the same lock the fan-out reads it through; this pins the contract either side.
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.live());
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.BLOTTER_TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.stale("blotter lagging"));

            final SwpFrame next = await(client, MsgType.MSG_TYPE_TABLE_STATUS, 36, 10_000);
            assertNotNull(next, "the new table's later transition must still arrive");
            assertEquals(TableHealth.TABLE_HEALTH_STALE,
                    ((com.soliscode.webui.protocol.generated.v1.TableStatus) next.payload()).getHealth(),
                    "the OLD table's health reached a sub id that has moved to another table");
        } finally {
            session.close();
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.live());
            MarketDataBackend.instance().publishStatusForTest(MarketDataBackend.BLOTTER_TABLE_REF,
                    com.soliscode.webui.transport.spi.TableStatus.live());
        }
    }

    /** Polls until the server has observed the socket go away (the client's close latch does not say so). */
    private static void awaitDetached(final String token) {
        final long deadline = System.nanoTime() + 10_000_000_000L;
        while (System.nanoTime() < deadline) {
            final boolean attached = SessionManager.instance().liveSessions().stream()
                    .anyMatch(session -> token.equals(session.resumeToken()) && session.attached());
            if (!attached) {
                return;
            }
            LockSupport.parkNanos(10_000_000L);
        }
        fail("the server never saw the socket detach");
    }

    /**
     * What a subscription READS: a source table reads its own scope; a table the backend neither serves
     * nor has a contract for reads nothing.
     */
    @Test
    void aSourceTableReadsItsOwnScopeAndAnUnknownTableNothing() {
        final MarketDataBackend backend = MarketDataBackend.instance();
        final TableScope prices = new TableScope(MarketDataBackend.TABLE_REF, FieldMap.empty());
        assertEquals(new VirtualScopeContract.Reads(Set.of(prices), Set.of()),
                backend.readsOf(MarketDataBackend.TABLE_REF, prices));
        assertNull(backend.readsOf("no-such-table", new TableScope("no-such-table", FieldMap.empty())));
    }
}
