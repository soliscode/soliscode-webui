package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.CloseReason;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;
import jakarta.websocket.WebSocketContainer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.v1.Error;
import com.soliscode.webui.protocol.v1.ErrorCode;
import com.soliscode.webui.protocol.v1.Hello;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.Ping;
import com.soliscode.webui.protocol.v1.ProtocolVersion;
import com.soliscode.webui.protocol.v1.Resume;
import com.soliscode.webui.protocol.v1.Subscribe;
import com.soliscode.webui.protocol.v1.SubscribeReject;
import com.soliscode.webui.protocol.v1.SubscribeRejectCode;
import com.soliscode.webui.protocol.v1.TokenRefresh;
import com.soliscode.webui.protocol.v1.Viewport;
import com.soliscode.webui.protocol.v1.Welcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Security integration suite (M2 task 9 AC): real OIDC handshake against the in-process mock IdP. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SwpAuthIntegrationTest {

    private static final String ISSUER = "https://idp.test/realms/webui";
    private static final String AUDIENCE = "webui-api";
    private static final MockOidc IDP = createIdp();

    @LocalServerPort
    private int port;

    private final SwpCodec codec = new SwpCodec();

    private static MockOidc createIdp() {
        try {
            return new MockOidc(ISSUER);
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void oidcProperties(final DynamicPropertyRegistry registry) {
        registry.add("webui.oidc.issuer", () -> ISSUER);
        registry.add("webui.oidc.audience", () -> AUDIENCE);
        registry.add("webui.oidc.jwks-uri", () -> jwks());
        // Gate the market-data table on `trader` so a downgrade to `viewer` de-entitles an active sub (#100).
        registry.add("webui.rbac.tables." + MarketDataBackend.TABLE_REF, () -> "trader");
    }

    private static String jwks() {
        try {
            return IDP.jwksUri().toString();
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stopIdp() {
        IDP.close();
    }

    private final class Client extends Endpoint {
        private final BlockingQueue<SwpFrame> inbox = new LinkedBlockingQueue<>();
        private final CountDownLatch closed = new CountDownLatch(1);

        @Override
        public void onOpen(final Session session, final EndpointConfig config) {
            session.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) buf -> {
                final byte[] bytes = new byte[buf.remaining()];
                buf.get(bytes);
                inbox.add(codec.decodeProto(bytes));
            });
        }

        @Override
        public void onClose(final Session session, final CloseReason reason) {
            closed.countDown();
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
            final SwpFrame frame = client.inbox.poll(
                    Math.max(1, (deadline - System.nanoTime()) / 1_000_000L), TimeUnit.MILLISECONDS);
            if (frame != null && frame.type() == type) {
                return frame;
            }
        }
        return null;
    }

    private String token(final List<String> roles, final Instant expiry) throws Exception {
        return IDP.mint("u-1", "trader", roles, AUDIENCE, expiry);
    }

    private void hello(final Session session, final String accessToken) throws Exception {
        send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                Hello.newBuilder().setToken(accessToken)
                        .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
    }

    @Test
    void aValidTokenCompletesTheHandshake() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 5_000), "valid token should WELCOME");
        } finally {
            session.close();
        }
    }

    @Test
    void anInvalidTokenIsRejectedAndClosed() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session, "not-a-jwt");
            final SwpFrame err = await(client, MsgType.MSG_TYPE_ERROR, 5_000);
            assertNotNull(err, "expected ERROR");
            assertEquals(ErrorCode.ERROR_CODE_UNAUTHENTICATED, ((Error) err.payload()).getCode());
            assertTrue(client.closed.await(5, TimeUnit.SECONDS), "connection should close");
        } finally {
            session.close();
        }
    }

    @Test
    void anExpiredTokenIsRejected() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session, token(List.of("trader"), Instant.now().minus(Duration.ofMinutes(1))));
            assertNotNull(await(client, MsgType.MSG_TYPE_ERROR, 5_000), "expired token should ERROR");
            assertTrue(client.closed.await(5, TimeUnit.SECONDS), "connection should close");
        } finally {
            session.close();
        }
    }

    @Test
    void anUnsupportedProtocolMajorIsRejectedAndClosed() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            // A valid token, but a future protocol major the server cannot speak.
            send(session, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder()
                    .setToken(token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))))
                    .setProto(ProtocolVersion.newBuilder().setMajor(2).setMinor(0)).build()));
            final SwpFrame err = await(client, MsgType.MSG_TYPE_ERROR, 5_000);
            assertNotNull(err, "expected ERROR");
            assertEquals(ErrorCode.ERROR_CODE_UNSUPPORTED_VERSION, ((Error) err.payload()).getCode());
            assertTrue(client.closed.await(5, TimeUnit.SECONDS), "connection should close");
        } finally {
            session.close();
        }
    }

    @Test
    void tokenRefreshKeepsAValidSessionAliveButClosesOnABadToken() throws Exception {
        final Client live = new Client();
        final Session liveSession = connect(live);
        try {
            hello(liveSession, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            assertNotNull(await(live, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            send(liveSession, new SwpFrame(2, MsgType.MSG_TYPE_TOKEN_REFRESH, 0, 0,
                    TokenRefresh.newBuilder()
                            .setToken(token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(10))))
                            .build()));
            // Session stays alive: a PING still gets a PONG after the refresh.
            send(liveSession, SwpFrame.of(3, MsgType.MSG_TYPE_PING, Ping.newBuilder().setTs(1L).build()));
            assertNotNull(await(live, MsgType.MSG_TYPE_PONG, 5_000), "session should survive refresh");
        } finally {
            liveSession.close();
        }

        final Client bad = new Client();
        final Session badSession = connect(bad);
        try {
            hello(badSession, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            assertNotNull(await(bad, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            send(badSession, new SwpFrame(2, MsgType.MSG_TYPE_TOKEN_REFRESH, 0, 0,
                    TokenRefresh.newBuilder().setToken("expired-or-garbage").build()));
            assertNotNull(await(bad, MsgType.MSG_TYPE_ERROR, 5_000), "bad refresh should ERROR");
            assertTrue(bad.closed.await(5, TimeUnit.SECONDS), "bad refresh should close");
        } finally {
            badSession.close();
        }
    }

    @Test
    void aRoleChangeOnTokenRefreshNudgesAMetadataReFetch() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            // Refresh with a DIFFERENT role set → the session's entitlement-filtered metadata may now differ,
            // so the server pushes a same-version METADATA_UPDATE nudge to re-fetch (#68).
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_TOKEN_REFRESH, 0, 0,
                    TokenRefresh.newBuilder()
                            .setToken(token(List.of("viewer"), Instant.now().plus(Duration.ofMinutes(10))))
                            .build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_METADATA_UPDATE, 5_000),
                    "a role-set change should nudge a metadata re-fetch");
        } finally {
            session.close();
        }
    }

    @Test
    void aRoleDowngradeDropsAnActiveSubscriptionTheNewRolesNoLongerEntitle() throws Exception {
        // #100: a mid-session downgrade must stop an active subscription authorized under the old roles.
        final Client client = new Client();
        final Session session = connect(client);
        final int subId = 7;
        try {
            hello(session, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            // Subscribe to the trader-gated table while entitled. A small viewport keeps the initial delta
            // within the raw client's default WS message buffer (the sim streams the full book otherwise).
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0,
                    Subscribe.newBuilder().setTableRef(MarketDataBackend.TABLE_REF)
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9)).build()));
            final SwpFrame subscribed = await(client, MsgType.MSG_TYPE_SUBSCRIBED, 5_000);
            assertNotNull(subscribed, "no SUBSCRIBED");
            assertEquals(subId, subscribed.subId());
            // Downgrade: refresh to a token WITHOUT `trader`. The active sub is no longer entitled.
            send(session, new SwpFrame(3, MsgType.MSG_TYPE_TOKEN_REFRESH, 0, 0,
                    TokenRefresh.newBuilder()
                            .setToken(token(List.of("viewer"), Instant.now().plus(Duration.ofMinutes(10))))
                            .build()));
            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
            assertNotNull(reject, "the de-entitled sub should be dropped with an unsolicited reject");
            assertEquals(subId, reject.subId(), "the reject targets the de-entitled sub");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED,
                    ((SubscribeReject) reject.payload()).getCode());
            // No DELTA follows the terminal reject on that sub (deregistered before the reject was sent).
            assertNull(await(client, MsgType.MSG_TYPE_DELTA, 500),
                    "no delta may stream after the unauthorized drop");
        } finally {
            session.close();
        }
    }

    @Test
    void aDowngradedReconnectDoesNotReplayANowForbiddenSubscription() throws Exception {
        // #100: a role downgrade arriving on RESUME must drop the forbidden sub BEFORE the replay, so it is
        // neither continued nor replayed from the resume buffer.
        final int subId = 7;
        final String resumeToken;
        final Client first = new Client();
        final Session firstSocket = connect(first);
        try {
            hello(firstSocket, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            final SwpFrame welcome = await(first, MsgType.MSG_TYPE_WELCOME, 5_000);
            assertNotNull(welcome, "no WELCOME");
            resumeToken = ((Welcome) welcome.payload()).getResumeToken();
            send(firstSocket, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0,
                    Subscribe.newBuilder().setTableRef(MarketDataBackend.TABLE_REF)
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9)).build()));
            assertNotNull(await(first, MsgType.MSG_TYPE_SUBSCRIBED, 5_000), "no SUBSCRIBED");
        } finally {
            firstSocket.close(); // detach — the session is retained for a reconnect
        }

        // Reconnect presenting a DOWNGRADED token (viewer, no longer entitled to the trader-gated table).
        final Client second = new Client();
        final Session secondSocket = connect(second);
        try {
            send(secondSocket, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder()
                    .setToken(token(List.of("viewer"), Instant.now().plus(Duration.ofMinutes(10))))
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2))
                    .setResume(Resume.newBuilder().setSessionToken(resumeToken).setControlSeq(0))
                    .build()));
            final SwpFrame reject = await(second, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
            assertNotNull(reject, "the forbidden sub should be dropped on the downgraded resume");
            assertEquals(subId, reject.subId(), "the reject targets the forbidden sub");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED,
                    ((SubscribeReject) reject.payload()).getCode());
            // The resume still completes (RESUMED), and the forbidden sub is NOT replayed as a stream.
            assertNotNull(await(second, MsgType.MSG_TYPE_RESUMED, 5_000), "resume should still complete");
            assertNull(await(second, MsgType.MSG_TYPE_DELTA, 500),
                    "the forbidden sub must not be replayed from the resume buffer");
        } finally {
            secondSocket.close();
        }
    }
}
