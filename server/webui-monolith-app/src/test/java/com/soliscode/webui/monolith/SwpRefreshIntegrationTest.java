/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.Delta;
import com.soliscode.webui.protocol.generated.v1.FieldValue;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;
import com.soliscode.webui.protocol.generated.v1.Refresh;
import com.soliscode.webui.protocol.generated.v1.RefreshOutcome;
import com.soliscode.webui.protocol.generated.v1.Refreshed;
import com.soliscode.webui.protocol.generated.v1.SortDir;
import com.soliscode.webui.protocol.generated.v1.SortKey;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.Viewport;
import com.soliscode.webui.protocol.generated.v1.Welcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A user's refresh reaches the SOURCE and comes back with a terminal answer (ADR-0035 slice 4d).
 *
 * <p>Every case here is an ANSWER, because the design is shaped around one failure: a control left
 * pending because nothing came back. So what is asserted is not only that a read happens, but that a
 * refusal is delivered as loudly as a success — the push table, the sub id that is not a
 * subscription, and the second press inside the scope's floor.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpRefreshIntegrationTest {

    private static final int CUT_SUB = 61;
    private static final int PUSH_SUB = 62;
    private static final int NO_SUCH_SUB = 63;
    private static final int BURST_SUB = 70;

    @LocalServerPort
    private int port;

    private final SwpCodec codec = new SwpCodec();

    /** Same fixture as the SUB_STATE test: a pull table, from a plugin preloaded for tests. */
    @DynamicPropertySource
    static void bundleAPullTable(final DynamicPropertyRegistry registry) throws Exception {
        MarketDataBackend.registerPluginForTest(new DiscoveredPlugin(
                new TruncatingPullPlugin().descriptor(), TruncatingPullPlugin.class));
        final ObjectMapper mapper = new ObjectMapper();
        final JsonNode root;
        try (InputStream in = SwpRefreshIntegrationTest.class
                .getResourceAsStream("/metadata/dev-harness.json")) {
            root = mapper.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        // `mode`/`refreshMs` need 1.16; the dev-harness definition is 1.22 since #274, so it is not
        // re-versioned here (forcing 1.16 would lower it under the pack panel).
        final ObjectNode source = ((ArrayNode) root.path("dataSources")).addObject();
        source.put("id", TruncatingPullPlugin.SOURCE_ID);
        source.put("plugin", TruncatingPullPlugin.PLUGIN_ID);
        source.put("adapterGroup", "monolith");
        final ObjectNode table = ((ArrayNode) root.path("tables")).addObject();
        table.put("id", TruncatingPullPlugin.TABLE_ID);
        table.put("type", "source");
        table.put("source", TruncatingPullPlugin.SOURCE_ID);
        table.putArray("key").add("id");
        // A param, so each test works on its OWN scope: the floor is per scope, and three tests
        // sharing one would have the second refused by the first's rate limit rather than by
        // anything they are about.
        final ObjectNode param = table.putArray("params").addObject();
        param.put("id", "id");
        param.put("type", "string");
        table.putArray("columns").addObject().put("id", "id").put("type", "string");
        table.put("mode", "snapshot");
        // No cadence: this table re-reads only when asked, which is the case a refresh is FOR — and
        // the one a cadence would otherwise mask by supplying an answer the button did not cause.
        table.put("refreshMs", 0);
        final Path dir = Path.of(SwpRefreshIntegrationTest.class.getResource("/").toURI())
                .resolve("metadata");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("refresh.json"), mapper.writeValueAsString(root),
                StandardCharsets.UTF_8);
        registry.add("webui.metadata.bundled", () -> "/metadata/refresh.json");
    }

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

    private Session hello(final Client client) throws Exception {
        final Session session = connect(client);
        send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(20)).build()));
        final SwpFrame welcome = await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000);
        assertNotNull(welcome, "no WELCOME");
        assertTrue(((Welcome) welcome.payload()).getCapabilitiesList().contains("refresh"),
                "a client offers the control only where the frame will be answered");
        return session;
    }

    private void subscribe(final Session session, final int subId, final String tableRef,
            final String sortColumn) throws Exception {
        subscribe(session, subId, tableRef, sortColumn, null);
    }

    private void subscribe(final Session session, final int subId, final String tableRef,
            final String sortColumn, final String scope) throws Exception {
        final Subscribe.Builder sub = Subscribe.newBuilder().setTableRef(tableRef)
                .addSort(SortKey.newBuilder().setColumn(sortColumn).setDir(SortDir.SORT_DIR_ASC))
                .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                .setCadenceMs(100);
        if (scope != null) {
            sub.putParams("id", FieldValue.newBuilder().setStringValue(scope).build());
        }
        send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0, sub.build()));
    }

    /**
     * Wait for this subscription's scope to have been READ — its rows arriving is the proof.
     *
     * <p>A materialisation opens a demand-linger after SUBSCRIBED, and a refresh in that window
     * answers NOT_READY (a real answer: the data is on its way). Waiting by REFRESHING until it says
     * otherwise would spend the very read the test is about to measure — which is exactly how the
     * first version of this test passed against a server that never asked the source at all.
     */
    private void awaitFirstRows(final Client client, final int subId) throws Exception {
        final long deadline = System.nanoTime() + 15_000_000_000L;
        while (System.nanoTime() < deadline) {
            final SwpFrame frame = await(client, MsgType.MSG_TYPE_DELTA, subId,
                    Math.max(1, (deadline - System.nanoTime()) / 1_000_000L));
            if (frame == null) {
                break;
            }
            // ROWS, not merely a delta: a subscription is flushed once at SUBSCRIBED with nothing in
            // it, and waiting on that would be waiting on the subscribe rather than on the read.
            if (((Delta) frame.payload()).getUpsertsCount() > 0) {
                return;
            }
        }
        throw new AssertionError("the scope's rows never reached this subscription");
    }

    private RefreshOutcome refresh(final Client client, final Session session, final int subId,
            final long correlation) throws Exception {
        send(session, new SwpFrame(9, MsgType.MSG_TYPE_REFRESH, subId, correlation,
                Refresh.newBuilder().build()));
        final SwpFrame reply = await(client, MsgType.MSG_TYPE_REFRESHED, subId, 15_000);
        assertNotNull(reply, "every refresh is answered — that is the whole point of the round trip");
        assertEquals(correlation, reply.correlation(), "the answer must carry its question's id");
        return ((Refreshed) reply.payload()).getOutcome();
    }

    /**
     * A scope whose entry EXISTS but whose first read has not landed is re-readable, not NOT_READY.
     *
     * <p>The rule slice 5c-i newly owns. NOT_READY is keyed on the scope state being EMPTY — no
     * materialisation at all — and that is deliberately NOT {@code !known()}: since 5c-i an open
     * scope reads UNREAD until something answers for it, and an open scope is exactly the one a
     * manual read should join rather than refuse. Before 5c-i the two spellings were identical, so
     * nothing distinguished them; this is the test that does.
     *
     * <p>Deterministic without a sleep: the first read is HELD, so under the correct rule no answer
     * can arrive at all until the test releases it, while the wrong rule refuses immediately.
     */
    @Test
    void aREADThatHasNotLandedYetIsNotTheSameAsNoMaterialisation() throws Exception {
        final CountDownLatch looking = new CountDownLatch(1);
        final Client client = new Client();
        final Session session = hello(client);
        try {
            TruncatingPullPlugin.hold = looking;
            final int before = TruncatingPullPlugin.ENTERED.getOrDefault("not-ready-pin", 0);
            subscribe(session, CUT_SUB, TruncatingPullPlugin.TABLE_ID, "id", "not-ready-pin");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, CUT_SUB, 15_000), "no SUBSCRIBED");
            assertTrue(awaitReadStarted("not-ready-pin", before),
                    "this scope's first read never started");

            // Asked while that read is still in flight. The scope is open and UNREAD.
            send(session, new SwpFrame(9, MsgType.MSG_TYPE_REFRESH, CUT_SUB, 31,
                    Refresh.newBuilder().build()));
            assertNull(await(client, MsgType.MSG_TYPE_REFRESHED, CUT_SUB, 2_000),
                    "an open scope's refresh must QUEUE behind the read in flight, not be refused as"
                            + " NOT_READY — that answer belongs to a scope with no materialisation");

            looking.countDown();
            final SwpFrame reply = await(client, MsgType.MSG_TYPE_REFRESHED, CUT_SUB, 15_000);
            assertNotNull(reply, "every refresh is answered");
            assertEquals(RefreshOutcome.REFRESH_OUTCOME_APPLIED,
                    ((Refreshed) reply.payload()).getOutcome());
        } finally {
            looking.countDown();
            session.close();
        }
    }

    /**
     * Wait until the source has ENTERED a read of {@code scope} that it had not entered before.
     *
     * <p>Per SCOPE, not the global count. `@DirtiesContext(BEFORE_CLASS)` does not close a class's
     * context when the class ends, so a sibling's cadence keeps ticking reads of ITS scope while
     * this class runs — a wait on the JVM-wide counter is satisfied by that foreign read in
     * milliseconds and the test then acts on a scope that has not opened yet.
     */
    private boolean awaitReadStarted(final String scope, final int before) {
        final long deadline = System.nanoTime() + 20_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (TruncatingPullPlugin.ENTERED.getOrDefault(scope, 0) > before) {
                return true;
            }
            LockSupport.parkNanos(10_000_000L);
        }
        return false;
    }

    /** Disarm the shared fixture, whatever the test did (see SwpSubStateIntegrationTest). */
    @AfterEach
    void disarmTheSharedFixture() {
        releaseAnyHeldRead();
    }

    /**
     * Disarm the shared fixture AND release whatever is already parked on it.
     *
     * <p>Nulling the field is only half of it, for the reason the MR review established: `snapshot`
     * captures the latch BEFORE it blocks, so clearing the static wakes nothing already waiting. A
     * failure between arming and the test's own countDown would otherwise leave a read parked for
     * its full timeout — with the scope's `running` flag set, so its cadence ticks skip — straight
     * into the next test, in a JVM these classes share.
     */
    private static void releaseAnyHeldRead() {
        final CountDownLatch armed = TruncatingPullPlugin.hold;
        TruncatingPullPlugin.hold = null;
        if (armed != null) {
            armed.countDown();
        }
    }


    @Test
    void aRefreshReadsTheSourceAgainAndSaysSo() throws Exception {
        final Client client = new Client();
        final Session session = hello(client);
        try {
            subscribe(session, CUT_SUB, TruncatingPullPlugin.TABLE_ID, "id", "read-again");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, CUT_SUB, 15_000), "no SUBSCRIBED");
            awaitFirstRows(client, CUT_SUB);
            final int before = TruncatingPullPlugin.SNAPSHOTS.get();

            assertEquals(RefreshOutcome.REFRESH_OUTCOME_APPLIED, refresh(client, session, CUT_SUB, 11));

            // The point of the verb: the SOURCE was read again. A reply that merely flushed what was
            // already held would be the button doing nothing, politely.
            assertTrue(TruncatingPullPlugin.SNAPSHOTS.get() > before,
                    "a refresh must re-read the source, not re-send what was already held");
        } finally {
            session.close();
        }
    }

    @Test
    void aSecondPressInsideTheScopesFLOORIsRefused() throws Exception {
        final Client client = new Client();
        final Session session = hello(client);
        try {
            subscribe(session, CUT_SUB, TruncatingPullPlugin.TABLE_ID, "id", "floor");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, CUT_SUB, 15_000), "no SUBSCRIBED");
            awaitFirstRows(client, CUT_SUB);
            assertEquals(RefreshOutcome.REFRESH_OUTCOME_APPLIED, refresh(client, session, CUT_SUB, 21));
            final int afterFirst = TruncatingPullPlugin.SNAPSHOTS.get();

            // Straight away: inside the per-scope floor, which exists to stop a held-down button
            // becoming a denial of service against whatever the source reads.
            assertEquals(RefreshOutcome.REFRESH_OUTCOME_RATE_LIMITED,
                    refresh(client, session, CUT_SUB, 22));
            assertEquals(afterFirst, TruncatingPullPlugin.SNAPSHOTS.get(),
                    "a refused refresh must not reach the source");
        } finally {
            session.close();
        }
    }

    /**
     * The SESSION's refresh budget (webui.limits.refreshes-per-second, 5) bounds a burst across scopes,
     * which no scope's floor sees: ten first presses, each on its own freshly read scope, sent back to back
     * inside a second, cannot all be served. Every one is still answered.
     */
    @Test
    void aBurstAcrossScopesIsBoundedByTheSessionsBudget() throws Exception {
        final int presses = 10;
        final Client client = new Client();
        final Session session = hello(client);
        try {
            for (int i = 0; i < presses; i++) {
                subscribe(session, BURST_SUB + i, TruncatingPullPlugin.TABLE_ID, "id", "burst-" + i);
                assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, BURST_SUB + i, 15_000), "no SUBSCRIBED");
                awaitFirstRows(client, BURST_SUB + i);
            }
            for (int i = 0; i < presses; i++) {
                send(session, new SwpFrame(9, MsgType.MSG_TYPE_REFRESH, BURST_SUB + i, 40 + i,
                        Refresh.newBuilder().build()));
            }
            // In whatever order they complete: a served press answers when its read lands, a refused one at once.
            final Map<Integer, RefreshOutcome> answers = new HashMap<>();
            final long deadline = System.nanoTime() + 15_000_000_000L;
            while (answers.size() < presses && System.nanoTime() < deadline) {
                final SwpFrame frame = client.inbox.poll(100, TimeUnit.MILLISECONDS);
                if (frame != null && frame.type() == MsgType.MSG_TYPE_REFRESHED) {
                    answers.put(frame.subId(), ((Refreshed) frame.payload()).getOutcome());
                }
            }
            assertEquals(presses, answers.size(), "every refresh is answered, refused or not: " + answers);
            final Map<RefreshOutcome, Integer> outcomes = new EnumMap<>(RefreshOutcome.class);
            answers.values().forEach(outcome -> outcomes.merge(outcome, 1, Integer::sum));
            assertTrue(outcomes.getOrDefault(RefreshOutcome.REFRESH_OUTCOME_RATE_LIMITED, 0) >= 1,
                    "the session's budget refuses part of the burst: " + outcomes);
            assertEquals(presses, outcomes.getOrDefault(RefreshOutcome.REFRESH_OUTCOME_RATE_LIMITED, 0)
                    + outcomes.getOrDefault(RefreshOutcome.REFRESH_OUTCOME_APPLIED, 0),
                    "and serves the rest: " + outcomes);
        } finally {
            session.close();
        }
    }

    @Test
    void aPushTableAndAnUnknownSubAreBothANSWERED() throws Exception {
        final Client client = new Client();
        final Session session = hello(client);
        try {
            subscribe(session, PUSH_SUB, MarketDataBackend.TABLE_REF, "symbol");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, PUSH_SUB, 15_000), "no SUBSCRIBED");

            // A push stream has nothing to re-materialise. Refused server-side whatever the client
            // rendered: the `visibleWhen` guard is an affordance, not a permission.
            assertEquals(RefreshOutcome.REFRESH_OUTCOME_NOT_REFRESHABLE,
                    refresh(client, session, PUSH_SUB, 31));

            // And a sub id that is not a subscription at all — which is also what a caller who has
            // lost entitlement gets, since a role downgrade drops the subscription first.
            assertEquals(RefreshOutcome.REFRESH_OUTCOME_UNKNOWN_SUBSCRIPTION,
                    refresh(client, session, NO_SUCH_SUB, 32));
        } finally {
            session.close();
        }
    }
}
