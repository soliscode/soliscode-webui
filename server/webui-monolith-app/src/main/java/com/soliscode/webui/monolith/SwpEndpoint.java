package com.soliscode.webui.monolith;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.websocket.CloseReason;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerEndpoint;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.Ping;
import com.soliscode.webui.protocol.v1.Pong;
import com.soliscode.webui.protocol.v1.Welcome;

/**
 * M0 walking-skeleton SWP endpoint. One instance per connection (registered via
 * {@link WebSocketConfig}). Completes the session handshake — HELLO ⇒ WELCOME — and answers
 * PING ⇒ PONG heartbeats. Authentication is stubbed (the HELLO token is accepted as-is);
 * real validation lands with M2 (docs/design/system/09-security.md).
 */
@ServerEndpoint("/swp")
public final class SwpEndpoint {

    private static final Logger log = LoggerFactory.getLogger(SwpEndpoint.class);
    private static final int HEARTBEAT_MS = 5000;

    private final SwpCodec codec = new SwpCodec();
    private final AtomicLong seq = new AtomicLong(0);
    private final String sessionId = "s-" + UUID.randomUUID().toString().substring(0, 8);
    private boolean handshaken;

    @OnOpen
    public void onOpen(final Session session) {
        log.info("SWP open: session={}", sessionId);
    }

    @OnMessage
    public void onMessage(final byte[] data, final Session session) {
        // @OnMessage is single-threaded per session (Jakarta WebSocket contract), so the
        // handshake flag needs no synchronization. First frame must be HELLO; anything else
        // before WELCOME closes the connection (4400 protocol violation, gateway.md).
        final SwpFrame frame = codec.decodeProto(data);
        if (!handshaken) {
            if (frame.type() == MsgType.MSG_TYPE_HELLO) {
                handshaken = true;
                send(session, MsgType.MSG_TYPE_WELCOME, welcome());
            } else {
                close(session, "expected HELLO");
            }
            return;
        }
        switch (frame.type()) {
            case MSG_TYPE_PING -> send(session, MsgType.MSG_TYPE_PONG, pong(frame));
            case MSG_TYPE_HELLO -> log.debug("SWP duplicate HELLO ignored on session={}", sessionId);
            default -> log.debug("SWP ignoring {} on session={}", frame.type(), sessionId);
        }
    }

    @OnClose
    public void onClose(final Session session) {
        log.info("SWP close: session={}", sessionId);
    }

    @OnError
    public void onError(final Session session, final Throwable t) {
        log.warn("SWP error: session={}", sessionId, t);
    }

    private Welcome welcome() {
        return Welcome.newBuilder()
                .setSessionId(sessionId)
                .setResumeToken("r-" + sessionId)
                .setHeartbeatMs(HEARTBEAT_MS)
                .setServerTs(System.currentTimeMillis())
                .build();
    }

    private Pong pong(final SwpFrame ping) {
        final long echo = ping.payload() instanceof final Ping p ? p.getTs() : 0L;
        return Pong.newBuilder().setEchoTs(echo).setTs(System.currentTimeMillis()).build();
    }

    private void send(final Session session, final MsgType type, final Message payload) {
        final byte[] bytes = codec.encodeProto(new SwpFrame(seq.incrementAndGet(), type, 0, 0, payload));
        try {
            session.getBasicRemote().sendBinary(ByteBuffer.wrap(bytes));
        } catch (IOException e) {
            log.warn("SWP send failed: session={}", sessionId, e);
        }
    }

    private void close(final Session session, final String reason) {
        log.warn("SWP protocol violation, closing session={}: {}", sessionId, reason);
        try {
            // 4400 = protocol violation (gateway.md close codes).
            session.close(new CloseReason(() -> 4400, reason));
        } catch (IOException e) {
            log.warn("SWP close failed: session={}", sessionId, e);
        }
    }
}
