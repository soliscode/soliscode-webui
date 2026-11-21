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
import java.util.ArrayList;
import java.util.Collections;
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

import org.junit.jupiter.api.BeforeEach;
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
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.SubscribeReject;
import com.soliscode.webui.protocol.generated.v1.SubscribeRejectCode;
import com.soliscode.webui.protocol.generated.v1.SubscribeUpdate;
import com.soliscode.webui.protocol.generated.v1.Viewport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A source's refusal of a scope, over the real wire (ADR-0035 §6, slice 8).
 *
 * <p>This is the altitude the slice's own branch lives at, and the reason it is here rather than only
 * in the plugin-host module: the choice between asking about a subscription's own scope and asking
 * about the physical scopes a VIRTUAL one translates to, the contract that translation reads, whether
 * an unparameterised subscribe is asked at all, and whether the refusal names a table the session may
 * not read — none of those is visible from below.
 *
 * <p>The fixture is {@link RefusingPullPlugin} rather than the real filesystem source, whose root
 * comes from the process environment and which therefore does not start in a {@code @SpringBootTest}
 * at all. The confinement is pinned in that plugin's own module; what is pinned here is the seam.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpScopeRefusalIntegrationTest {

    private static final String VIRTUAL_OVER_REFUSABLE = "refusable-view";
    private static final String VIRTUAL_OVER_SECRET = "secret-view";
    private static final long AWAIT_MS = 20_000;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final int SUB = 61;

    @LocalServerPort
    private int port;

    private final SwpCodec codec = new SwpCodec();

    /** Preload the refusing source and bundle a definition that declares it and two views over it. */
    @DynamicPropertySource
    static void bundleARefusingSource(final DynamicPropertyRegistry registry) throws Exception {
        MarketDataBackend.registerPluginForTest(new DiscoveredPlugin(
                new RefusingPullPlugin().descriptor(), RefusingPullPlugin.class));
        final JsonNode root;
        try (InputStream in = SwpScopeRefusalIntegrationTest.class
                .getResourceAsStream("/metadata/dev-harness.json")) {
            root = MAPPER.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        // The virtual tables below declare a `paramMap`, fenced at 1.17: the dev-harness definition is
        // already past it (1.22 since #274), so the version is left as it is rather than lowered.
        addRefusingSource((ObjectNode) root);
        final Path dir = Path.of(SwpScopeRefusalIntegrationTest.class.getResource("/").toURI())
                .resolve("metadata");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("refusing.json"), MAPPER.writeValueAsString(root),
                StandardCharsets.UTF_8);
        registry.add("webui.metadata.bundled", () -> "/metadata/refusing.json");
        // Since #203 the SUBSCRIBE role gate reads the DOCUMENT, so this table's own `requiredRoles`
        // is what refuses a subscribe to it and to anything that reads it. The old comment here said a
        // document-only `requiredRoles` "gates what a session SEES, never what it may subscribe to";
        // both halves were wrong — it gated subscription (the config bridge nothing set) and it never
        // gated visibility either, because `MetadataFilter` does not apply its role test to a table.
        //
        // The config key is left OFF deliberately: with it set, this test passed whether or not the
        // document was ever read, which is the shape of an assertion that cannot fail.
        //
        // What that gate did to the test below is written at the test, not here: it refuses the view
        // over the role-gated table BEFORE any source is asked, so the non-disclosure it asserts is
        // now the gate's and `ScopeResolver`'s collapse is subsumed (see that method's javadoc).
    }

    private static void addRefusingSource(final ObjectNode root) {
        final ObjectNode source = ((ArrayNode) root.path("dataSources")).addObject();
        source.put("id", RefusingPullPlugin.SOURCE_ID);
        source.put("plugin", RefusingPullPlugin.PLUGIN_ID);
        source.put("adapterGroup", "monolith");

        scopedTable(root, RefusingPullPlugin.TABLE_ID, null);
        // Role-gated, and a `dev` principal holds no roles — so a refusal about THIS one must not
        // name it, which is the disclosure half of the seam.
        scopedTable(root, RefusingPullPlugin.SECRET_TABLE_ID, "nobody");

        // No params at all: the gate that keeps an unparameterised subscribe from being asked.
        final ObjectNode plain = ((ArrayNode) root.path("tables")).addObject();
        plain.put("id", RefusingPullPlugin.PLAIN_TABLE_ID);
        plain.put("type", "source");
        plain.put("source", RefusingPullPlugin.SOURCE_ID);
        plain.putArray("key").add("id");
        plain.putArray("columns").addObject().put("id", "id").put("type", "string");
        plain.put("mode", "snapshot");
        plain.put("refreshMs", 60_000);

        virtualOver(root, VIRTUAL_OVER_REFUSABLE, RefusingPullPlugin.TABLE_ID);
        virtualOver(root, VIRTUAL_OVER_SECRET, RefusingPullPlugin.SECRET_TABLE_ID);
    }

    private static void scopedTable(final ObjectNode root, final String id, final String role) {
        final ObjectNode table = ((ArrayNode) root.path("tables")).addObject();
        table.put("id", id);
        table.put("type", "source");
        table.put("source", RefusingPullPlugin.SOURCE_ID);
        if (role != null) {
            table.putArray("requiredRoles").add(role);
        }
        table.putArray("key").add("id");
        table.putArray("columns").addObject().put("id", "id").put("type", "string");
        table.put("mode", "snapshot");
        table.put("refreshMs", 60_000);
        final ObjectNode param = table.putArray("params").addObject();
        param.put("id", "id");
        param.put("column", "id");
        param.put("type", "string");
        param.put("required", true);
    }

    /** A virtual table whose own `which` param is carried to {@code input}'s `id`. */
    private static void virtualOver(final ObjectNode root, final String id, final String input) {
        final ObjectNode virtual = ((ArrayNode) root.path("tables")).addObject();
        virtual.put("id", id);
        virtual.put("type", "virtual");
        virtual.putArray("key").add("id");
        final ObjectNode own = virtual.putArray("params").addObject();
        own.put("id", "which");
        own.put("column", "id");
        own.put("type", "string");
        own.put("required", true);
        final ObjectNode filter = virtual.putArray("pipeline").addObject();
        filter.put("op", "filter");
        filter.put("input", input);
        filter.put("expr", "id != \"\"");
        filter.putObject("paramMap").putObject(input).putObject("id").put("ref", "which");
    }

    @BeforeEach
    void resetTheFixture() {
        RefusingPullPlugin.ASKED.set(0);
    }

    private final class Client extends Endpoint {
        private final BlockingQueue<SwpFrame> inbox = new LinkedBlockingQueue<>();
        /**
         * Every frame, in arrival order, kept ALONGSIDE the queue.
         *
         * <p>{@link #await} consumes what it polls and discards what does not match, so the queue
         * cannot answer a question about ORDER: by the time it has found a reject, anything that
         * arrived before it is gone. An ordering assertion written against the queue therefore passes
         * against an implementation that sends the echo first — which is the whole difference between
         * this slice working and being cosmetic.
         */
        private final List<SwpFrame> seen = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void onOpen(final Session session, final EndpointConfig config) {
            session.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) buf -> {
                final byte[] bytes = new byte[buf.remaining()];
                buf.get(bytes);
                final SwpFrame frame = codec.decodeProto(bytes);
                seen.add(frame);
                inbox.add(frame);
            });
        }

        /** The index of the first frame of {@code type} on {@code subId}, or -1. */
        private int indexOf(final MsgType type, final int subId) {
            synchronized (seen) {
                for (int i = 0; i < seen.size(); i++) {
                    if (seen.get(i).type() == type && seen.get(i).subId() == subId) {
                        return i;
                    }
                }
            }
            return -1;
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

    private SwpFrame await(final Client client, final MsgType type, final int subId, final long timeoutMs)
            throws InterruptedException {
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

    private void handshake(final Client client, final Session session) throws Exception {
        send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(18)).build()));
        assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, AWAIT_MS), "no WELCOME");
    }

    private void subscribe(final Session session, final int subId, final String table,
            final String param, final String value) throws Exception {
        final Subscribe.Builder sub = Subscribe.newBuilder().setTableRef(table)
                .setViewport(Viewport.newBuilder().setFirst(0).setLast(9));
        if (param != null) {
            sub.putParams(param, FieldValue.newBuilder().setStringValue(value).build());
        }
        send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0, sub.build()));
    }

    /**
     * A refused scope is a REJECTED subscription, and the reject arrives before any {@code SUBSCRIBED}.
     *
     * <p>The ordering is the assertion, not a detail of it: the client treats a reject AFTER the echo
     * as non-terminal, so the same code arriving a moment later would leave the subscription standing
     * and ship the gap this slice closes while looking identical on the frame.
     */
    @Test
    void aRefusedScopeIsRejectedBeforeAnyEcho() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            handshake(client, session);
            subscribe(session, SUB, RefusingPullPlugin.TABLE_ID, "id", RefusingPullPlugin.FORBIDDEN);

            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SUB, AWAIT_MS);
            assertNotNull(reject, "a refused scope must not be served");
            final SubscribeReject payload = (SubscribeReject) reject.payload();
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_PARAMS, payload.getCode());
            assertTrue(payload.getMessage().endsWith(RefusingPullPlugin.REASON),
                    "the source's own reason reaches the client: " + payload.getMessage());
            // Asserted on what ARRIVED, not on what is left in the queue: a reject after the echo is
            // non-terminal on the client, so an implementation that sends SUBSCRIBED first is still
            // INVALID_PARAMS with the same message and ships the gap it appears to close.
            assertEquals(-1, client.indexOf(MsgType.MSG_TYPE_SUBSCRIBED, SUB),
                    "no echo may precede the reject");
            assertTrue(client.indexOf(MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SUB) >= 0,
                    "...and the reject is the frame that arrived");
        } finally {
            session.close();
        }
    }

    /**
     * The ACCEPT direction, without which every refusal above would also pass against a seam that
     * rejects everything it is asked about.
     */
    @Test
    void aPermittedScopeIsStillServed() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            handshake(client, session);
            subscribe(session, SUB, RefusingPullPlugin.TABLE_ID, "id", "allowed");

            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, SUB, AWAIT_MS),
                    "a scope the source permits is served");
            assertTrue(RefusingPullPlugin.ASKED.get() > 0, "...and it was genuinely asked");
        } finally {
            session.close();
        }
    }

    /**
     * An UNPARAMETERISED subscribe is not asked at all.
     *
     * <p>Not an optimisation: a plugin handed an empty {@code FieldMap} has no way to read it as "no
     * question", and this fixture — like the real one — turns an unreadable param into a reason. So
     * without the gate this subscription is rejected rather than merely slow, which is why the
     * assertion is on the echo as well as on the counter.
     */
    @Test
    void anUnparameterisedSubscribeIsNeverAsked() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            handshake(client, session);
            subscribe(session, SUB, RefusingPullPlugin.PLAIN_TABLE_ID, null, null);

            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, SUB, AWAIT_MS),
                    "a table with no params has nothing to refuse");
            assertEquals(0, RefusingPullPlugin.ASKED.get(),
                    "and the source was never asked about a scope that does not exist");
        } finally {
            session.close();
        }
    }

    /**
     * A re-SUBSCRIBE whose NEW scope is refused leaves the live subscription untouched.
     *
     * <p>Asserted on the old subscription still being ALIVE — an update carrying a bad filter comes
     * back {@code INVALID_FILTER}, which a torn-down sub id answers with nothing at all — rather than
     * on the reject frame, which a teardown-then-reject ordering would produce just as happily.
     */
    @Test
    void aRefusedReSubscribeLeavesTheLiveSubscriptionAlone() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            handshake(client, session);
            subscribe(session, SUB, RefusingPullPlugin.TABLE_ID, "id", "allowed");
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, SUB, AWAIT_MS));

            subscribe(session, SUB, RefusingPullPlugin.TABLE_ID, "id", RefusingPullPlugin.FORBIDDEN);
            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SUB, AWAIT_MS);
            assertNotNull(reject, "the new scope is refused");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_PARAMS,
                    ((SubscribeReject) reject.payload()).getCode());

            send(session, new SwpFrame(3, MsgType.MSG_TYPE_SUBSCRIBE_UPDATE, SUB, 0,
                    SubscribeUpdate.newBuilder().setFilter("{\"nonsense\":true}").build()));
            final SwpFrame alive = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SUB, AWAIT_MS);
            assertNotNull(alive, "a torn-down sub id answers an update with nothing at all");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_FILTER,
                    ((SubscribeReject) alive.payload()).getCode(),
                    "...so an INVALID_FILTER here is the old subscription answering");
        } finally {
            session.close();
        }
    }

    /**
     * A VIRTUAL subscription is asked about the physical scopes it translates to, and the refusal
     * names the input that refused.
     *
     * <p>The whole point of the translation branch: nothing refuses {@code refusable-view}, because no
     * source serves it. Asking about its own id would ask nobody and serve a subscription whose rows
     * can never arrive.
     */
    @Test
    void aVirtualSubscriptionIsRefusedByItsInputAndNamesIt() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            handshake(client, session);
            subscribe(session, SUB, VIRTUAL_OVER_REFUSABLE, "which", RefusingPullPlugin.FORBIDDEN);

            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SUB, AWAIT_MS);
            assertNotNull(reject, "a virtual subscription over a refused scope is refused too");
            final String message = ((SubscribeReject) reject.payload()).getMessage();
            assertTrue(message.contains(RefusingPullPlugin.TABLE_ID),
                    "the input that refused is named: " + message);
            assertTrue(message.contains(RefusingPullPlugin.REASON), message);
        } finally {
            session.close();
        }
    }

    /**
     * ...and a view over an input this session may not read is refused without naming the input.
     *
     * <p>A `dev` principal holds no roles, so {@code refusable-secret} is one it may not subscribe to.
     * Naming it — or repeating a reason that says it takes an {@code id} and is refusable — would
     * disclose a role-gated table through a view that is not gated. The metadata filter does not strip
     * table definitions today, so this leaks nothing yet; the point is that it still leaks nothing
     * when that deferred hardening lands, because nothing would point back here.
     *
     * <p><strong>Which gate refuses this changed in #203, and so did this test.</strong> It used to
     * reach {@code ScopeResolver.refusedBySource} and assert the COLLAPSE there — the branch that
     * replaces a composed reason with "an input table will not serve this scope". The role gate now
     * refuses the subscribe first, because {@code secret-view} reads a table the session may not read,
     * and that refusal names only the id the caller already sent. Asserting the same non-disclosure
     * over a frame that no longer reaches the collapse would be an assertion about code it does not
     * run, so this now pins the gate: the UNAUTHORIZED code, a message that is exactly the one a
     * refusal of the VIEW ITSELF would carry (so the two are indistinguishable), and a source that was
     * never asked — which is what fails if the input half of the gate is removed, since the subscribe
     * would then proceed to ask {@code refusable-secret} and come back with the composed reason.
     */
    @Test
    void aRefusalNeverNamesAnInputThisSessionMayNotRead() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            handshake(client, session);
            subscribe(session, SUB, VIRTUAL_OVER_SECRET, "which", RefusingPullPlugin.FORBIDDEN);

            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SUB, AWAIT_MS);
            assertNotNull(reject, "the subscription is still refused");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED,
                    ((SubscribeReject) reject.payload()).getCode(),
                    "refused on ROLES, by the gate over its inputs");
            final String message = ((SubscribeReject) reject.payload()).getMessage();
            assertFalse(message.contains(RefusingPullPlugin.SECRET_TABLE_ID),
                    "a table this session cannot read must not be named: " + message);
            assertFalse(message.contains(RefusingPullPlugin.REASON),
                    "nor may the reason, which says what shape it is: " + message);
            assertEquals("not entitled to " + VIRTUAL_OVER_SECRET, message,
                    "and it is word for word what a refusal of the view's own gate says");
            assertEquals(0, RefusingPullPlugin.ASKED.get(),
                    "the source is not even asked about a scope this session may not read");
        } finally {
            session.close();
        }
    }

    /** A direct subscribe to the role-gated table is refused on ROLES, before any of this runs. */
    @Test
    void rolesStillGateTheTable() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            handshake(client, session);
            subscribe(session, SUB, RefusingPullPlugin.SECRET_TABLE_ID, "id", "allowed");

            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SUB, AWAIT_MS);
            assertNotNull(reject);
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED,
                    ((SubscribeReject) reject.payload()).getCode(),
                    "§6's other half: the scope seam never replaces the role check");
            assertNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, SUB, 200), "and nothing was served");
        } finally {
            session.close();
        }
    }
}
