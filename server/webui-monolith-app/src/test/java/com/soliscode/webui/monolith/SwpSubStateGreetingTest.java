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
import com.fasterxml.jackson.databind.node.ObjectNode;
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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A subscription joining an ALREADY-materialised scope is greeted with its data state (ADR-0035 §4).
 *
 * <p>The half a transitions-only path cannot cover, and the reason it needs its own fixture: with a
 * cadence, the next refresh would deliver the state anyway a moment later, so a test against the
 * bundled 1s-refresh table would pass with the greeting deleted. Here the table is published with
 * {@code refreshMs: 0} — ONE materialisation, ever — so after the first subscription has seen its
 * state there are no further transitions at all. Anything the second subscription learns, it learns
 * because it was greeted.
 *
 * <p>The definition is the bundled demo-system one with that single value changed, read and patched
 * rather than copied: a second copy of an Application Definition in test resources is a thing that
 * drifts from the first.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpSubStateGreetingTest {

    /** The patched definition, written onto the test classpath before the context starts. */
    private static final String ONE_SHOT_RESOURCE = "/metadata/threads-oneshot.json";

    private static final int FIRST_SUB = 51;
    private static final int SECOND_SUB = 52;

    @LocalServerPort
    private int port;

    private final SwpCodec codec = new SwpCodec();

    @DynamicPropertySource
    static void bundleTheOneShotDefinition(final DynamicPropertyRegistry registry) throws Exception {
        // Generated, not committed: the served-table set is frozen at BOOT (ServedSourceTables is
        // derived once), so a later publish cannot introduce the pull table — it has to be the
        // bundled definition. Writing it here keeps it a patch of the real one instead of a second
        // copy that drifts.
        final Path target = Path.of(
                SwpSubStateGreetingTest.class.getResource("/").toURI()).resolve("metadata");
        Files.createDirectories(target);
        Files.writeString(target.resolve("threads-oneshot.json"), oneShotThreadsDefinition(),
                StandardCharsets.UTF_8);
        registry.add("webui.metadata.bundled", () -> ONE_SHOT_RESOURCE);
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

    /** The bundled demo-system definition with the threads table's cadence removed (one-shot). */
    private static String oneShotThreadsDefinition() throws Exception {
        final ObjectMapper mapper = new ObjectMapper();
        final JsonNode root;
        try (InputStream in = SwpSubStateGreetingTest.class
                .getResourceAsStream("/metadata/demo-system.json")) {
            root = mapper.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        for (final JsonNode table : root.path("tables")) {
            if ("threads".equals(table.path("id").asText())) {
                ((ObjectNode) table).put("refreshMs", 0);
            }
        }
        return mapper.writeValueAsString(root);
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

    private void subscribeThreads(final Session session, final int subId) throws Exception {
        send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0,
                Subscribe.newBuilder().setTableRef("threads")
                        .putParams("pid", FieldValue.newBuilder()
                                .setInt64Value(ProcessHandle.current().pid()).build())
                        .addSort(SortKey.newBuilder().setColumn("tid").setDir(SortDir.SORT_DIR_ASC))
                        .setViewport(Viewport.newBuilder().setFirst(0).setLast(9))
                        .setCadenceMs(100).build()));
    }

    /** True once {@code subId} has been told a state with nothing in flight. */
    private boolean awaitIdle(final Client client, final int subId, final long timeoutMs)
            throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final SwpFrame frame = await(client, MsgType.MSG_TYPE_SUB_STATE, subId,
                    Math.max(1, (deadline - System.nanoTime()) / 1_000_000L));
            if (frame == null) {
                return false;
            }
            if (!((SubState) frame.payload()).getRefreshing()) {
                return true;
            }
        }
        return false;
    }

    @Test
    void aSubscriptionJoiningAMaterialisedScopeIsGreetedWithItsState() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(19)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 0, 10_000), "no WELCOME");

            subscribeThreads(session, FIRST_SUB);
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, FIRST_SUB, 15_000),
                    "no SUBSCRIBED for the first subscription");
            // Wait for the materialisation to FINISH, not merely to start. The first frame says
            // `refreshing`, and a read that is still in flight when the second subscription arrives
            // would deliver ITS end-of-refresh transition to both — which is how this test passed
            // with the greeting deleted, until it waited for the right frame.
            assertTrue(awaitIdle(client, FIRST_SUB, 30_000),
                    "the scope never finished materialising");

            // The scope is materialised and will never refresh again. A second subscription on it has
            // no transition left to learn from — a source that is already truncated (or already
            // finished) reports nothing further, which is exactly how a transitions-only signal leaves
            // a client believing the default forever.
            subscribeThreads(session, SECOND_SUB);
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, SECOND_SUB, 15_000),
                    "no SUBSCRIBED for the second subscription");

            assertNotNull(await(client, MsgType.MSG_TYPE_SUB_STATE, SECOND_SUB, 10_000),
                    "a subscription joining a materialised scope must be told its state");
        } finally {
            session.close();
        }
    }
}
