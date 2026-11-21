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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.ActionParams;
import com.soliscode.webui.protocol.generated.v1.ActionParamsGet;
import com.soliscode.webui.protocol.generated.v1.Error;
import com.soliscode.webui.protocol.generated.v1.ErrorCode;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Ping;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;
import com.soliscode.webui.protocol.generated.v1.Resume;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.SubscribeReject;
import com.soliscode.webui.protocol.generated.v1.SubscribeRejectCode;
import com.soliscode.webui.protocol.generated.v1.TokenRefresh;
import com.soliscode.webui.protocol.generated.v1.Viewport;
import com.soliscode.webui.protocol.generated.v1.Welcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Security integration suite (M2 task 9 AC): real OIDC handshake against the in-process mock IdP.
 *
 * <p><strong>No {@code @DirtiesContext}, deliberately</strong>, although the #233 tests below call
 * {@code publishAndNotify} and so mutate this context's {@code MetadataService}. The argument is the one
 * {@code SwpSubStateIntegrationTest} spells out for itself: this class's context key includes its own
 * {@code webui.metadata.bundled} path, which no other class sets, so no later class can inherit the
 * spliced definition — which is why {@code SwpVirtualTableIntegrationTest}, which republishes into the
 * SHARED default context, carries {@code AFTER_CLASS} and this does not. Each republishing test also puts
 * the baseline document back in a {@code finally}, so the other tests here are order-independent.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SwpAuthIntegrationTest {

    private static final String ISSUER = "https://idp.test/realms/webui";
    private static final String AUDIENCE = "webui-api";
    private static final MockOidc IDP = createIdp();

    /**
     * A param-less VIRTUAL table over the {@code trader}-gated source — the laundering shape (#203).
     *
     * <p>Declares no {@code requiredRoles} of its own, so its gate is entirely its input's. Param-less
     * on purpose: that is what makes its contract's {@code reached} set empty, which is the case a
     * gate written over {@code reached} would have missed and the one a subscription has to be
     * REMEMBERED for to be re-checked on a downgrade.
     */
    private static final String DERIVED_VIEW = "prices-view";

    /**
     * A virtual table over the same gated source that DOES declare a requirement of its own.
     *
     * <p>Re-pointing {@link #DERIVED_VIEW} at this one changes what the subscription reads without
     * changing its output schema or its scope contract — the shape #233 is about.
     */
    private static final String GATED_VIEW = "prices-gated";

    /** A GLOBAL action from the bundled document: it belongs to no view, so the ref check stands alone. */
    private static final String GLOBAL_ACTION = "global:#open-watchlist";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Bumped per republish: {@code MetadataValidator} refuses a version whose content has changed. */
    private static final AtomicInteger VERSIONS = new AtomicInteger();

    @LocalServerPort
    private int port;

    @Autowired
    private MetadataService metadata;

    @Autowired
    private io.micrometer.core.instrument.MeterRegistry meters;

    @Autowired
    private AuthFailureLedger ledger;

    @Autowired
    private javax.sql.DataSource dataSource;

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
        registry.add("webui.metadata.bundled", SwpAuthIntegrationTest::spliceDerivedView);
    }

    /**
     * The bundled document plus {@link #DERIVED_VIEW}, written beside it and pointed at.
     *
     * <p>The document is spliced rather than edited in place because the dev-harness app is what every
     * other suite in this module boots, and a virtual table added there would change all of them. The
     * gate under test is config-driven ({@code webui.rbac.tables.prices}), so the table it gates needs
     * no document change — only something that READS it needs to exist.
     */
    private static String spliceDerivedView() {
        try {
            final Path dir = Path.of(SwpAuthIntegrationTest.class.getResource("/").toURI())
                    .resolve("metadata");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("auth.json"), document(MarketDataBackend.TABLE_REF, false),
                    StandardCharsets.UTF_8);
            return "/metadata/auth.json";
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The bundled document plus two param-less virtual tables over the {@code trader}-gated source.
     *
     * <p>{@link #DERIVED_VIEW} reads {@code viewInput} — the SOURCE in the baseline, and
     * {@link #GATED_VIEW} in the re-pointed variant. {@code GATED_VIEW} is a {@code filter} too, so the
     * output schema is identical either way, and since neither table declares params their contracts
     * compare EQUAL: no fence driven by SHAPE notices the re-point. One driven by INPUTS does, since #233
     * — a table whose input set moved gets a fresh output, and its subscribers are fenced STALE, detached
     * ones included. So the re-point has two observers, that fence and the re-authorization; only the
     * POLICY edge ({@code gateTheSource}) leaves the re-authorization alone (#258).
     *
     * @param gateTheSource adds a DOCUMENT requirement to the source itself, which changes the POLICY
     *                      while leaving every contract untouched — the other activation edge
     */
    private static String document(final String viewInput, final boolean gateTheSource) {
        try {
            final JsonNode root;
            try (InputStream in = SwpAuthIntegrationTest.class
                    .getResourceAsStream("/metadata/dev-harness.json")) {
                root = MAPPER.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
            if (gateTheSource) {
                for (final JsonNode table : root.path("tables")) {
                    if (MarketDataBackend.TABLE_REF.equals(table.path("id").asText(""))) {
                        ((ObjectNode) table).putArray("requiredRoles").add("ops");
                    }
                }
            }
            virtualFilter((ArrayNode) root.path("tables"), GATED_VIEW,
                    MarketDataBackend.TABLE_REF).putArray("requiredRoles").add("ops");
            virtualFilter((ArrayNode) root.path("tables"), DERIVED_VIEW, viewInput);
            // A published version is IMMUTABLE, so every variant — including each restore of the
            // baseline — publishes under its own.
            ((ObjectNode) root.path("app")).put("version", "0.1." + VERSIONS.incrementAndGet());
            return MAPPER.writeValueAsString(root);
        } catch (final Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A param-less virtual table that filters {@code input} and so has {@code input}'s exact schema. */
    private static ObjectNode virtualFilter(final ArrayNode tables, final String id,
            final String input) {
        final ObjectNode view = tables.addObject();
        view.put("id", id);
        view.put("type", "virtual");
        view.putArray("key").add("symbol");
        final ObjectNode filter = view.putArray("pipeline").addObject();
        filter.put("op", "filter");
        filter.put("input", input);
        filter.put("expr", "symbol != \"\"");
        return view;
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
        private volatile CloseReason closeReason;

        /**
         * Every frame, in arrival order, kept ALONGSIDE the queue.
         *
         * <p>{@link #await} consumes what it polls and DISCARDS what does not match, so the queue cannot
         * answer "did a DELTA arrive before the reject?" — by the time it has found the reject, anything
         * that preceded it is gone. A #233 test asserts exactly that absence, and asserting it against
         * the queue would have proved only that nothing arrived AFTERWARDS.
         *
         * <p>Appended by the WebSocket receive thread, so READ IT ONLY THROUGH {@link #seenSnapshot}. The
         * synchronized wrapper makes each call atomic, not a sequence of calls and not iteration: an
         * `indexOf` + `subList(...).stream()` on the live list threw ConcurrentModificationException when a
         * frame arrived in between (#256).
         */
        private final List<SwpFrame> seen = Collections.synchronizedList(new ArrayList<>());

        /** Every frame received so far, copied under the list's own lock. */
        List<SwpFrame> seenSnapshot() {
            synchronized (seen) {
                return List.copyOf(seen);
            }
        }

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

        @Override
        public void onClose(final Session session, final CloseReason reason) {
            closeReason = reason;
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

    /**
     * A token's {@code typ} is reported by the validator BEFORE its signature is checked, so this text is
     * the client's — CR/LF included, since the header is JSON and JSON escapes them (#264). The line must
     * carry it escaped, as one line; asserting the marker arrived keeps the test from passing on a line
     * that simply never mentioned it.
     */
    @Test
    void aRejectedHelloLogsTheClientsTextEscapedOnOneLine() throws Exception {
        final String header = "{\"alg\":\"RS256\",\"typ\":\"x\\r\\nFORGED-LINE level=ERROR\"}";
        final String forged = b64(header) + "." + b64("{\"sub\":\"u-1\"}") + "." + b64("sig");
        try (CapturedLog captured = CapturedLog.of(SwpEndpoint.class)) {
            SwpEndpoint.PRE_AUTH_LOG.reset();
            final Client client = new Client();
            final Session session = connect(client);
            try {
                hello(session, forged);
                assertNotNull(await(client, MsgType.MSG_TYPE_ERROR, 5_000), "expected ERROR");
                assertTrue(client.closed.await(5, TimeUnit.SECONDS), "connection should close");
            } finally {
                session.close();
            }
            final String line = captured.awaitLine("FORGED-LINE", 5_000);
            assertNotNull(line, "the rejection must be logged with the validator's reason: " + captured.lines());
            assertTrue(line.contains("\\u000D\\u000AFORGED-LINE"), "CR/LF escaped in place: " + line);
            // Quoted, so `level=ERROR` stays inside one value for a key=value log parser.
            assertTrue(line.contains(": \"token rejected: ") && line.endsWith(" not allowed\""),
                    "the client-influenced detail is one quoted value: " + line);
            assertTrue(line.indexOf('\r') < 0 && line.indexOf('\n') < 0, "one line, not two: " + line);
        }
    }

    /**
     * Before the handshake a frame that does not decode is refused and closed, like any other non-HELLO.
     * It used to be thrown into {@code onError}: a WARN with a stack trace per frame, and the socket left
     * open for the next one (#264).
     */
    @Test
    void anUndecodableFrameBeforeTheHandshakeClosesTheSocketWithoutAWarning() throws Exception {
        try (CapturedLog captured = CapturedLog.of(SwpEndpoint.class)) {
            final Client client = new Client();
            final Session session = connect(client);
            try {
                // Field 1, length-delimited, claiming 5 bytes and carrying none: a truncated message.
                session.getBasicRemote().sendBinary(ByteBuffer.wrap(new byte[] {0x0A, 0x05}));
                assertTrue(client.closed.await(5, TimeUnit.SECONDS), "a malformed pre-handshake frame closes");
                assertEquals(4400, client.closeReason.getCloseCode().getCode());
            } finally {
                session.close();
            }
            assertTrue(captured.lines().stream().noneMatch(l -> l.startsWith("WARN")),
                    "no WARN for a client's garbage: " + captured.lines());
        }
    }

    /**
     * Before the handshake a WELL-FORMED frame of a type this server does not know is not a HELLO either:
     * refused "expected HELLO" and closed 4400. After the handshake the same frame is answered and the
     * socket kept ({@link #unknownFrameTypesAreAnsweredAndNeverCountTowardsAClose}); a stranger gets no
     * such courtesy.
     */
    @Test
    void anUnknownFrameTypeBeforeTheHandshakeIsRefusedAsNotAHello() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            final byte[] unknown = com.soliscode.webui.protocol.generated.v1.Frame.newBuilder()
                    .setSeq(1).setTypeValue(9_999).setCorrelation(7).build().toByteArray();
            session.getBasicRemote().sendBinary(ByteBuffer.wrap(unknown));
            assertTrue(client.closed.await(5, TimeUnit.SECONDS), "an unknown pre-handshake frame closes");
            assertEquals(4400, client.closeReason.getCloseCode().getCode());
            assertEquals("expected HELLO", client.closeReason.getReasonPhrase());
        } finally {
            session.close();
        }
    }

    /**
     * A refused HELLO while no auth-failure ledger is registered (the startup and shutdown windows) is
     * still answered and closed 4401: the ledger counts refusals, it does not make them.
     */
    @Test
    void aRefusedHelloWithNoLedgerIsStillRefused() throws Exception {
        AuthFailureLedger.registerForTest(null);
        try {
            final Client client = new Client();
            final Session session = connect(client);
            try {
                hello(session, "not-a-jwt");
                final SwpFrame err = await(client, MsgType.MSG_TYPE_ERROR, 5_000);
                assertNotNull(err, "expected ERROR");
                assertEquals(ErrorCode.ERROR_CODE_UNAUTHENTICATED, ((Error) err.payload()).getCode());
                assertTrue(client.closed.await(5, TimeUnit.SECONDS), "connection should close");
                assertEquals(4401, client.closeReason.getCloseCode().getCode());
            } finally {
                session.close();
            }
        } finally {
            AuthFailureLedger.registerForTest(ledger);
        }
    }

    /**
     * After the handshake a frame that does not decode is answered {@code ERROR{MALFORMED}}, and the
     * {@code MALFORMED_FRAME_LIMIT}th closes the socket 4400 (gateway.md §Inbound path). Measured before
     * the change: each one reached {@code onError} as a WARN with a stack trace, the socket left open for
     * the next (#267). Each ERROR arriving proves the frame before it did not close the socket, so no
     * wait for an absence is needed.
     */
    @Test
    void malformedFramesAfterTheHandshakeAreAnsweredAndTheLimitClosesWithOneLine() throws Exception {
        try (CapturedLog captured = CapturedLog.of(SwpEndpoint.class)) {
            final Client client = new Client();
            final Session session = connect(client);
            try {
                hello(session, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
                assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
                final byte[] truncated = {0x0A, 0x05};
                for (int i = 1; i < SwpEndpoint.MALFORMED_FRAME_LIMIT; i++) {
                    session.getBasicRemote().sendBinary(ByteBuffer.wrap(truncated));
                    final SwpFrame err = await(client, MsgType.MSG_TYPE_ERROR, 5_000);
                    assertNotNull(err, "malformed frame " + i + " is answered, not dropped");
                    assertEquals(ErrorCode.ERROR_CODE_MALFORMED, ((Error) err.payload()).getCode());
                    assertEquals(0L, err.correlation(), "a frame that did not decode names no request");
                }
                session.getBasicRemote().sendBinary(ByteBuffer.wrap(truncated));
                assertTrue(client.closed.await(5, TimeUnit.SECONDS), "the limit closes the socket");
                assertEquals(4400, client.closeReason.getCloseCode().getCode());
            } finally {
                session.close();
            }
            // The logger is shared by every socket in this context: a budgeted pre-handshake line from an
            // earlier test's socket may land late, and this authenticated socket cannot write one.
            assertEquals(List.of("INFO SWP closing (4400): malformed frames"),
                    captured.lines().stream().filter(l -> !l.contains("before handshake")).toList(),
                    "one line for the socket, no WARN, no stack trace, nothing per reply");
        }
    }

    /**
     * A well-formed frame of a type this server does not know is NOT malformed: doc 08 §Versioning
     * answers it {@code ERROR{UNSUPPORTED_TYPE}} with its correlation and keeps the socket open, however
     * many arrive — a newer minor's client must not be closed for using it (#267 review).
     */
    @Test
    void unknownFrameTypesAreAnsweredAndNeverCountTowardsAClose() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            for (int i = 1; i <= SwpEndpoint.MALFORMED_FRAME_LIMIT + 1; i++) {
                final byte[] unknown = com.soliscode.webui.protocol.generated.v1.Frame.newBuilder()
                        .setSeq(i).setTypeValue(9_999).setCorrelation(100 + i).build().toByteArray();
                session.getBasicRemote().sendBinary(ByteBuffer.wrap(unknown));
                final SwpFrame err = await(client, MsgType.MSG_TYPE_ERROR, 5_000);
                assertNotNull(err, "unknown frame " + i + " is answered");
                assertEquals(ErrorCode.ERROR_CODE_UNSUPPORTED_TYPE, ((Error) err.payload()).getCode());
                assertEquals(100L + i, err.correlation(), "the reply names the request it answers");
            }
            send(session, SwpFrame.of(50, MsgType.MSG_TYPE_PING, Ping.newBuilder().setTs(1).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_PONG, 5_000), "the socket is still open");
        } finally {
            session.close();
        }
    }

    /**
     * An authenticated client dropping its TCP connection (no close frame) is Tomcat's EOF to
     * {@code onError}: one INFO line and no stack trace, as before the handshake. It was a WARN with a
     * stack per disconnect, for any client or any laptop going to sleep (#267 review).
     */
    @Test
    void anAuthenticatedConnectionDroppedCostsOneLineAndNoStackTrace() throws Exception {
        try (CapturedLog captured = CapturedLog.of(SwpEndpoint.class)) {
            try (java.net.Socket raw = new java.net.Socket("localhost", port)) {
                raw.getOutputStream().write(("GET /swp HTTP/1.1\r\nHost: localhost:" + port
                        + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                final byte[] hello = codec.encodeProto(SwpFrame.of(1, MsgType.MSG_TYPE_HELLO,
                        Hello.newBuilder().setToken(token(List.of("trader"), Instant.now().plusSeconds(300)))
                                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
                raw.getOutputStream().write(maskedBinaryFrame(hello));
                raw.getOutputStream().flush();
                final java.io.InputStream in = raw.getInputStream();
                final String response = readHttpHead(in);
                assertTrue(response.startsWith("HTTP/1.1 101"), "the upgrade completes: " + response);
                assertEquals(0x82, in.read(), "a binary frame back — the WELCOME, so the handshake is done");
            } // closed here, with no WebSocket close frame
            final String line = captured.awaitLine("SWP error: ", 5_000);   // not "... before handshake"
            assertNotNull(line, "the drop is logged: " + captured.lines());
            assertTrue(line.startsWith("INFO SWP error: "), "INFO, no stack: " + line);
            assertTrue(captured.lines().stream().noneMatch(l -> l.startsWith("WARN")), captured.lines().toString());
        }
    }

    /** A client-to-server WebSocket frame: FIN + binary, masked as RFC 6455 requires of a client. */
    private static byte[] maskedBinaryFrame(final byte[] payload) {
        final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(0x82);
        if (payload.length < 126) {
            out.write(0x80 | payload.length);
        } else {
            out.write(0x80 | 126);
            out.write(payload.length >>> 8);
            out.write(payload.length & 0xFF);
        }
        final byte[] mask = {1, 2, 3, 4};
        out.writeBytes(mask);
        for (int i = 0; i < payload.length; i++) {
            out.write(payload[i] ^ mask[i % 4]);
        }
        return out.toByteArray();
    }

    /** The upgrade response's head, up to and including its blank line. */
    private static String readHttpHead(final java.io.InputStream in) throws java.io.IOException {
        final StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            final int b = in.read();
            if (b < 0) {
                break;
            }
            head.append((char) b);
        }
        return head.toString();
    }

    /**
     * A refusal before the handshake costs one log line, and the lines share a JVM-wide budget (20 a
     * minute): anyone can open sockets, so without it the log's volume is theirs (#264). Pins the WIRING:
     * drop the budget from {@code close()} and 22 lines arrive here; drop the carried count and the line
     * after the window ends (moved on by {@code useClock}) does not say "2 similar lines suppressed".
     */
    @Test
    void refusalsBeforeTheHandshakeShareABoundedLogBudget() throws Exception {
        final AtomicLong clock = new AtomicLong();
        try (CapturedLog captured = CapturedLog.of(SwpEndpoint.class)) {
            SwpEndpoint.PRE_AUTH_LOG.useClock(clock::get);
            for (int i = 0; i < 22; i++) {
                final Client client = new Client();
                final Session session = connect(client);
                try {
                    hello(session, "not-a-jwt-" + i);
                    assertTrue(client.closed.await(5, TimeUnit.SECONDS), "refusal " + i + " should close");
                } finally {
                    session.close();
                }
            }
            // No wait needed: the server logs inside close() BEFORE closing the socket, so every refusal's
            // decision was made by the time its client saw the close.
            final long refusals = captured.lines().stream().filter(l -> l.contains("before handshake")).count();
            assertEquals(20, refusals, "22 refusals, 20 lines: " + captured.lines());

            // The window ends; the next line admitted says what the last one dropped.
            clock.addAndGet(Duration.ofMinutes(1).toNanos());
            final Client client = new Client();
            final Session session = connect(client);
            try {
                hello(session, "not-a-jwt-after");
                assertTrue(client.closed.await(5, TimeUnit.SECONDS), "the next refusal should close");
            } finally {
                session.close();
            }
            final List<String> lines = captured.lines();
            assertTrue(lines.get(lines.size() - 1).endsWith("(2 similar lines suppressed)"),
                    "the dropped count rides the next line: " + lines);
        } finally {
            SwpEndpoint.PRE_AUTH_LOG.useClock(System::nanoTime);
        }
    }

    /**
     * No frame at all: complete the upgrade and drop the TCP connection. Tomcat reports the EOF to
     * {@code onError}, which logged a WARN with a full stack trace for every such connection — the
     * largest line a stranger could cost the log, and outside any budget (#264). Asserting the budgeted
     * line arrived is what keeps the absence of a WARN from passing on a run where nothing was logged.
     */
    @Test
    void aConnectionDroppedBeforeTheHandshakeCostsOneBudgetedLineAndNoStackTrace() throws Exception {
        try (CapturedLog captured = CapturedLog.of(SwpEndpoint.class)) {
            SwpEndpoint.PRE_AUTH_LOG.reset();
            try (java.net.Socket raw = new java.net.Socket("localhost", port)) {
                raw.getOutputStream().write(("GET /swp HTTP/1.1\r\nHost: localhost:" + port
                        + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                raw.getOutputStream().flush();
                final byte[] status = raw.getInputStream().readNBytes(12);
                assertEquals("HTTP/1.1 101", new String(status, StandardCharsets.US_ASCII),
                        "the upgrade must complete, so the endpoint is really open");
            } // closed here, with no WebSocket close frame
            assertNotNull(captured.awaitLine("SWP error before handshake", 5_000),
                    "the drop is logged once, budgeted: " + captured.lines());
            assertTrue(captured.lines().stream().noneMatch(l -> l.startsWith("WARN")),
                    "no WARN, no stack trace, for a stranger's dropped socket: " + captured.lines());
        }
    }

    // ── ADR-0044: failures are counted at once and audited per window (HELLO) or per event (refresh) ──
    // This class owns its context (its own webui.metadata.bundled), so `ledger` IS the live ledger and
    // these meters are the endpoint's — ADR-0044 D5's rule for any IT that asserts them.

    private double meter(final String name, final String... tags) {
        final io.micrometer.core.instrument.Counter counter = meters.find(name).tags(tags).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private int auditRows(final String action) {
        return new org.springframework.jdbc.core.JdbcTemplate(dataSource)
                .queryForObject("SELECT COUNT(*) FROM audit_event WHERE action = ?", Integer.class, action);
    }

    /**
     * This session's one {@code action} row's source address (ADR-0053): every socket here is loopback, so
     * 127.0.0.1. Scoped to the session, so an earlier test's row cannot stand in for a missing one.
     */
    private String sourceOf(final String action, final SwpFrame welcome) {
        return new org.springframework.jdbc.core.JdbcTemplate(dataSource).queryForObject(
                "SELECT source_ip FROM audit_event WHERE action = ? AND session_id = ?",
                String.class, action, ((Welcome) welcome.payload()).getSessionId());
    }

    private String newestDetail(final String action) {
        return new org.springframework.jdbc.core.JdbcTemplate(dataSource).queryForObject(
                "SELECT detail_json FROM audit_event WHERE action = ? ORDER BY server_ts DESC LIMIT 1",
                String.class, action);
    }

    @Test
    void aFailedHelloIsCountedAtOnceWithItsReasonAndAuditedInTheWindow() throws Exception {
        final double refusedBefore = meter(com.soliscode.webui.observability.Metrics.SWP_HANDSHAKE_REFUSED,
                "reason", "unauthenticated");
        final double expiredBefore = meter(com.soliscode.webui.observability.Metrics.AUTH_FAILURES,
                "phase", "hello", "reason", "expired");
        // Drain first: every failure this class caused earlier sits in the open window, and an expired
        // REFRESH there once satisfied the old `contains("expired":1)` by itself, in method-hash order.
        ledger.tick();
        final int windowsBefore = auditRows("auth.failure.window");
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session, token(List.of("trader"), Instant.now().minus(Duration.ofMinutes(1))));
            assertTrue(client.closed.await(5, TimeUnit.SECONDS), "an expired token is refused");
        } finally {
            session.close();
        }
        // Counted before the close: the client's close proves the server already decided and counted.
        assertEquals(refusedBefore + 1, meter(com.soliscode.webui.observability.Metrics.SWP_HANDSHAKE_REFUSED,
                "reason", "unauthenticated"));
        assertEquals(expiredBefore + 1, meter(com.soliscode.webui.observability.Metrics.AUTH_FAILURES,
                "phase", "hello", "reason", "expired"));
        assertEquals(windowsBefore, auditRows("auth.failure.window"), "audited at the tick, not per attempt");

        ledger.tick();
        assertEquals(windowsBefore + 1, auditRows("auth.failure.window"));
        // EXACTLY this test's failure: one expired HELLO, and no refresh phase at all.
        final com.fasterxml.jackson.databind.JsonNode window = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(newestDetail("auth.failure.window"));
        assertEquals("{\"hello\":{\"expired\":1}}", window.path("byPhase").toString(),
                "the window says what failed");
        // ...and where from: the endpoint hands the ledger its socket's address (ADR-0053 D6).
        assertEquals("127.0.0.1", window.path("sources").path("top").path(0).path("address").asText());
    }

    @Test
    void aRefusedRefreshIsAuditedOncePerSocketWithTheSessionsIdentity() throws Exception {
        ledger.tick(); // drain: the next window then holds exactly this test's refresh failure
        final int before = auditRows("auth.refresh.rejected");
        final SwpFrame welcome;
        final double countedBefore = meter(com.soliscode.webui.observability.Metrics.AUTH_FAILURES,
                "phase", "refresh", "reason", "expired");
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            welcome = await(client, MsgType.MSG_TYPE_WELCOME, 5_000);
            assertNotNull(welcome, "no WELCOME");
            final String expired = token(List.of("trader"), Instant.now().minus(Duration.ofMinutes(1)));
            // Two refusals in flight on one socket, and one audit row. This pins the PROPERTY; it does not
            // pin the endpoint's latch, which is UNCOVERED (mutation: removed, still one row — Tomcat
            // stops dispatching a closing socket's frames, so the second never reaches the endpoint).
            for (int i = 0; i < 2; i++) {
                send(session, new SwpFrame(2 + i, MsgType.MSG_TYPE_TOKEN_REFRESH, 0, 0,
                        TokenRefresh.newBuilder().setToken(expired).build()));
            }
            assertTrue(client.closed.await(5, TimeUnit.SECONDS), "a refused refresh closes the socket");
        } finally {
            session.close();
        }
        assertEquals(before + 1, auditRows("auth.refresh.rejected"), "one socket, one refresh failure");
        assertEquals(countedBefore + 1, meter(com.soliscode.webui.observability.Metrics.AUTH_FAILURES,
                "phase", "refresh", "reason", "expired"));
        final String user = new org.springframework.jdbc.core.JdbcTemplate(dataSource).queryForObject(
                "SELECT user_id FROM audit_event WHERE action = 'auth.refresh.rejected' ORDER BY server_ts DESC"
                        + " LIMIT 1", String.class);
        assertEquals("u-1", user, "a refresh failure carries the identity the session already has");
        assertEquals("127.0.0.1", sourceOf("auth.refresh.rejected", welcome), "and its socket's address (ADR-0053)");
        ledger.tick();
        final com.fasterxml.jackson.databind.JsonNode sources = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(newestDetail("auth.failure.window")).path("sources");
        assertEquals("[{\"address\":\"127.0.0.1\",\"count\":1}]", sources.path("top").toString(),
                "the refresh failure is counted against its socket's address too (ADR-0053 D6)");
    }

    @Test
    void aRefreshForAnotherSubjectIsAuditedAsAnIdentityMismatch() throws Exception {
        final int before = auditRows("auth.refresh.rejected");
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_TOKEN_REFRESH, 0, 0, TokenRefresh.newBuilder()
                    .setToken(IDP.mint("u-2", "other", List.of("trader"), AUDIENCE,
                            Instant.now().plus(Duration.ofMinutes(5))))
                    .build()));
            assertTrue(client.closed.await(5, TimeUnit.SECONDS), "a refresh for another subject closes");
        } finally {
            session.close();
        }
        assertEquals(before + 1, auditRows("auth.refresh.rejected"));
        assertTrue(newestDetail("auth.refresh.rejected").contains("identity_mismatch"),
                newestDetail("auth.refresh.rejected"));
    }

    private static String b64(final String json) {
        return java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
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
            // Names both versions, and of this server's only the major (doc 08 §Versioning, #319).
            assertEquals("unsupported protocol version 2.0: this server speaks protocol 1",
                    ((Error) err.payload()).getMessage());
            assertTrue(client.closed.await(5, TimeUnit.SECONDS), "connection should close");
            // The close reason is the client's fallback signal when the ERROR cannot be decoded, so it
            // is pinned too: the client matches this exact text.
            assertEquals("unsupported protocol version", client.closeReason.getReasonPhrase());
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
            final SwpFrame welcome = await(client, MsgType.MSG_TYPE_WELCOME, 5_000);
            assertNotNull(welcome, "no WELCOME");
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
            // The token-refresh revocation names the bound socket (ADR-0053 D5), audited before the reject.
            assertEquals("127.0.0.1", sourceOf("subscription.revoked", welcome));
        } finally {
            session.close();
        }
    }

    /**
     * A downgrade drops a subscription whose INPUT the new roles no longer entitle (#203).
     *
     * <p>Two guards in one frame, and neither had an assertion before this test. The sweep's conjunct
     * over the contract is one; the other is the branch that REMEMBERS the contract of a subscription
     * with no scope of its own — a param-less virtual table has an empty {@code reached} set, so
     * before #203 it fell through to "forget this one" and the sweep then had nothing but the
     * subscribed id to re-check. Dropping either leaves `prices-view` streaming to a session that has
     * just lost the role its source requires: gated at SUBSCRIBE, ungated on DOWNGRADE, which is the
     * drift the one-method composite exists to prevent.
     *
     * <p>{@code prices-view} itself declares no roles, so every refusal here is its input's.
     */
    @Test
    void aRoleDowngradeDropsASubscriptionWhoseINPUTTheNewRolesNoLongerEntitle() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        final int subId = 11;
        try {
            hello(session, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0,
                    Subscribe.newBuilder().setTableRef(DERIVED_VIEW)
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9)).build()));
            final SwpFrame subscribed = await(client, MsgType.MSG_TYPE_SUBSCRIBED, 5_000);
            assertNotNull(subscribed, "a virtual table over a table this session MAY read is served");
            assertEquals(subId, subscribed.subId());

            send(session, new SwpFrame(3, MsgType.MSG_TYPE_TOKEN_REFRESH, 0, 0,
                    TokenRefresh.newBuilder()
                            .setToken(token(List.of("viewer"), Instant.now().plus(Duration.ofMinutes(10))))
                            .build()));
            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
            assertNotNull(reject, "the sub over a now-forbidden INPUT should be dropped");
            assertEquals(subId, reject.subId(), "the reject targets it");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED,
                    ((SubscribeReject) reject.payload()).getCode());
            assertNull(await(client, MsgType.MSG_TYPE_DELTA, 500),
                    "and no delta may stream after the drop");
        } finally {
            session.close();
        }
    }

    /** ...and it is refused at ADMISSION too, for a session that never held the input's role. */
    @Test
    void aVirtualTableOverAForbiddenInputIsRefusedAtSubscribe() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        try {
            hello(session, token(List.of("viewer"), Instant.now().plus(Duration.ofMinutes(5))));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, 12, 0,
                    Subscribe.newBuilder().setTableRef(DERIVED_VIEW)
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9)).build()));

            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
            assertNotNull(reject, "a view over a table this session may not read is refused");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED,
                    ((SubscribeReject) reject.payload()).getCode());
            assertEquals("not entitled to " + DERIVED_VIEW,
                    ((SubscribeReject) reject.payload()).getMessage(),
                    "and the message does not name the input — that would be an existence oracle");
            assertNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, 500), "nothing is served");
        } finally {
            session.close();
        }
    }

    /**
     * The same question at the ACTION_PARAMS_GET table check, which is the ONLY gate on that ref.
     *
     * <p>{@code table_ref} is client-supplied and reaches a servicer that reads rows under it. For a
     * GLOBAL action {@code ActionParamsRules.tableBelongsToAction} answers true whatever the ref is —
     * there is no view table to match it against — so resource RBAC stands alone there, and a ref
     * naming an ungated view over a gated source would be the laundering the subscribe gate refuses.
     *
     * <p>Both directions, because the deny direction alone would also pass against a gate that
     * refused everything: a `trader` gets {@code NOT_PARAMETERIZED} — the action is real, it simply
     * targets a panel — which proves the request got PAST the table check.
     */
    @Test
    void anActionParamsRequestCannotNameAViewOverAForbiddenInput() throws Exception {
        final Client denied = new Client();
        final Session deniedSession = connect(denied);
        try {
            hello(deniedSession, token(List.of("viewer"), Instant.now().plus(Duration.ofMinutes(5))));
            assertNotNull(await(denied, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            send(deniedSession, new SwpFrame(2, MsgType.MSG_TYPE_ACTION_PARAMS_GET, 0, 91L,
                    ActionParamsGet.newBuilder().setAction(GLOBAL_ACTION).setTableRef(DERIVED_VIEW)
                            .build()));
            final SwpFrame reply = await(denied, MsgType.MSG_TYPE_ACTION_PARAMS, 5_000);
            assertNotNull(reply, "no ACTION_PARAMS");
            assertEquals("ACTION_PARAMS_UNKNOWN_ACTION",
                    ((ActionParams) reply.payload()).getError().getCode(),
                    "a forbidden ref folds into UNKNOWN — a distinct code would prove it exists");
        } finally {
            deniedSession.close();
        }

        final Client allowed = new Client();
        final Session allowedSession = connect(allowed);
        try {
            hello(allowedSession, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            assertNotNull(await(allowed, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            send(allowedSession, new SwpFrame(2, MsgType.MSG_TYPE_ACTION_PARAMS_GET, 0, 92L,
                    ActionParamsGet.newBuilder().setAction(GLOBAL_ACTION).setTableRef(DERIVED_VIEW)
                            .build()));
            final SwpFrame reply = await(allowed, MsgType.MSG_TYPE_ACTION_PARAMS, 5_000);
            assertNotNull(reply, "no ACTION_PARAMS");
            assertEquals("ACTION_PARAMS_NOT_PARAMETERIZED",
                    ((ActionParams) reply.payload()).getError().getCode(),
                    "an entitled session gets past the table check to the action's own kind");
        } finally {
            allowedSession.close();
        }
    }

    /** Re-point {@link #DERIVED_VIEW}, then put the baseline document back for the rest of the class. */
    private void republish(final String json) throws Exception {
        metadata.publishAndNotify(json);
    }

    /**
     * A republish that re-points a live subscription at a gated source drops it (#233).
     *
     * <p>No fence driven by SHAPE notices this: {@code filter} preserves the schema, and both tables are
     * param-less so the scope contracts compare equal. What stops it is the rule that a table may keep
     * its output table only while it reads the same set of tables (#233) — without that, the rebuild
     * reuses the table, the reseed pushes the new input's rows at this subscription, and a conflation
     * flush can deliver them before any re-authorization runs.
     */
    @Test
    void aRepublishThatRePointsALiveSubscriptionAtAGatedSourceDropsItBeforeAnyRowArrives()
            throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        final int subId = 21;
        try {
            hello(session, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            assertNotNull(await(client, MsgType.MSG_TYPE_WELCOME, 5_000), "no WELCOME");
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0,
                    Subscribe.newBuilder().setTableRef(DERIVED_VIEW)
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, 5_000), "no SUBSCRIBED");

            republish(document(GATED_VIEW, false));

            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
            assertNotNull(reject, "the re-pointed subscription must be dropped");
            assertEquals(subId, reject.subId());
            // EITHER terminal code, and the race is real rather than tolerated out of laziness: this
            // re-point replaces the table, so TWO observers race to drop the subscription — the
            // structural fence that follows a fresh table (STALE, "re-subscribe") and the activation's
            // re-authorization (UNAUTHORIZED, audited). Both are enqueued per session on the same
            // unordered pool, so whichever arrives first drops it and the other finds nothing.
            //
            // What is NOT racy is the property this test exists for, asserted below: no row from the new
            // input reaches this subscription, and the re-subscribe is refused. The containment is the
            // FRESH TABLE — the subscription is detached before any such row exists — and not the
            // timing of either message.
            final SubscribeRejectCode code = ((SubscribeReject) reject.payload()).getCode();
            assertTrue(code == SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_STALE
                            || code == SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED,
                    "terminal, by whichever observer got there first; was " + code);
            // Nothing on that sub id AFTER the reject, asserted over `seen` so the claim is about ORDER
            // rather than about a timeout: `await` consumes and discards, so a queue-based version of
            // this says only "nothing arrived in the next 500ms".
            //
            // And the claim is deliberately that and no more. A first version asserted NO delta on the
            // sub id at any point, and it failed — correctly: the subscription was served for a while
            // before the republish, streaming rows from the OLD input, which this session was entitled
            // to. The client cannot tell the two inputs apart either, since both serve the same schema
            // and the same rows. So what is checked here is the client-visible consequence, while the
            // containment itself — that the re-pointed table does not keep the output its subscribers
            // are attached to, so no row from the NEW input can reach them — is pinned where it can be
            // observed, in `VirtualTableServiceTest`.
            // ...and the re-subscribe is refused, which is where this session learns it is not entitled.
            send(session, new SwpFrame(4, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0,
                    Subscribe.newBuilder().setTableRef(DERIVED_VIEW)
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9)).build()));
            final SwpFrame refused = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
            assertNotNull(refused, "the re-subscribe must be answered");
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED,
                    ((SubscribeReject) refused.payload()).getCode(),
                    "now it is a denial: the table it asks for reads something it may not read");

            // Taken AFTER that answer, so the window it can see is everything the server sent on this
            // socket before answering the re-subscribe — not merely what had arrived when the reject
            // did. Later frames are still unobserved; that is the edge of this claim, not outside it.
            final List<SwpFrame> seen = client.seenSnapshot();
            final int rejectAt = seen.indexOf(reject);
            assertTrue(rejectAt >= 0, "the reject is in the record");
            assertTrue(seen.subList(rejectAt + 1, seen.size()).stream()
                            .noneMatch(f -> f.type() == MsgType.MSG_TYPE_DELTA && f.subId() == subId),
                    "the drop is terminal: not one DELTA on that sub id after it, up to the re-subscribe's answer");
        } finally {
            republish(document(MarketDataBackend.TABLE_REF, false));
            session.close();
        }
    }

    /**
     * ...and a republish that gates the SOURCE drops it too, with no contract change at all.
     *
     * <p>The other activation edge: the document's {@code requiredRoles} move, so the RBAC index moves
     * and every contract stays byte-identical. Nothing a fence compares has changed.
     */
    @Test
    void aRepublishThatGatesTheSourceDropsASubscriptionThatReadsIt() throws Exception {
        final Client client = new Client();
        final Session session = connect(client);
        final int subId = 22;
        try {
            hello(session, token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(5))));
            final SwpFrame welcome = await(client, MsgType.MSG_TYPE_WELCOME, 5_000);
            assertNotNull(welcome, "no WELCOME");
            send(session, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0,
                    Subscribe.newBuilder().setTableRef(DERIVED_VIEW)
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9)).build()));
            assertNotNull(await(client, MsgType.MSG_TYPE_SUBSCRIBED, 5_000), "no SUBSCRIBED");

            republish(document(MarketDataBackend.TABLE_REF, true));

            final SwpFrame reject = await(client, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
            assertNotNull(reject, "a gate added to its input must drop it");
            assertEquals(subId, reject.subId());
            assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED,
                    ((SubscribeReject) reject.payload()).getCode());
            // reauthorizeNow's revocation names the bound socket (ADR-0053 D5).
            assertEquals("127.0.0.1", sourceOf("subscription.revoked", welcome));
        } finally {
            republish(document(MarketDataBackend.TABLE_REF, false));
            session.close();
        }
    }

    /**
     * A DETACHED session is re-authorized on RESUME even though its token is unchanged (#233).
     *
     * <p>This is the hole the first design round missed: the resume sweep used to run only when the role
     * set CHANGED, so a session that detached, missed the activation and resumed with the same token was
     * never re-checked — and {@code resume()} replays every sub id still in {@code views}, which would
     * have delivered rows produced after the answer changed.
     *
     * <p>The POLICY edge, because it is the one where the resume sweep is the ONLY observer (#258). Gating
     * the source changes no contract and re-points nothing, so no fence fires (structurally: neither a
     * compiled table nor a scope contract carries roles). The activation's re-authorization is pooled and
     * skips a session still detached when it RUNS ({@code reauthorizeNow}: bound only) — submitted before
     * {@code republish} returns, so it normally runs while this session is detached. Under THAT ordering
     * the UNAUTHORIZED comes from {@code rebindAndReauthorize} alone, and emptying its
     * {@code dropForbiddenSubscriptions()} turns this test red (no reject; the sub is replayed). A pooled
     * run delayed past the rebind would deny it too: the same ordering the next test's STALE rests on, an
     * assumption rather than an enforced order. The first version used the RE-POINT edge and stayed green
     * under that mutation — there the fence gets there first. That case is the next test.
     */
    @Test
    void aDetachedSessionIsReauthorizedOnResumeWithAnIdenticalToken() throws Exception {
        final int subId = 23;
        final SwpFrame reject = resumeAfterRepublish(subId, document(MarketDataBackend.TABLE_REF, true));
        assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED,
                ((SubscribeReject) reject.payload()).getCode(),
                "only the resume sweep can have dropped it: a denial, not a re-subscribe hint");
    }

    /**
     * ...and a detached session's RE-POINTED subscription is fenced, queued, and not replayed (#233, #258).
     *
     * <p>A different observer from the test above, and this one says which. A re-point replaces the
     * table, and the fresh table fences EVERY subscriber of the old one with the empty schema — detached
     * ones included: their STALE is queued in {@code pendingStaleRejects} and flushed by the rebind, which
     * is why it arrives AHEAD of RESUMED. The resume sweep then finds nothing left to drop.
     *
     * <p>STALE, not "either code": the fence is submitted on the activation thread, and this test resumes
     * only after {@code republish} has returned, so in every run so far the pooled fence has landed first.
     * The window where the RESUME beats it — the sweep then denies, UNAUTHORIZED — is real and is guarded
     * by the sweep, but this suite cannot place it (it would need the broadcast pool held): UNCOVERED here,
     * said at {@code rebindAndReauthorize}. If this assertion ever flakes to UNAUTHORIZED, that window was
     * hit, and the subscription was still dropped — widen the assertion, do not delete it.
     */
    @Test
    void aDetachedSessionsRePointedSubscriptionIsFencedAndNotReplayed() throws Exception {
        final int subId = 24;
        final SwpFrame reject = resumeAfterRepublish(subId, document(GATED_VIEW, false));
        assertEquals(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_STALE,
                ((SubscribeReject) reject.payload()).getCode(),
                "the fence's queued reject, flushed at the rebind");
    }

    /**
     * Subscribe {@code subId} to {@link #DERIVED_VIEW}, detach, publish {@code republished} while detached,
     * then resume with the SAME token: asserts the sub is rejected, the resume completes, and not one DELTA
     * for it arrives across the whole resume. Returns the reject for the caller to check its code.
     */
    private SwpFrame resumeAfterRepublish(final int subId, final String republished) throws Exception {
        final String resumeToken;
        final String sameToken = token(List.of("trader"), Instant.now().plus(Duration.ofMinutes(10)));
        final Client first = new Client();
        final Session firstSocket = connect(first);
        try {
            hello(firstSocket, sameToken);
            final SwpFrame welcome = await(first, MsgType.MSG_TYPE_WELCOME, 5_000);
            assertNotNull(welcome, "no WELCOME");
            resumeToken = ((Welcome) welcome.payload()).getResumeToken();
            send(firstSocket, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, subId, 0,
                    Subscribe.newBuilder().setTableRef(DERIVED_VIEW)
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9)).build()));
            assertNotNull(await(first, MsgType.MSG_TYPE_SUBSCRIBED, 5_000), "no SUBSCRIBED");
        } finally {
            firstSocket.close();   // detach; the session is retained for a reconnect
        }

        final Client second = new Client();
        final Session secondSocket = connect(second);
        try {
            republish(republished);
            send(secondSocket, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder()
                    .setToken(sameToken)
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2))
                    .setResume(Resume.newBuilder().setSessionToken(resumeToken).setControlSeq(0))
                    .build()));

            final SwpFrame reject = await(second, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, 5_000);
            assertNotNull(reject, "the same token must NOT mean the same answer");
            assertEquals(subId, reject.subId());
            assertNotNull(await(second, MsgType.MSG_TYPE_RESUMED, 5_000), "resume still completes");
            // The replay is written AFTER RESUMED, so a snapshot taken on RESUMED cannot see it — and the
            // replay is exactly the "not replayed" half of this claim. A PING is handled on this socket's
            // message thread after the HELLO (and so the whole resume) has returned, so its PONG follows
            // every replayed frame: snapshot after it. Both halves shown by mutation (#258), on the policy
            // edge with the resume sweep emptied and the reject wait removed: this check goes RED (the sub
            // is replayed, a DELTA lands before the PONG), and with the PING removed too it stays GREEN,
            // 3 of 3 — the replayed DELTA arrives after RESUMED, so the sentinel is what lets it be seen.
            send(secondSocket, SwpFrame.of(2, MsgType.MSG_TYPE_PING, Ping.newBuilder().setTs(1L).build()));
            assertNotNull(await(second, MsgType.MSG_TYPE_PONG, 5_000), "no PONG after the resume");
            assertTrue(second.seenSnapshot().stream().noneMatch(f -> f.type() == MsgType.MSG_TYPE_DELTA
                            && f.subId() == subId),
                    "and not one DELTA for it across the whole resume — not replayed, not continued");
            return reject;
        } finally {
            republish(document(MarketDataBackend.TABLE_REF, false));
            secondSocket.close();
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
            // TWO claims, two instruments (#259). NOT REPLAYED: over the recorded frames up to a PONG, as
            // `resumeAfterRepublish` does — the replay is written after RESUMED, and a PING answered on this
            // socket's message thread after the HELLO returned puts its PONG behind every replayed frame.
            // ORDERED, not timed. Measured, not assumed: with the resume sweep emptied (and the reject wait
            // removed) this goes red, and so does the 500ms check below ON ITS OWN — the replay lands well
            // inside 500ms and the sub keeps streaming. So the timed check alone was not blind to that
            // mutation; this one makes the replay half independent of timing and of the feed ticking.
            send(secondSocket, SwpFrame.of(2, MsgType.MSG_TYPE_PING, Ping.newBuilder().setTs(1L).build()));
            assertNotNull(await(second, MsgType.MSG_TYPE_PONG, 5_000), "no PONG after the resume");
            assertTrue(second.seenSnapshot().stream().noneMatch(f -> f.type() == MsgType.MSG_TYPE_DELTA
                            && f.subId() == subId),
                    "the forbidden sub must not be replayed from the resume buffer");
            // NOT CONTINUED: a live stream sends later, on the flush timer, so this one needs TIME past the
            // PONG rather than a sentinel. 500ms, any sub id — this session has no other subscription.
            assertNull(await(second, MsgType.MSG_TYPE_DELTA, 500), "nor continued after the resume");
        } finally {
            secondSocket.close();
        }
    }
}
