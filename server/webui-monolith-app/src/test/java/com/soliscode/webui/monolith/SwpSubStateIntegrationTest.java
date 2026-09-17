package com.soliscode.webui.monolith;

import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.v1.Hello;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.ProtocolVersion;
import com.soliscode.webui.protocol.v1.SortDir;
import com.soliscode.webui.protocol.v1.SortKey;
import com.soliscode.webui.protocol.v1.SubState;
import com.soliscode.webui.protocol.v1.Subscribe;
import com.soliscode.webui.protocol.v1.Viewport;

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
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpSubStateIntegrationTest {

    private static final int CUT_SUB = 41;
    private static final int SECOND_SUB = 42;
    private static final int WHOLE_SUB = 43;
    private static final int PUSH_SUB = 44;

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
        final ObjectMapper mapper = new ObjectMapper();
        final JsonNode root;
        try (InputStream in = SwpSubStateIntegrationTest.class
                .getResourceAsStream("/metadata/dev-harness.json")) {
            root = mapper.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        // 1.16 is what `mode`/`refreshMs` require; the dev-harness definition predates it.
        ((ObjectNode) root).put("metadataVersion", "1.16");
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
        final Path dir = Path.of(SwpSubStateIntegrationTest.class.getResource("/").toURI())
                .resolve("metadata");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("cut.json"), mapper.writeValueAsString(root),
                StandardCharsets.UTF_8);
        registry.add("webui.metadata.bundled", () -> "/metadata/cut.json");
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
            assertTrue(!((SubState) whole.payload()).getIncomplete(),
                    "an untruncated materialisation must clear it");
        } finally {
            session.close();
            TruncatingPullPlugin.TRUNCATE.set(true);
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
        TruncatingPullPlugin.TRUNCATE.set(false);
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
            TruncatingPullPlugin.TRUNCATE.set(true);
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
}
