/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.ActionParams;
import com.soliscode.webui.protocol.generated.v1.ActionParamsGet;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;
import com.soliscode.webui.protocol.generated.v1.Resume;
import com.soliscode.webui.protocol.generated.v1.Welcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
        private volatile Request seen;
        private volatile Answer answer = Answer.of(Map.of(), Map.of());

        @Override
        public Answer resolve(final Request request) {
            seen = request;
            return answer;
        }
    }

    private ActionParamsService bound;

    @BeforeEach
    void rememberBinding() {
        bound = ActionParamsRegistry.instance();
    }

    @AfterEach
    void restoreBinding() {
        // The registry is process-wide, so a test that binds a stub must put back what it found — not
        // null. The DEPLOYMENT binds a real servicer at startup, and clearing it would leave every
        // later test in this JVM (including this class's own end-to-end one) seeing a deployment that
        // services no action parameters, which is not what the code under test does.
        ActionParamsRegistry.bind(bound);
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
    void theServicerReceivesTheActionsTargetCommand() throws Exception {
        // The routing fact §8 turns on: a servicer resolves a plugin through the action's TARGET
        // COMMAND, so the id alone is not enough. Asserting only that "a servicer was called" left the
        // command id free to arrive blank, which routes every action to nothing.
        final StubServicer servicer = new StubServicer();
        ActionParamsRegistry.bind(servicer);
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(client, session);
            final String action = firstIndexedAction();
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_ACTION_PARAMS_GET, 0, 76L,
                    ActionParamsGet.newBuilder().setAction(action).setTableRef("prices")
                            .addSelectionKeys("SYM1").build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_ACTION_PARAMS, 5_000), "no ACTION_PARAMS");

            assertNotNull(servicer.seen, "the servicer was called");
            assertEquals(activeIndex().entry(action).commandId(), servicer.seen.commandId(),
                    "the servicer receives the action's target command");
            assertFalse(servicer.seen.commandId().isBlank(), "and it is a real command id");
            assertEquals(action, servicer.seen.actionId(), "and the wire id, unparsed, for the plugin");
            assertEquals(List.of("SYM1"), servicer.seen.selectionKeys());
        } finally {
            session.close();
        }
    }

    @Test
    void anActionThatTargetsNoCommandIsNotParameterized() throws Exception {
        // The action is REAL — it simply has no parameters, because only a command has a schema to
        // answer about. Its own code: folding it into UNKNOWN_ACTION would make one code mean
        // "absent", "hidden by entitlement" AND "not that kind of thing".
        final StubServicer servicer = new StubServicer();
        ActionParamsRegistry.bind(servicer);
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(client, session);
            final String openPanel = firstOfKind(activeIndex(), ActionIndex.TargetKind.OPEN_PANEL);
            assertNotNull(openPanel, "the bundled app declares an openPanel action");
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_ACTION_PARAMS_GET, 0, 77L,
                    ActionParamsGet.newBuilder().setAction(openPanel).build()));

            final SwpFrame reply = await(client, MsgType.MSG_TYPE_ACTION_PARAMS, 5_000);
            assertNotNull(reply, "no ACTION_PARAMS");
            assertEquals("ACTION_PARAMS_NOT_PARAMETERIZED",
                    ((ActionParams) reply.payload()).getError().getCode());
            assertNull(servicer.seen, "and no servicer is troubled with it");
        } finally {
            session.close();
        }
    }

    @Test
    void theBundledSimulatorPrefillsAnOrderFromTheSelection() throws Exception {
        // END TO END through the REAL servicer: index → target command → its source → the running
        // instance → ActionPlugin.params. Every other test here binds a stub, which proves the
        // endpoint calls A servicer; only this proves the deployment actually has one.
        final Client client = new Client();
        final Session session = connect(client);
        try {
            final Welcome welcome = hello(client, session);
            assertTrue(welcome.getCapabilitiesList().contains("action-params"),
                    "the bundled deployment services action parameters");
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_ACTION_PARAMS_GET, 0, 78L,
                    ActionParamsGet.newBuilder().setAction(firstIndexedAction())
                            .setTableRef("prices").addSelectionKeys("SYM3").build()));

            final SwpFrame reply = await(client, MsgType.MSG_TYPE_ACTION_PARAMS, 5_000);
            assertNotNull(reply, "no ACTION_PARAMS");
            final ActionParams params = (ActionParams) reply.payload();
            assertFalse(params.hasError(), "expected an answer, got " + params.getError().getCode());
            assertEquals("SYM3", params.getDefaultsMap().get("symbol").getStringValue(),
                    "the single selected row names the instrument");
            assertEquals(100L, params.getDefaultsMap().get("qty").getInt64Value(),
                    "and the plugin supplies the house lot size the client cannot know");
        } finally {
            session.close();
        }
    }

    @Test
    void anAnswerIsNotDeliveredToASessionThatHasMovedOn() throws Exception {
        // The admission — roles, the entitlement-filtered index, the ETag, the table check — is computed
        // OUTSIDE the lifecycle lock, because it is a full metadata filter and then arbitrary plugin
        // code of unbounded duration. The price of being out there is that the session can be rebound
        // and REAUTHORIZED while the servicer runs, so the answer is about a principal that is no
        // longer on the other end. Both ends of the handler are pinned to the binding generation the
        // admission was computed under; the reply below has to find nowhere to go.
        //
        // The same fence also stops the SERVICER being entered for a tenure that ended during the
        // admission itself. That window is between two statements on one thread, and the transport
        // delivers a socket's frames serially, so no test can be made to land in it deterministically —
        // it is closed by construction, not by this assertion.
        final CountDownLatch resumed = new CountDownLatch(1);
        final CountDownLatch entered = new CountDownLatch(1);
        ActionParamsRegistry.bind(request -> {
            entered.countDown();
            try {
                assertTrue(resumed.await(5, TimeUnit.SECONDS), "the test must reconnect first");
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ActionParamsService.Answer.of(Map.of("qty", 1), Map.of());
        });
        final Client first = new Client();
        final Session firstSocket = connect(first);
        final Client second = new Client();
        Session secondSocket = null;
        try {
            final Welcome welcome = hello(first, firstSocket);
            send(firstSocket, new SwpFrame(2, MsgType.MSG_TYPE_ACTION_PARAMS_GET, 0, 79L,
                    ActionParamsGet.newBuilder().setAction(firstIndexedAction()).build()));
            assertTrue(entered.await(5, TimeUnit.SECONDS), "the servicer was entered on a live tenure");

            // A reconnect: same session, new socket, roles re-evaluated — a new tenure.
            secondSocket = connect(second);
            send(secondSocket, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(16))
                    .setResume(Resume.newBuilder().setSessionToken(welcome.getResumeToken()))
                    .build()));
            // A resumed session answers RESUMED, not a fresh WELCOME — the rebind (and the role
            // re-evaluation with it) has already happened by the time this arrives.
            assertNotNull(await(second, MsgType.MSG_TYPE_RESUMED, 5_000), "no RESUMED on the reconnect");
            resumed.countDown();

            assertNull(await(first, MsgType.MSG_TYPE_ACTION_PARAMS, 1_500),
                    "the superseded socket must not be answered");
            assertNull(await(second, MsgType.MSG_TYPE_ACTION_PARAMS, 1_500),
                    "and neither must the new tenure, which never asked");
        } finally {
            firstSocket.close();
            if (secondSocket != null) {
                secondSocket.close();
            }
        }
    }

    @Test
    void aClientInALoopIsRateLimitedBeforeItCostsAMetadataFilter() throws Exception {
        // The bound the ADR asked for and slice 6 did not deliver. It is checked BEFORE the filter,
        // because everything after it is the cost it exists to bound — a bound applied later would be
        // bounding nothing. Refused rather than dropped: an unanswered request is indistinguishable
        // from a lost one.
        ActionParamsRegistry.bind(new StubServicer());
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(client, session);
            final String action = firstIndexedAction();
            final List<String> codes = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                send(session, new SwpFrame(2, MsgType.MSG_TYPE_ACTION_PARAMS_GET, 0, 80L + i,
                        ActionParamsGet.newBuilder().setAction(action).build()));
            }
            for (int i = 0; i < 12; i++) {
                final SwpFrame reply = await(client, MsgType.MSG_TYPE_ACTION_PARAMS, 5_000);
                assertNotNull(reply, "every request is answered, including a refused one");
                codes.add(((ActionParams) reply.payload()).getError().getCode());
            }

            assertTrue(codes.contains("ACTION_PARAMS_RATE_LIMITED"),
                    "a burst past the per-second budget is refused: " + codes);
            assertTrue(codes.stream().anyMatch(String::isEmpty),
                    "and the ones inside the budget are still answered: " + codes);
        } finally {
            session.close();
        }
    }

    @Test
    void anIdThatNamesNothingIsUnknownThroughTheEndpoint() throws Exception {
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
    void answersUNAVAILABLERatherThanNothingWhenNoServicerIsBound() throws Exception {
        // A well-behaved client never asks — the capability was not advertised. Answering anyway is
        // deliberate: an unanswered request is indistinguishable from a lost one, and the client
        // would sit on it until its own deadline.
        ActionParamsRegistry.bind(null);   // the deployment binds one at startup; this test is about none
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

    /**
     * A scope-qualified id the ACTIVE bundled definition really declares, TARGETING A COMMAND — the only
     * kind with server-side parameters (ADR-0029 §8). Any indexed action used to do; since the target
     * kind is now part of the answer, an `openPanel` action here would exercise a rejection path while
     * the test's name claimed it exercised the answer.
     */
    private String firstIndexedAction() {
        final ActionIndex index = activeIndex();
        final String id = commandAction(index);
        assertNotNull(id, "the bundled app declares at least one command-targeting action");
        return id;
    }

    private ActionIndex activeIndex() {
        return ActionIndex.of(metadata.active(metadata.activeAppId()).orElseThrow().json());
    }

    private static String commandAction(final ActionIndex index) {
        return firstOfKind(index, ActionIndex.TargetKind.COMMAND);
    }

    private static String firstOfKind(final ActionIndex index, final ActionIndex.TargetKind kind) {
        for (final String id : index.ids()) {
            if (index.entry(id).kind() == kind) {
                return id;
            }
        }
        return null;
    }
}
