/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import jakarta.websocket.ClientEndpointConfig;
import jakarta.websocket.ContainerProvider;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;
import com.soliscode.webui.protocol.generated.v1.Resume;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.Viewport;
import com.soliscode.webui.protocol.generated.v1.Welcome;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * A session that resumes on a socket from ANOTHER address, with roles that no longer entitle its
 * subscription: the revocation is decided for the new socket, so its row names the new address
 * (ADR-0053 D5). Each socket gets its own address through X-Forwarded-For under {@code native}, from the
 * trusted 127.0.0.1, since loopback offers one address. Read it from the OLD socket and this fails.
 *
 * <p>UNCOVERED here: a rebind racing between a revocation's decision and its audit. That interleaving
 * cannot be placed by a socket test; it is closed structurally, by reading the address under the deciding
 * lock (ResumableSession).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.forward-headers-strategy=native")
class SwpResumeSourceAddressIntegrationTest {

    private static final String ISSUER = "https://idp.test/realms/source-address";
    private static final String AUDIENCE = "webui-api";
    private static final MockOidc IDP = createIdp();

    @LocalServerPort
    private int port;

    @Autowired
    private DataSource dataSource;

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
        registry.add("webui.oidc.jwks-uri", SwpResumeSourceAddressIntegrationTest::jwks);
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

    private String token(final List<String> roles) throws Exception {
        return IDP.mint("u-1", "trader", roles, AUDIENCE, Instant.now().plus(Duration.ofMinutes(5)));
    }

    private Session connect(final String from, final BlockingQueue<SwpFrame> inbox) throws Exception {
        final ClientEndpointConfig config = ClientEndpointConfig.Builder.create()
                .configurator(new ClientEndpointConfig.Configurator() {
                    @Override
                    public void beforeRequest(final Map<String, List<String>> headers) {
                        headers.put("X-Forwarded-For", List.of(from));
                    }
                }).build();
        return ContainerProvider.getWebSocketContainer().connectToServer(new Endpoint() {
            @Override
            public void onOpen(final Session session, final EndpointConfig endpointConfig) {
                session.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) buf -> {
                    final byte[] bytes = new byte[buf.remaining()];
                    buf.get(bytes);
                    inbox.add(codec.decodeProto(bytes));
                });
            }
        }, config, URI.create("ws://localhost:" + port + "/swp"));
    }

    private void send(final Session socket, final SwpFrame frame) throws Exception {
        socket.getBasicRemote().sendBinary(ByteBuffer.wrap(codec.encodeProto(frame)));
    }

    private static @Nullable SwpFrame await(final BlockingQueue<SwpFrame> inbox, final MsgType type)
            throws InterruptedException {
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            final SwpFrame frame = inbox.poll(100, TimeUnit.MILLISECONDS);
            if (frame != null && frame.type() == type) {
                return frame;
            }
        }
        return null;
    }

    @Test
    void aRevocationOnResumeNamesTheNewSocketsAddress() throws Exception {
        final BlockingQueue<SwpFrame> first = new LinkedBlockingQueue<>();
        final Session firstSocket = connect("192.0.2.1", first);
        final Welcome welcome;
        try {
            send(firstSocket, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder()
                    .setToken(token(List.of("trader")))
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            final SwpFrame hello = await(first, MsgType.MSG_TYPE_WELCOME);
            assertNotNull(hello, "no WELCOME");
            welcome = (Welcome) hello.payload();
            send(firstSocket, new SwpFrame(2, MsgType.MSG_TYPE_SUBSCRIBE, 7, 0,
                    Subscribe.newBuilder().setTableRef(MarketDataBackend.TABLE_REF)
                            .setViewport(Viewport.newBuilder().setFirst(0).setLast(9)).build()));
            assertNotNull(await(first, MsgType.MSG_TYPE_SUBSCRIBED), "no SUBSCRIBED");
        } finally {
            firstSocket.close(); // detach: the session is retained for the resume
        }

        final BlockingQueue<SwpFrame> second = new LinkedBlockingQueue<>();
        final Session secondSocket = connect("192.0.2.2", second);
        try {
            send(secondSocket, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder()
                    .setToken(token(List.of("viewer")))
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2))
                    .setResume(Resume.newBuilder().setSessionToken(welcome.getResumeToken()).setControlSeq(0))
                    .build()));
            // The revocation is audited BEFORE its reject is sent (SubscriptionRejects), so the row is there.
            assertNotNull(await(second, MsgType.MSG_TYPE_SUBSCRIBE_REJECT), "the downgrade should revoke");
        } finally {
            secondSocket.close();
        }

        final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertEquals("192.0.2.1", jdbc.queryForObject(
                "SELECT source_ip FROM audit_event WHERE action = 'session.start' AND session_id = ?",
                String.class, welcome.getSessionId()), "the session began on the first socket");
        assertEquals(List.of("192.0.2.2"), jdbc.queryForList(
                "SELECT source_ip FROM audit_event WHERE action = 'subscription.revoked' AND session_id = ?",
                String.class, welcome.getSessionId()));
    }

    private SwpFrame hello(final Session socket, final BlockingQueue<SwpFrame> inbox, final String resumeToken,
            final MsgType expected) throws Exception {
        final Hello.Builder hello = Hello.newBuilder().setToken(token(List.of("trader")))
                .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2));
        if (!resumeToken.isEmpty()) {
            hello.setResume(Resume.newBuilder().setSessionToken(resumeToken).setControlSeq(0));
        }
        send(socket, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, hello.build()));
        final SwpFrame reply = await(inbox, expected);
        assertNotNull(reply, "no " + expected);
        return reply;
    }

    /**
     * The session.resume rows for a session, as {@code source_ip <- previousSourceIp}, sorted, polled for
     * {@code n}. Sorted because the claim is the chain, and {@code id} is not insertion order.
     */
    private static List<String> resumeRows(final JdbcTemplate jdbc, final String sessionId, final int n)
            throws Exception {
        // Written after the RESUMED replay (#352), so it can land just after the client sees RESUMED.
        final String sql = "SELECT source_ip, detail_json FROM audit_event WHERE action = 'session.resume' "
                + "AND session_id = ?";
        final long deadline = System.nanoTime() + 5_000_000_000L;
        List<Map<String, Object>> rows = jdbc.queryForList(sql, sessionId);
        while (rows.size() < n && System.nanoTime() < deadline) {
            Thread.onSpinWait();
            rows = jdbc.queryForList(sql, sessionId);
        }
        final ObjectMapper mapper = new ObjectMapper();
        final List<String> out = new java.util.ArrayList<>();
        for (final Map<String, Object> row : rows) {
            out.add(row.get("source_ip") + " <- "
                    + mapper.readTree((String) row.get("detail_json")).get("previousSourceIp").asText());
        }
        out.sort(null);
        return out;
    }

    /**
     * Each successful resume writes one session.resume row: its source_ip the new socket's address, its
     * previousSourceIp the address of the binding it replaced (#352). The second resume names the FIRST
     * RESUME's address, not the session's first: a session that kept only its creation address, or
     * returned the new address as the old one, fails here.
     */
    @Test
    void eachResumeRecordsTheNewAddressAndTheBindingItReplaced() throws Exception {
        final BlockingQueue<SwpFrame> first = new LinkedBlockingQueue<>();
        final Session firstSocket = connect("192.0.2.11", first);
        final Welcome welcome;
        try {
            welcome = (Welcome) hello(firstSocket, first, "", MsgType.MSG_TYPE_WELCOME).payload();
        } finally {
            firstSocket.close();
        }
        for (final String from : List.of("192.0.2.12", "192.0.2.13")) {
            final BlockingQueue<SwpFrame> inbox = new LinkedBlockingQueue<>();
            final Session socket = connect(from, inbox);
            try {
                hello(socket, inbox, welcome.getResumeToken(), MsgType.MSG_TYPE_RESUMED);
            } finally {
                socket.close();
            }
        }

        assertEquals(List.of("192.0.2.12 <- 192.0.2.11", "192.0.2.13 <- 192.0.2.12"),
                resumeRows(new JdbcTemplate(dataSource), welcome.getSessionId(), 2));
    }

    /** A resume that names no retained session falls through to a fresh one: session.start, no resume row. */
    @Test
    void aFailedResumeWritesASessionStartAndNoResumeRow() throws Exception {
        final BlockingQueue<SwpFrame> inbox = new LinkedBlockingQueue<>();
        final Session socket = connect("192.0.2.21", inbox);
        final Welcome welcome;
        try {
            welcome = (Welcome) hello(socket, inbox, "no-such-token", MsgType.MSG_TYPE_WELCOME).payload();
        } finally {
            socket.close();
        }
        final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertNotEquals("", welcome.getSessionId(), "a fresh session");
        assertEquals("192.0.2.21", jdbc.queryForObject(
                "SELECT source_ip FROM audit_event WHERE action = 'session.start' AND session_id = ?",
                String.class, welcome.getSessionId()));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event WHERE action = 'session.resume' AND session_id = ?",
                Integer.class, welcome.getSessionId()));
    }
}
