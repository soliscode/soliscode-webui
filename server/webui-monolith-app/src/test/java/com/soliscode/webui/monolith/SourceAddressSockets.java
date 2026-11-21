/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.net.URI;
import java.nio.ByteBuffer;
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

import org.springframework.jdbc.core.JdbcTemplate;

import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.ActionEvent;
import com.soliscode.webui.protocol.generated.v1.ActionLog;
import com.soliscode.webui.protocol.generated.v1.Bye;
import com.soliscode.webui.protocol.generated.v1.Command;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.ProtocolVersion;
import com.soliscode.webui.protocol.generated.v1.Refresh;
import com.soliscode.webui.protocol.generated.v1.Welcome;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Opens a dev-token SWP session with chosen upgrade headers and reads back its audit row (ADR-0053). */
final class SourceAddressSockets {

    private final int port;
    private final JdbcTemplate jdbc;
    private final SwpCodec codec = new SwpCodec();

    SourceAddressSockets(final int serverPort, final DataSource dataSource) {
        this.port = serverPort;
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /** Handshake with {@code headers} on the upgrade, close, and return the session's {@code source_ip}. */
    String sessionStartAddress(final Map<String, List<String>> headers) throws Exception {
        return session(headers, false).get("session.start");
    }

    /**
     * One session that writes every row the ENDPOINT writes for itself: session.start, a client action, a
     * command submission (an unknown command, refused and still audited), a refresh outcome (an unknown
     * subscription, answered and still audited) and session.end. Returns each action's {@code source_ip}.
     */
    Map<String, String> everyEndpointRow(final Map<String, List<String>> headers) throws Exception {
        return session(headers, true);
    }

    private Map<String, String> session(final Map<String, List<String>> headers, final boolean everyRow)
            throws Exception {
        final BlockingQueue<SwpFrame> inbox = new LinkedBlockingQueue<>();
        final ClientEndpointConfig config = ClientEndpointConfig.Builder.create()
                .configurator(new ClientEndpointConfig.Configurator() {
                    @Override
                    public void beforeRequest(final Map<String, List<String>> upgrade) {
                        upgrade.putAll(headers);
                    }
                }).build();
        final Session socket = ContainerProvider.getWebSocketContainer().connectToServer(new Endpoint() {
            @Override
            public void onOpen(final Session session, final EndpointConfig endpointConfig) {
                session.addMessageHandler(ByteBuffer.class, (MessageHandler.Whole<ByteBuffer>) buf -> {
                    final byte[] bytes = new byte[buf.remaining()];
                    buf.get(bytes);
                    inbox.add(codec.decodeProto(bytes));
                });
            }
        }, config, URI.create("ws://localhost:" + port + "/swp"));
        try {
            send(socket, SwpFrame.of(1, MsgType.MSG_TYPE_HELLO, Hello.newBuilder().setToken("dev")
                    .setProto(ProtocolVersion.newBuilder().setMajor(1).setMinor(2)).build()));
            final Welcome welcome = (Welcome) await(inbox, MsgType.MSG_TYPE_WELCOME).payload();
            if (everyRow) {
                send(socket, SwpFrame.of(2, MsgType.MSG_TYPE_ACTION_LOG, ActionLog.newBuilder()
                        .addEvents(ActionEvent.newBuilder().setAction("panel.open").setTsMicros(1)).build()));
                send(socket, new SwpFrame(3, MsgType.MSG_TYPE_COMMAND, 5, 42,
                        Command.newBuilder().setCommandId("cmd.no-such-command").build()));
                await(inbox, MsgType.MSG_TYPE_COMMAND_REJECT);
                send(socket, new SwpFrame(4, MsgType.MSG_TYPE_REFRESH, 99, 7, Refresh.newBuilder().build()));
                await(inbox, MsgType.MSG_TYPE_REFRESHED);
                send(socket, SwpFrame.of(5, MsgType.MSG_TYPE_BYE, Bye.newBuilder().setReason("bye").build()));
            }
            // session.start is written on the sync path BEFORE the WELCOME is sent, so it is there now; the
            // others are polled for, since ACTION_LOG and the refresh outcome are written async.
            return rows(welcome.getSessionId(), everyRow ? 5 : 1);
        } finally {
            if (socket.isOpen()) {
                socket.close();
            }
        }
    }

    private Map<String, String> rows(final String sessionId, final int expected) throws InterruptedException {
        final long deadline = System.nanoTime() + 5_000_000_000L;
        final Map<String, String> byAction = new java.util.TreeMap<>();
        do {
            byAction.clear();
            jdbc.query("SELECT action, source_ip FROM audit_event WHERE session_id = ?",
                    rs -> {
                        byAction.put(rs.getString(1), rs.getString(2));
                    }, sessionId);
            if (byAction.size() >= expected) {
                return byAction;
            }
        } while (!awaitNothing(System.nanoTime() < deadline));
        return byAction;
    }

    /** Waits a little, as a poll interval; returns true once the deadline has passed. */
    private static boolean awaitNothing(final boolean beforeDeadline) throws InterruptedException {
        if (beforeDeadline) {
            new LinkedBlockingQueue<>().poll(50, TimeUnit.MILLISECONDS);
        }
        return !beforeDeadline;
    }

    private void send(final Session socket, final SwpFrame frame) throws Exception {
        socket.getBasicRemote().sendBinary(ByteBuffer.wrap(codec.encodeProto(frame)));
    }

    private static SwpFrame await(final BlockingQueue<SwpFrame> inbox, final MsgType type)
            throws InterruptedException {
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            final SwpFrame frame = inbox.poll(100, TimeUnit.MILLISECONDS);
            if (frame != null && frame.type() == type) {
                return frame;
            }
        }
        assertNotNull(null, "no " + type);
        throw new AssertionError("unreachable");
    }
}
