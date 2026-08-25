package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.v1.ActionParams;
import com.soliscode.webui.protocol.v1.ActionParamsGet;
import com.soliscode.webui.protocol.v1.Hello;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.ProtocolVersion;
import com.soliscode.webui.protocol.v1.Welcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ACTION_PARAMS_GET → ACTION_PARAMS end to end (ADR-0029 §7, #148 slice 6).
 *
 * <p>This exists because the rules that matter most were reachable only through hand-built inputs. A
 * unit test can prove the classifier orders its checks correctly and that the index answers about
 * what it contains; it cannot prove that the ENDPOINT builds that index from the entitlement-filtered
 * definition, nor that the capability is advertised once a servicer exists. Both survived mutation
 * until this class existed — the pattern #146 named: a test that reconstructs the wiring pins the
 * pattern, not the wiring.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)
class SwpActionParamsIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private MetadataService metadata;

    private final SwpCodec codec = new SwpCodec();

    /** Records what it was asked, and answers with whatever the test set. */
    private static final class StubServicer implements ActionParamsService {
        private volatile ActionId.ParsedHolder seen;
        private volatile Answer answer = Answer.of(Map.of(), Map.of());

        @Override
        public Answer resolve(final com.soliscode.webui.protocol.ActionId.Parsed action,
                final String tableRef, final List<String> selectionKeys) {
            seen = new ActionId.ParsedHolder(action, tableRef, selectionKeys);
            return answer;
        }
    }

    /** A tiny carrier so the test can assert what reached the servicer. */
    private static final class ActionId {
        record ParsedHolder(com.soliscode.webui.protocol.ActionId.Parsed action, String tableRef,
                List<String> keys) { }
    }

    @AfterEach
    void unbind() {
        // The registry is process-wide; leaving a servicer bound would make every later test in this
        // JVM see a capability its own assertions do not expect.
        ActionParamsRegistry.bind(null);
    }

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

    private SwpFrame await(final Client client, final MsgType type, final long timeoutMs)
            throws InterruptedException {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            final long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            final SwpFrame frame = client.inbox.poll(Math.max(1, remaining), TimeUnit.MILLISECONDS);
            if (frame != null && frame.type() == type) {
                return frame;
            }
        }
        return null;
    }

    private Welcome hello(final Client client, final Session session) throws Exception {
        send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(16)).build()));
        final SwpFrame welcome = await(client, MsgType.MSG_TYPE_WELCOME, 5_000);
        assertNotNull(welcome, "no WELCOME");
        return (Welcome) welcome.payload();
    }

    @Test
    void advertisesTheCapabilityAndAnswersWithTheServicersDefaultsAndOptions() throws Exception {
        // The ACCEPT direction of the capability gate. Without this the advertisement could be
        // deleted outright and the only existing assertion — that it is ABSENT with no servicer —
        // would still pass: a check that cannot fail looks exactly like a check that passes.
        final StubServicer servicer = new StubServicer();
        servicer.answer = ActionParamsService.Answer.of(
                Map.of("qty", 100), Map.of("venue", List.of("LSE", "XETR")));
        ActionParamsRegistry.bind(servicer);

        final Client client = new Client();
        final Session session = connect(client);
        try {
            final Welcome welcome = hello(client, session);
            assertTrue(welcome.getCapabilitiesList().contains("action-params"),
                    "WELCOME advertises action-params once a servicer is bound");

            final String action = firstIndexedAction();
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_ACTION_PARAMS_GET, 0, 71L,
                    ActionParamsGet.newBuilder().setAction(action).build()));

            final SwpFrame reply = await(client, MsgType.MSG_TYPE_ACTION_PARAMS, 5_000);
            assertNotNull(reply, "no ACTION_PARAMS");
            assertEquals(71L, reply.correlation(), "the reply echoes the request correlation");
            final ActionParams params = (ActionParams) reply.payload();
            assertFalse(params.hasError(), "expected an answer, got " + params.getError().getCode());
            // An INTEGER default — the encoder hole that silently produced an empty FieldValue.
            assertEquals(100L, params.getDefaultsMap().get("qty").getInt64Value());
            assertEquals(List.of("LSE", "XETR"),
                    params.getOptionsMap().get("venue").getValuesList().stream()
                            .map(v -> v.getStringValue()).toList());
            assertNotNull(servicer.seen, "the servicer was called");
            assertEquals(action, com.soliscode.webui.protocol.ActionId.format(
                    servicer.seen.action().kind(), servicer.seen.action().panelId(),
                    servicer.seen.action().viewId(), servicer.seen.action().name()),
                    "the servicer receives the PARSED id, and it round-trips");
        } finally {
            session.close();
        }
    }

    @Test
    void anIdThatNamesNothingIsUnknown_throughTheEndpoint() throws Exception {
        ActionParamsRegistry.bind(new StubServicer());
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(client, session);
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_ACTION_PARAMS_GET, 0, 72L,
                    ActionParamsGet.newBuilder().setAction("view:no.such/panel#nope").build()));
            final SwpFrame reply = await(client, MsgType.MSG_TYPE_ACTION_PARAMS, 5_000);
            assertNotNull(reply, "no ACTION_PARAMS");
            assertEquals("ACTION_PARAMS_UNKNOWN_ACTION",
                    ((ActionParams) reply.payload()).getError().getCode());
        } finally {
            session.close();
        }
    }

    @Test
    void answersUNAVAILABLE_ratherThanNothing_whenNoServicerIsBound() throws Exception {
        // A well-behaved client never asks — the capability was not advertised. Answering anyway is
        // deliberate: an unanswered request is indistinguishable from a lost one, and the client
        // would sit on it until its own deadline.
        final Client client = new Client();
        final Session session = connect(client);
        try {
            final Welcome welcome = hello(client, session);
            assertFalse(welcome.getCapabilitiesList().contains("action-params"));
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_ACTION_PARAMS_GET, 0, 74L,
                    ActionParamsGet.newBuilder().setAction(firstIndexedAction()).build()));
            final SwpFrame reply = await(client, MsgType.MSG_TYPE_ACTION_PARAMS, 5_000);
            assertNotNull(reply, "an unserviceable request must still be ANSWERED");
            assertEquals("ACTION_PARAMS_UNAVAILABLE",
                    ((ActionParams) reply.payload()).getError().getCode());
        } finally {
            session.close();
        }
    }

    @Test
    void aStaleMetadataVersionIsReportedAsStale() throws Exception {
        ActionParamsRegistry.bind(new StubServicer());
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(client, session);
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_ACTION_PARAMS_GET, 0, 75L,
                    ActionParamsGet.newBuilder()
                            .setAction(firstIndexedAction())
                            .setMetadataVersion("a-version-this-server-has-never-had")
                            .build()));
            final SwpFrame reply = await(client, MsgType.MSG_TYPE_ACTION_PARAMS, 5_000);
            assertNotNull(reply, "no ACTION_PARAMS");
            assertEquals("ACTION_PARAMS_STALE_METADATA",
                    ((ActionParams) reply.payload()).getError().getCode());
        } finally {
            session.close();
        }
    }

    /** A scope-qualified id the ACTIVE bundled definition really declares. */
    private String firstIndexedAction() {
        final ActionIndex index = ActionIndex.of(
                metadata.active(metadata.activeAppId()).orElseThrow().json());
        assertTrue(index.size() > 0, "the bundled app declares at least one addressable action");
        return index.ids().iterator().next();
    }
}
