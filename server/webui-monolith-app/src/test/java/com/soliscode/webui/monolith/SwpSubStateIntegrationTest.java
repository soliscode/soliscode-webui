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
import java.util.List;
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
import com.soliscode.webui.protocol.generated.v1.FieldValue;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;
import com.soliscode.webui.protocol.generated.v1.Resume;
import com.soliscode.webui.protocol.generated.v1.SortDir;
import com.soliscode.webui.protocol.generated.v1.SortKey;
import com.soliscode.webui.protocol.generated.v1.SubState;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.SubscribeUpdate;
import com.soliscode.webui.protocol.generated.v1.Viewport;
import com.soliscode.webui.protocol.generated.v1.Welcome;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A subscription's own data state reaches a CLIENT (`SUB_STATE`, ADR-0035 §4).
 *
 * <p>The frame says one thing: the rows you hold are a PREFIX of the scope, because the source cut
 * its answer. So the fixture has to be a source that cuts — no bundled one does, which is why a
 * truncating pull plugin is preloaded here rather than the state being handed to the session
 * directly. What is under test is the wiring: the scope's materialisation records the truncation,
 * the host answers a read for it, the session finds the subscriptions on that scope and sends.
 *
 * <p>The three cases are the whole contract: a truncated scope says so, a scope that stops being
 * truncated says so, and a table with no materialisation at all says NOTHING — a push stream has no
 * truncation to report, and {@code {incomplete:false}} would invite a reader to render "all of it"
 * as a fact about a table that never had an opinion.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
// BEFORE_CLASS only, and deliberately. This class preloads a plugin and bundles its own definition,
// so it needs a fresh context to start in. Since 5c-i it also calls publishAndNotify, which mutates
// the process-wide MetadataService singleton — the reason SwpVirtualTableIntegrationTest carries
// AFTER_CLASS — but that sibling mutates the SHARED default context, where a later class would
// inherit the spliced definition. This one's context key includes its own `webui.metadata.bundled`
// path, which no other class sets, so nothing can inherit it; and ClassMode has no
// BEFORE_AND_AFTER_CLASS while @DirtiesContext is not repeatable, so asking for both is not
// expressible anyway. If a second class ever bundles this same path, this needs revisiting.
// Containment is of the context CACHE, not total: the static MetadataService.instance outlives this
// class and is re-pointed only by the next context to START, which every dev class here forces.
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpSubStateIntegrationTest {

    private static final int CUT_SUB = 41;
    private static final int SECOND_SUB = 42;
    private static final int WHOLE_SUB = 43;
    private static final int PUSH_SUB = 44;
    private static final int REOPEN_SUB = 45;

    /** This class's `cut` table declares no params, so its reads carry the source's default. */
    private static final String UNSCOPED = "a";

    /** A virtual table over the UNPARAMETERISED pull table — in no route, only in the closure. */
    private static final String VIRTUAL_OVER_CUT = "cut-view";
    /** A virtual table over a PARAMETERISED one, so its truncation travels a translated scope. */
    private static final String VIRTUAL_SCOPED_OVER_CUT = "cut-scoped";
    private static final String SCOPED_TABLE_ID = "cut-by-id";
    private static final int VIRTUAL_SUB = 46;
    private static final int SCOPED_SUB = 47;
    private static final int REASSERT_SUB = 48;
    private static final int UPDATE_SUB = 49;
    private static final int TIGHTEN_SUB = 50;
    private static final int MODERN_SUB = 51;
    private static final int PENDING_SUB = 52;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort
    private int port;

    private final SwpCodec codec = new SwpCodec();

    /**
     * Preload the truncating source and bundle a definition that declares it.
     *
     * <p>Both halves are needed and neither is enough: a plugin nobody declares a source for is
     * inert, and a declared source with no plugin fails to start. The definition is the dev-harness
     * one with a source and a table appended, patched rather than copied — a second Application
     * Definition in test resources is a thing that drifts from the first.
     */
    @DynamicPropertySource
    static void bundleATruncatingPullTable(final DynamicPropertyRegistry registry) throws Exception {
        MarketDataBackend.registerPluginForTest(new DiscoveredPlugin(
                new TruncatingPullPlugin().descriptor(), TruncatingPullPlugin.class));
        final JsonNode root;
        try (InputStream in = SwpSubStateIntegrationTest.class
                .getResourceAsStream("/metadata/dev-harness.json")) {
            root = MAPPER.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        // The SCOPED virtual table below declares a `paramMap`, fenced at 1.17 (and `mode`/`refreshMs`
        // at 1.16). The dev-harness definition is already past both (1.22 since #274); it used to be
        // raised here, and forcing a version now would LOWER it under the pack panel's 1.22.
        addCutSource((ObjectNode) root);
        addVirtualTablesOverCut((ObjectNode) root);
        final Path dir = Path.of(SwpSubStateIntegrationTest.class.getResource("/").toURI())
                .resolve("metadata");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("cut.json"), MAPPER.writeValueAsString(root),
                StandardCharsets.UTF_8);
        registry.add("webui.metadata.bundled", () -> "/metadata/cut.json");
    }


    /**
     * Two virtual tables over the truncating source — the acceptance fixtures of slice 5c-ii.
     *
     * <p>No bundled app declares a virtual table over a scoped or pull source (#189), so the slice's
     * headline case has no exerciser unless the test builds one. Both halves of the read set need
     * one, and they are different shapes:
     *
     * <ul>
     *   <li>{@code cut-view} reads the UNPARAMETERISED {@code cut} table. It supplies no values, so
     *       it appears in no route — it is in the read set only because the CLOSURE is the
     *       authority. This is the likeliest real shape, and a routes-only read set misses it
     *       entirely;</li>
     *   <li>{@code cut-scoped} reads the parameterised {@code cut-by-id} table through a
     *       {@code paramMap}, so its truncation has to travel back up a translated scope.</li>
     * </ul>
     */
    private static void addVirtualTablesOverCut(final ObjectNode root) {
        final ArrayNode tables = (ArrayNode) root.path("tables");

        final ObjectNode unscoped = tables.addObject();
        unscoped.put("id", VIRTUAL_OVER_CUT);
        unscoped.put("type", "virtual");
        unscoped.putArray("key").add("id");
        final ObjectNode filter = unscoped.putArray("pipeline").addObject();
        filter.put("op", "filter");
        filter.put("input", TruncatingPullPlugin.TABLE_ID);
        filter.put("expr", "id != \"\"");

        final ObjectNode scopedSource = ((ArrayNode) root.path("tables")).addObject();
        scopedSource.put("id", SCOPED_TABLE_ID);
        scopedSource.put("type", "source");
        scopedSource.put("source", TruncatingPullPlugin.SOURCE_ID);
        scopedSource.putArray("key").add("id");
        scopedSource.putArray("columns").addObject().put("id", "id").put("type", "string");
        scopedSource.put("mode", "snapshot");
        scopedSource.put("refreshMs", 200);
        final ObjectNode param = scopedSource.putArray("params").addObject();
        param.put("id", "id");
        param.put("column", "id");
        param.put("type", "string");
        param.put("required", true);

        final ObjectNode scoped = tables.addObject();
        scoped.put("id", VIRTUAL_SCOPED_OVER_CUT);
        scoped.put("type", "virtual");
        scoped.putArray("key").add("id");
        final ObjectNode ownParam = scoped.putArray("params").addObject();
        ownParam.put("id", "which");
        ownParam.put("column", "id");
        ownParam.put("type", "string");
        ownParam.put("required", true);
        final ObjectNode scopedFilter = scoped.putArray("pipeline").addObject();
        scopedFilter.put("op", "filter");
        scopedFilter.put("input", SCOPED_TABLE_ID);
        scopedFilter.put("expr", "id != \"\"");
        scopedFilter.putObject("paramMap").putObject(SCOPED_TABLE_ID)
                .putObject("id").put("ref", "which");
    }

    /**
     * Append the truncating source and its table to {@code root}.
     *
     * <p>Extracted because the re-open test republishes WITHOUT it and then WITH it again, and a
     * second spelling of the same source is a fixture that drifts from the one under test.
     */
    private static void addCutSource(final ObjectNode root) {
        final ObjectNode source = ((ArrayNode) root.path("dataSources")).addObject();
        source.put("id", TruncatingPullPlugin.SOURCE_ID);
        source.put("plugin", TruncatingPullPlugin.PLUGIN_ID);
        source.put("adapterGroup", "monolith");
        final ObjectNode table = ((ArrayNode) root.path("tables")).addObject();
        table.put("id", TruncatingPullPlugin.TABLE_ID);
        table.put("type", "source");
        table.put("source", TruncatingPullPlugin.SOURCE_ID);
        table.putArray("key").add("id");
        table.putArray("columns").addObject().put("id", "id").put("type", "string");
        table.put("mode", "snapshot");
        // A cadence, so the SECOND materialisation (with truncation switched off) happens on its own.
        table.put("refreshMs", 200);
    }

    /**
     * Disarm the shared fixture, whatever the test did.
     *
     * <p>{@code hold} and {@code TRUNCATE} are statics on a plugin this JVM shares with
     * {@code SwpRefreshIntegrationTest}, and Surefire reuses the fork. A failure before a test's own
     * cleanup would otherwise leave a latch armed that nothing will ever count down, so every
     * subsequent read of this source blocks for its full timeout — one real failure turning into a
     * two-class cascade of unrelated ones.
     */
    @AfterEach
    void disarmTheSharedFixture() throws Exception {
        releaseAnyHeldRead();
        TruncatingPullPlugin.TRUNCATE.set(true);
        restoreTheBundledFixture();
    }

    /**
     * Put the ACTIVE definition back if a test left the fixture drifted.
     *
     * <p>In {@code @AfterEach} and not in a test's own {@code finally}, deliberately: a failure
     * before the restore would otherwise hand every later test in this class a `cut` that cannot
     * truncate, or a scope constraint from a test that already finished, and they would fail for a
     * reason that has nothing to do with them. The metadata
     * service is a process-wide singleton, so this state outlives the test exactly the way the
     * plugin's statics do. It acts only when something actually drifted.
     */
    private void restoreTheBundledFixture() throws Exception {
        final MetadataService metadata = MetadataService.instance();
        if (metadata == null || metadata.activeAppId() == null) {
            return;
        }
        final ObjectNode root = (ObjectNode) MAPPER.readTree(
                metadata.active(metadata.activeAppId()).orElseThrow().json());
        boolean drifted = false;
        for (final JsonNode table : root.path("tables")) {
            if (TruncatingPullPlugin.TABLE_ID.equals(table.path("id").asText())
                    && !"snapshot".equals(table.path("mode").asText())) {
                ((ObjectNode) table).put("mode", "snapshot");
                ((ObjectNode) table).put("refreshMs", 200);
                drifted = true;
            }
            // ...and the constrained param a contract-change test leaves behind. Harmless to the
            // tests as they stand (they all scope to "alpha", which it permits) and still drift:
            // the next test to use a different value would be refused for a reason belonging to a
            // test that already finished.
            if (VIRTUAL_SCOPED_OVER_CUT.equals(table.path("id").asText())
                    && table.path("params").path(0).has("values")) {
                ((ObjectNode) table.path("params").get(0)).remove("values");
                drifted = true;
            }
        }
        if (drifted) {
            ((ObjectNode) root.get("app")).put("version", "9.9.9");
            metadata.publishAndNotify(MAPPER.writeValueAsString(root));
        }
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

    private void hello(final Session session) throws Exception {
        send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(19)).build()));
    }

    /** Rejoin an existing session, which re-asserts every subscription's health and data state. */
    private void resume(final Session session, final String token) throws Exception {
        send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(19))
                .setResume(Resume.newBuilder().setSessionToken(token)).build()));
    }

    private void subscribe(final Session session, final int subId, final String tableRef,
            final String sortColumn) throws Exception {
        send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0,
                Subscribe.newBuilder().setTableRef(tableRef)
                        .addSort(SortKey.newBuilder().setColumn(sortColumn).setDir(SortDir.SORT_DIR_ASC))
                        .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                        .setCadenceMs(100).build()));
    }

    @Test
    void aTruncatedScopeSaysSoAndSaysSoAgainWhenItIsWholeAgain() throws Exception {
        TruncatingPullPlugin.TRUNCATE.set(true);
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session);
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribe(session, CUT_SUB, TruncatingPullPlugin.TABLE_ID, "id");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, CUT_SUB, 15_000), "no SUBSCRIBED");

            final SwpFrame cut = await(client, MsgType.MSG_TYPE_SUB_STATE, CUT_SUB, 15_000);
            assertNotNull(cut, "a truncated scope never told its subscription");
            assertTrue(((SubState) cut.payload()).getIncomplete(),
                    "the frame must say the rows are a prefix");

            // ...and the correction. `incomplete` is persistent, so the client would hold it forever
            // if the return to whole were treated as "nothing to report".
            TruncatingPullPlugin.TRUNCATE.set(false);
            final SwpFrame whole = await(client, MsgType.MSG_TYPE_SUB_STATE, CUT_SUB, 15_000);
            assertNotNull(whole, "the scope became whole and nothing said so");
            assertFalse(((SubState) whole.payload()).getIncomplete(),
                    "an untruncated materialisation must clear it");
        } finally {
            session.close();
        }
    }

    @Test
    void aSubscriptionJOININGATruncatedScopeIsGreetedWithIt() throws Exception {
        // The half a transitions-only signal cannot cover. The scope is already truncated and keeps
        // being truncated, so nothing CHANGES — no wake fires for this second subscription, and
        // anything it learns, it learns because it was greeted. A source that is already cut has no
        // further transition to offer, which is exactly how a client ends up believing the default
        // forever.
        TruncatingPullPlugin.TRUNCATE.set(true);
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session);
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribe(session, CUT_SUB, TruncatingPullPlugin.TABLE_ID, "id");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, CUT_SUB, 15_000), "no SUBSCRIBED");
            final SwpFrame first = await(client, MsgType.MSG_TYPE_SUB_STATE, CUT_SUB, 15_000);
            assertNotNull(first, "the scope was never materialised");
            assertTrue(((SubState) first.payload()).getIncomplete());

            subscribe(session, SECOND_SUB, TruncatingPullPlugin.TABLE_ID, "id");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, SECOND_SUB, 15_000),
                    "no SUBSCRIBED for the second subscription");

            final SwpFrame greeting = await(client, MsgType.MSG_TYPE_SUB_STATE, SECOND_SUB, 10_000);
            assertNotNull(greeting, "a subscription joining a truncated scope must be told");
            assertTrue(((SubState) greeting.payload()).getIncomplete());
        } finally {
            session.close();
        }
    }

    @Test
    void aWholeScopeSaysNothingEITHER() throws Exception {
        // The same PULL table, with nothing cut. A frame saying "not truncated" is a frame that says
        // nothing: the client already believes that, having never been told otherwise. "Never told"
        // is therefore the default the suppression compares against, not a separate state.
        // WAIT for the source to have actually reported whole before subscribing. Switching the flag
        // only decides what the NEXT read answers; the scope keeps whatever a previous test left on
        // it until then, and a greeting that lands first is told that — which is a truthful frame
        // about a stale fact, and not what this test is about. It asserts that a subscription
        // joining an UNTRUNCATED scope is told nothing, so the scope has to be untruncated first.
        TruncatingPullPlugin.TRUNCATE.set(false);
        final int before = TruncatingPullPlugin.ENTERED.getOrDefault(UNSCOPED, 0);
        assertTrue(awaitReadStarted(before + 1),
                "the source never re-read after the truncation was switched off");
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session);
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribe(session, WHOLE_SUB, TruncatingPullPlugin.TABLE_ID, "id");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, WHOLE_SUB, 15_000), "no SUBSCRIBED");

            assertNull(await(client, MsgType.MSG_TYPE_SUB_STATE, WHOLE_SUB, 2_000),
                    "a whole scope must not send a frame that says nothing is wrong");
        } finally {
            session.close();
        }
    }

    @Test
    void aPushTablesSubscriptionIsToldNothing() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session);
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribe(session, PUSH_SUB, MarketDataBackend.TABLE_REF, "symbol");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, PUSH_SUB, 15_000), "no SUBSCRIBED");

            // A push stream materialises nothing, so it has no truncation to report — and a frame
            // saying "not truncated" would invite a reader to render an opinion this table never had.
            assertNull(await(client, MsgType.MSG_TYPE_SUB_STATE, PUSH_SUB, 2_000),
                    "a push table's subscription must not be told a data state");
        } finally {
            session.close();
        }
    }

    /**
     * A virtual table over an UNPARAMETERISED truncating source reports the truncation.
     *
     * <p>The headline case of slice 5c-ii, and the one a routes-only read set cannot see: {@code cut}
     * supplies no values, so it appears in no route and is in the read set only because the CLOSURE
     * is the authority. Before this slice a subscription here received no {@code SUB_STATE} at all —
     * the wake carries a PHYSICAL scope and this subscription's is the virtual table's own, so the
     * read missed and the wake never matched.
     */
    @Test
    void aVirtualTableOverATruncatingSourceSaysSo() throws Exception {
        TruncatingPullPlugin.TRUNCATE.set(true);
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session);
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribe(session, VIRTUAL_SUB, VIRTUAL_OVER_CUT, "id");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, VIRTUAL_SUB, 15_000),
                    "the virtual table was never served");

            final SwpFrame cut = await(client, MsgType.MSG_TYPE_SUB_STATE, VIRTUAL_SUB, 15_000);
            assertNotNull(cut, "a virtual table over a truncated scope never told its subscription");
            assertTrue(((SubState) cut.payload()).getIncomplete(),
                    "its rows are a prefix, because an input's are");

            // ...and it clears, which is the half that proves the value is recomputed rather than
            // latched: nothing about the VIRTUAL table changed, only what its input reported.
            TruncatingPullPlugin.TRUNCATE.set(false);
            final SwpFrame whole = await(client, MsgType.MSG_TYPE_SUB_STATE, VIRTUAL_SUB, 15_000);
            assertNotNull(whole, "the input became whole and nothing said so");
            assertFalse(((SubState) whole.payload()).getIncomplete());
        } finally {
            session.close();
        }
    }

    /**
     * A SCOPED virtual table reports the truncation of the physical scope its own scope maps to.
     *
     * <p>The other half of the read set: here the input IS parameterised, so the subscription's own
     * param value has to be substituted through the {@code paramMap} to name the physical scope
     * whose state is read. A read set that stopped at the virtual table's own scope would find
     * nothing, and one that read the input UNSCOPED would report another subscription's rows.
     */
    @Test
    void aScopedVirtualTableReportsITSOwnScopesTruncation() throws Exception {
        TruncatingPullPlugin.TRUNCATE.set(true);
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session);
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribeScoped(session, SCOPED_SUB, VIRTUAL_SCOPED_OVER_CUT, "which", "alpha");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, SCOPED_SUB, 15_000),
                    "the scoped virtual table was never served");

            final SwpFrame cut = await(client, MsgType.MSG_TYPE_SUB_STATE, SCOPED_SUB, 15_000);
            assertNotNull(cut, "the translated scope's truncation never reached the subscription");
            assertTrue(((SubState) cut.payload()).getIncomplete());
        } finally {
            session.close();
        }
    }

    /** SUBSCRIBE with one scope param — what a scoped virtual table requires. */
    private void subscribeScoped(final Session session, final int subId, final String tableRef,
            final String param, final String value) throws Exception {
        send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0,
                Subscribe.newBuilder().setTableRef(tableRef)
                        .putParams(param, FieldValue.newBuilder().setStringValue(value).build())
                        .addSort(SortKey.newBuilder().setColumn("id").setDir(SortDir.SORT_DIR_ASC))
                        .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                        .setCadenceMs(100).build()));
    }

    /**
     * An ACTIVATION alone can move a subscription's data state, with no materialisation moving.
     *
     * <p>The tenth rule, and until this existed it was a check that could not fail: deleting the
     * whole re-assert path left the suite green, because every other test gets its value from the
     * greeting or from a wake. Neither fires here — nothing about any scope changes, only what the
     * subscription READS.
     *
     * <p>The client is holding a truncation from {@code cut}. The republished document flips
     * {@code cut} from {@code snapshot} to {@code subscribe} — the PIPELINE is byte-identical, so
     * the output schema is unchanged and nothing is fenced; only the feed CLASSIFICATION moves. The
     * read set then contains no pull scope at all, which is vacuously "nothing unknown", which is
     * why case 2 sends {@code false} rather than saying nothing — and the per-sub suppression turns
     * that into the CLEAR this asserts. A client left holding the badge would have nothing able to
     * take it back, because the wake that would have corrected it is exactly what stopped existing.
     *
     * <p>It pins a second unfalsifiable rule on the way past: the compiled pipeline does not carry
     * the feed, so an activation whose virtual tables compile IDENTICALLY still has to republish the
     * classification. Reusing the previous one on that path leaves a table that has just become pull
     * reported as vacuously whole, silently.
     */
    @Test
    void anACTIVATIONAloneCanClearATruncationWhenTheTableStopsReadingAPullSource() throws Exception {
        TruncatingPullPlugin.TRUNCATE.set(true);
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session);
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribe(session, REASSERT_SUB, VIRTUAL_OVER_CUT, "id");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, REASSERT_SUB, 15_000),
                    "no SUBSCRIBED");
            final SwpFrame cut = await(client, MsgType.MSG_TYPE_SUB_STATE, REASSERT_SUB, 15_000);
            assertNotNull(cut, "the virtual table never reported its input's truncation");
            assertTrue(((SubState) cut.payload()).getIncomplete());

            // The pipeline does not change at all; `cut` stops being a pull table. Nothing wakes,
            // and only the re-assert can speak.
            flipCutToPush("9.7.1");

            final SwpFrame cleared = await(client, MsgType.MSG_TYPE_SUB_STATE, REASSERT_SUB, 15_000);
            assertNotNull(cleared,
                    "an activation changed what this subscription reads and nothing re-asserted it");
            assertFalse(((SubState) cleared.payload()).getIncomplete(),
                    "reading no pull scope at all is WHOLE, and it must clear the held truncation");
        } finally {
            session.close();
        }
    }

    /** Republish with `cut` declared as a PUSH table; every pipeline over it is untouched. */
    private void flipCutToPush(final String version) throws Exception {
        final MetadataService metadata = MetadataService.instance();
        final ObjectNode root = (ObjectNode) MAPPER.readTree(
                metadata.active(metadata.activeAppId()).orElseThrow().json());
        ((ObjectNode) root.get("app")).put("version", version);
        for (final JsonNode table : root.path("tables")) {
            if (TruncatingPullPlugin.TABLE_ID.equals(table.path("id").asText())) {
                ((ObjectNode) table).put("mode", "subscribe");
                ((ObjectNode) table).remove("refreshMs");
            }
        }
        metadata.publishAndNotify(MAPPER.writeValueAsString(root));
    }

    /**
     * An UNRELATED activation must not drop a scoped subscription on its next update (#191).
     *
     * <p>The guard on {@code SUBSCRIBE_UPDATE} asks whether what this subscription agreed to still
     * holds. It used to ask a seqlock whether anything had HAPPENED — and that counter is bumped
     * unconditionally on every activation, including the exit where nothing compiled differently,
     * while the stamp is taken once at subscribe and never re-taken. So after any republish at all
     * it was permanently stale, and every scroll, sort or filter change on a scoped virtual table
     * was answered with a terminal drop. Meanwhile the fence that exists for real contract changes
     * deliberately spares tables whose contract did not change, which is the whole purpose of
     * comparing route partitions with the labels projected out.
     *
     * <p>Fail-CLOSED, so a disruption rather than a leak — which is exactly why nothing caught it.
     */
    @Test
    void anUnrelatedActivationDoesNotDropAScopedSubscription() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session);
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribeScoped(session, UPDATE_SUB, VIRTUAL_SCOPED_OVER_CUT, "which", "alpha");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, UPDATE_SUB, 15_000),
                    "no SUBSCRIBED");

            // Anything at all, touching nothing this subscription reads.
            bumpVersionOnly("9.8.1");

            send(session, new SwpFrame(5, MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, UPDATE_SUB, 0,
                    SubscribeUpdate.newBuilder()
                            .addSort(SortKey.newBuilder().setColumn("id").setDir(SortDir.SORT_DIR_DESC))
                            .build()));

            // An ABSENCE, and meaningful because its sibling below proves the same mechanism fires
            // on a real change. A positive signal is not available here: re-sorting a one-row view
            // moves nothing, so no DELTA is owed.
            assertNull(await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, UPDATE_SUB, 3_000),
                    "an activation that changed nothing this subscription agreed to must not drop it");
        } finally {
            session.close();
        }
    }

    /**
     * ...and a REAL contract change still terminates it, which is the half that must not be lost.
     *
     * <p><strong>This pins the FENCE, not the guard beneath it.</strong> Deleting the
     * {@code SUBSCRIBE_UPDATE} guard entirely leaves this test — and the whole suite — green,
     * because {@code republishContract} drops these subscribers on its own. The guard exists only
     * for the window between that fence being submitted per session on a pool and landing, and no
     * test can stand in that window: it is closed by the same activation that opens it. Written
     * down rather than dressed up, because an assertion that survives mutation of the line it is
     * supposed to protect is exactly the shape this issue keeps paying for. What this test does
     * prove is the property a user sees — a contract change under a live subscription terminates
     * it — and that is worth pinning whichever mechanism delivers it.
     *
     * <p>Widening the guard to "never drop" would pass the test above and re-open the hole it is a
     * backstop for: an update that rebuilt the predicate from a new contract the subscription never
     * agreed to. Here the VIRTUAL table's own param is constrained — the pipeline, the route, the
     * literals and the output schema are all untouched, so nothing else in the document notices.
     *
     * <p>A first version tightened the SOURCE's declaration instead and nothing fenced, which is
     * #190 demonstrating itself: a physical table's params come from a handle frozen at boot, so a
     * republish that changes them never reaches the contract at all.
     */
    @Test
    void aRealContractChangeSTILLTerminatesTheSubscription() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session);
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribeScoped(session, TIGHTEN_SUB, VIRTUAL_SCOPED_OVER_CUT, "which", "alpha");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, TIGHTEN_SUB, 15_000),
                    "no SUBSCRIBED");

            tightenTheScopedSourcesValues("9.8.2");

            send(session, new SwpFrame(5, MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, TIGHTEN_SUB, 0,
                    SubscribeUpdate.newBuilder()
                            .addSort(SortKey.newBuilder().setColumn("id").setDir(SortDir.SORT_DIR_DESC))
                            .build()));

            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, TIGHTEN_SUB, 10_000),
                    "the target's declaration changed under a live subscription and it was not told");
        } finally {
            session.close();
        }
    }

    /** Republish with nothing changed but the version. */
    private void bumpVersionOnly(final String version) throws Exception {
        final MetadataService metadata = MetadataService.instance();
        final ObjectNode root = (ObjectNode) MAPPER.readTree(
                metadata.active(metadata.activeAppId()).orElseThrow().json());
        ((ObjectNode) root.get("app")).put("version", version);
        metadata.publishAndNotify(MAPPER.writeValueAsString(root));
    }

    /** Republish with the scoped VIRTUAL table's own param constrained — a real contract change. */
    private void tightenTheScopedSourcesValues(final String version) throws Exception {
        final MetadataService metadata = MetadataService.instance();
        final ObjectNode root = (ObjectNode) MAPPER.readTree(
                metadata.active(metadata.activeAppId()).orElseThrow().json());
        ((ObjectNode) root.get("app")).put("version", version);
        for (final JsonNode table : root.path("tables")) {
            if (VIRTUAL_SCOPED_OVER_CUT.equals(table.path("id").asText())) {
                final ObjectNode param = (ObjectNode) table.path("params").get(0);
                param.putArray("values").add("alpha").add("beta");
            }
        }
        metadata.publishAndNotify(MAPPER.writeValueAsString(root));
    }

    /**
     * A 1.21 client is GREETED, even when the answer is the default (slice 3b-i).
     *
     * <p>The rule the whole cold-paint contract rests on, and nothing pinned it until this test:
     * deleting the force, or the `pending` field, left every server suite green because they all
     * negotiate 1.19. A client that is never told cannot distinguish "whole, and something looked"
     * from "nobody has looked", which is the ambiguity this slice exists to remove.
     */
    @Test
    void aMODERNClientIsGreetedEvenWhenNothingIsWrong() throws Exception {
        TruncatingPullPlugin.TRUNCATE.set(false);
        final int before = TruncatingPullPlugin.ENTERED.getOrDefault(UNSCOPED, 0);
        assertTrue(awaitReadStarted(before + 1), "the source never re-read after truncation was off");
        final Client client = new Client();
        final Session session = connect(client);
        try {
            helloModern(session);
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            subscribe(session, MODERN_SUB, TruncatingPullPlugin.TABLE_ID, "id");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, MODERN_SUB, 15_000), "no SUBSCRIBED");

            // A 1.19 client is told NOTHING here — `aWholeScopeSaysNothingEITHER` pins that, and it
            // still passes. The difference is the whole point: a capable client gets the authority.
            final SwpFrame greeting = await(client, MsgType.MSG_TYPE_SUB_STATE, MODERN_SUB, 15_000);
            assertNotNull(greeting, "a capable client must be greeted even by a whole scope");
            assertFalse(((SubState) greeting.payload()).getIncomplete());
            assertFalse(((SubState) greeting.payload()).getPending(),
                    "something has looked, so zero rows would be a final answer");
        } finally {
            session.close();
        }
    }

    /**
     * ...and a cold scope tells a capable client it is PENDING, where a 1.19 client hears silence.
     *
     * <p>The two halves of the compatibility claim in one place: the same server, the same scope,
     * two clients, and the older one must see exactly what it saw before this slice.
     */
    @Test
    void aCOLDScopeIsPendingForAModernClientAndSilentForAnOldOne() throws Exception {
        final CountDownLatch looking = new CountDownLatch(1);
        TruncatingPullPlugin.TRUNCATE.set(false);
        final Client client = new Client();
        final Session session = connect(client);
        try {
            helloModern(session);
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");
            // Held before the scope is opened, so its first read is still in flight at the greeting.
            TruncatingPullPlugin.hold = looking;
            subscribeScoped(session, PENDING_SUB, VIRTUAL_SCOPED_OVER_CUT, "which", "cold");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, PENDING_SUB, 15_000), "no SUBSCRIBED");

            final SwpFrame greeting = await(client, MsgType.MSG_TYPE_SUB_STATE, PENDING_SUB, 15_000);
            assertNotNull(greeting, "a cold scope must tell a capable client it has not been read");
            assertTrue(((SubState) greeting.payload()).getPending(),
                    "nothing has looked, so zero rows are NOT a final answer");
            assertFalse(((SubState) greeting.payload()).getIncomplete(),
                    "and nothing is cut — the two are independent facts, not a cascade");
        } finally {
            looking.countDown();
            session.close();
        }
    }

    /** HELLO at the minor that understands `pending`; the other tests deliberately stay at 1.19. */
    private void helloModern(final Session session) throws Exception {
        send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(21)).build()));
    }

    /**
     * A truncation survives its scope being RELEASED, and is cleared only once something LOOKS.
     *
     * <p>The acceptance criterion of slice 5c-i, and the case where the seed was a lie rather than
     * merely an over-claim. A scope is released out from under a LIVE subscription in at least two
     * ways, of which this is the starkest: its dataSource goes away on a republish. The other is any
     * non-patchable change to a source, which reconciles as a RESTART — stop then start — and closes
     * the runtime just the same. Either way the runtime forgets every scope state while the served
     * set, frozen at boot, keeps the table subscribable throughout; when the source comes back the
     * scope is opened again, and that is a FIRST open.
     *
     * <p>Seeded {@code COMPLETE}, two things went wrong there and neither was visible in 4c. A
     * re-assert while nothing had yet read the scope would tell this client the rows were whole, on
     * the authority of nobody having looked — clearing a truncation that is still true of the rows
     * it holds. And the first read that found the scope whole was {@code COMPLETE → COMPLETE}, not a
     * transition, so it woke nobody and the badge would never have cleared at all.
     */
    @Test
    void aReleasedAndReOpenedScopeClearsITSTruncationOnlyOnceSomethingHasLooked() throws Exception {
        TruncatingPullPlugin.TRUNCATE.set(true);
        TruncatingPullPlugin.hold = null;
        final Client first = new Client();
        final Session opening = connect(first);
        final CountDownLatch looking = new CountDownLatch(1);
        final String token;
        try {
            hello(opening);
            final SwpFrame welcome = await(first, MsgType.MSG_TYPE_WELCOME, 0, 10_000);
            assertNotNull(welcome, "no WELCOME");
            token = ((Welcome) welcome.payload()).getResumeToken();
            subscribe(opening, REOPEN_SUB, TruncatingPullPlugin.TABLE_ID, "id");
            assertNotNull(await(first, MsgType.MSG_TYPE_SUBSCRIBED, REOPEN_SUB, 15_000), "no SUBSCRIBED");
            final SwpFrame cut = await(first, MsgType.MSG_TYPE_SUB_STATE, REOPEN_SUB, 15_000);
            assertNotNull(cut, "the scope was never reported truncated");
            assertTrue(((SubState) cut.payload()).getIncomplete(), "the client must be holding a truncation");

            // The source goes away: its runtime closes and forgets the scope's state entirely.
            republish("9.5.1", false);
            // ...and comes back, no longer cutting, with its first read HELD so the scope can be
            // observed open-and-unread rather than in whatever gap the scheduler happens to leave.
            TruncatingPullPlugin.TRUNCATE.set(false);
            TruncatingPullPlugin.hold = looking;
            final int before = TruncatingPullPlugin.ENTERED.getOrDefault(UNSCOPED, 0);
            republish("9.5.2", true);
            assertTrue(awaitReadStarted(before), "the re-opened scope was never read");
        } finally {
            opening.close();
        }

        // A RESUME re-asserts every subscription's data state, which is the one path that READS a
        // scope nothing has answered for yet. It must say nothing: the client is still holding its
        // truncation, and the only thing that has happened since is that nobody has looked.
        final Client back = new Client();
        final Session resumed = connect(back);
        try {
            resume(resumed, token);
            assertNotNull(await(back, MsgType.MSG_TYPE_RESUMED, 0, 10_000), "no RESUMED");
            assertNull(await(back, MsgType.MSG_TYPE_SUB_STATE, REOPEN_SUB, 2_000),
                    "a scope nothing has read must not clear the truncation this client holds");

            // ...and now something looks, and finds it whole. THAT is what clears it — and under the
            // old seed it was not a transition at all, so nothing would ever have been sent.
            //
            // COUNTED DOWN, not just disarmed. `snapshot` captures the latch BEFORE it blocks, so
            // clearing the field releases nothing already parked on it — the read would finish on
            // the latch's own 10s timeout, and the assertion below would be measuring that timeout
            // rather than the transition. Disarm as well, so the next read is not held.
            TruncatingPullPlugin.hold = null;
            looking.countDown();
            final SwpFrame whole = await(back, MsgType.MSG_TYPE_SUB_STATE, REOPEN_SUB, 15_000);
            assertNotNull(whole, "the first read found the scope whole and nothing said so");
            assertFalse(((SubState) whole.payload()).getIncomplete(),
                    "a read that finds the scope whole clears the truncation");
        } finally {
            resumed.close();
        }
    }

    /**
     * Wait until the source has ENTERED a read of THIS class's scope that it had not entered before.
     *
     * <p>Per SCOPE, not the global count, because this plugin is shared with
     * {@code SwpRefreshIntegrationTest} and `@DirtiesContext(BEFORE_CLASS)` does not close a class's
     * context when the class ends — a sibling's cadence would otherwise satisfy this wait with a
     * read of a scope this test knows nothing about. This class's `cut` table declares no params, so
     * every read of it carries the source's default scope.
     */
    private boolean awaitReadStarted(final int before) {
        final long deadline = System.nanoTime() + 20_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (TruncatingPullPlugin.ENTERED.getOrDefault(UNSCOPED, 0) > before) {
                return true;
            }
            LockSupport.parkNanos(10_000_000L);
        }
        return false;
    }

    /** Republish the active definition at {@code version}, with or without the truncating source. */
    private void republish(final String version, final boolean withCutSource) throws Exception {
        final MetadataService metadata = MetadataService.instance();
        final ObjectNode root = (ObjectNode) MAPPER.readTree(
                metadata.active(metadata.activeAppId()).orElseThrow().json());
        ((ObjectNode) root.get("app")).put("version", version);
        removeById((ArrayNode) root.get("dataSources"), TruncatingPullPlugin.SOURCE_ID);
        // The VIRTUAL tables go with their inputs. A document keeping a pipeline whose source table
        // has gone is refused — correctly — so removing only the source would be testing the
        // validator rather than the release.
        for (final String table : List.of(TruncatingPullPlugin.TABLE_ID, SCOPED_TABLE_ID,
                VIRTUAL_OVER_CUT, VIRTUAL_SCOPED_OVER_CUT)) {
            removeById((ArrayNode) root.get("tables"), table);
        }
        if (withCutSource) {
            addCutSource(root);
            addVirtualTablesOverCut(root);
        }
        metadata.publishAndNotify(MAPPER.writeValueAsString(root));
    }

    private static void removeById(final ArrayNode array, final String id) {
        for (int i = array.size() - 1; i >= 0; i--) {
            if (id.equals(array.get(i).path("id").asText())) {
                array.remove(i);
            }
        }
    }

}
