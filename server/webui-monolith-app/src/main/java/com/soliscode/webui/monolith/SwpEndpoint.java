package com.soliscode.webui.monolith;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Optional;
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
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.protocol.SwpProtocol;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.v1.Error;
import com.soliscode.webui.protocol.v1.ErrorCode;
import com.soliscode.webui.protocol.v1.Hello;
import com.soliscode.webui.protocol.v1.Metadata;
import com.soliscode.webui.protocol.v1.MetadataGet;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.Ping;
import com.soliscode.webui.protocol.v1.Pong;
import com.soliscode.webui.protocol.v1.Resume;
import com.soliscode.webui.protocol.v1.Subscribe;
import com.soliscode.webui.protocol.v1.SubscribeUpdate;
import com.soliscode.webui.protocol.v1.TokenRefresh;
import com.soliscode.webui.protocol.v1.ViewportUpdate;

/**
 * SWP WebSocket adapter — one prototype instance per connection. It is intentionally thin: it
 * completes the HELLO handshake (authenticating the access token, doc 09) and then delegates every
 * data/control message to the connection's {@link ResumableSession}, which owns the durable
 * session state and outlives the socket (doc 06/08 §resume). On a HELLO with {@code resume} it
 * rejoins an existing session (RESUMED + replay); otherwise it creates one (WELCOME). On close it
 * detaches the session for a retention window rather than tearing it down, so a quick reconnect can
 * resume.
 *
 * <p>The container instantiates one endpoint per connection, so the shared services are obtained
 * from their {@code instance()} holders ({@link MarketDataBackend}, {@link AuthService},
 * {@link SessionManager}).
 */
@ServerEndpoint("/swp")
public final class SwpEndpoint {

    private static final Logger log = LoggerFactory.getLogger(SwpEndpoint.class);
    // WebSocket close codes (gateway.md): 1000 normal, 4400 protocol violation, 4401 unauthorized.
    private static final int CLOSE_NORMAL = 1000;
    private static final int CLOSE_PROTOCOL = 4400;
    private static final int CLOSE_UNAUTHORIZED = 4401;

    private final SwpCodec codec = new SwpCodec();
    // Seq for the handful of frames sent before a session exists (pre-handshake ERRORs).
    private final AtomicLong preSeq = new AtomicLong(0);

    private Session socket;
    private MarketDataBackend backend;
    private AuthService auth;
    private SessionManager sessions;
    private SessionLimits limits;
    private MetadataService metadata;
    private AuthPrincipal principal;
    private ResumableSession session;
    private String clientApp = "";
    private boolean handshaken;

    @OnOpen
    public void onOpen(final Session newSocket) {
        this.socket = newSocket;
        this.backend = MarketDataBackend.instance();
        this.auth = AuthService.instance();
        this.sessions = SessionManager.instance();
        this.limits = SessionLimits.instance();
        this.metadata = MetadataService.instance(); // may be null briefly at startup — handled lazily
        if (backend == null || auth == null || sessions == null || limits == null) {
            // Startup/shutdown window: a required service is not available yet.
            close(newSocket, CLOSE_PROTOCOL, "service unavailable");
            return;
        }
        // Make the SWP frame cap authoritative: cap the container's binary buffer to it (otherwise
        // the container's smaller default would reject large-but-valid frames first). The explicit
        // onMessage check is then a same-cap defense-in-depth.
        newSocket.setMaxBinaryMessageBufferSize(limits.maxFrameBytes());
        log.debug("SWP socket open");
    }

    @OnMessage
    public void onMessage(final byte[] data, final Session src) {
        // @OnMessage is single-threaded per session (Jakarta WebSocket contract). The frame-size
        // resource limit (doc 09) is enforced by the container's binary buffer cap set in onOpen,
        // which rejects an oversized frame (close 1009) before it is fully buffered or reaches here.
        final SwpFrame frame = codec.decodeProto(data);
        if (!handshaken) {
            if (frame.type() == MsgType.MSG_TYPE_HELLO) {
                onHello(src, frame);
            } else {
                close(src, CLOSE_PROTOCOL, "expected HELLO");
            }
            return;
        }
        // If a reconnect has already rebound the session to a newer socket, this (older) socket is
        // defunct: ignore its late frames. State-mutating ops are additionally guarded atomically
        // inside the session (runIfCurrent/endIfCurrent) to close the check-then-act race.
        if (!session.isCurrent(src)) {
            return;
        }
        switch (frame.type()) {
            case MSG_TYPE_PING -> session.send(0, MsgType.MSG_TYPE_PONG, pong(frame));
            case MSG_TYPE_TOKEN_REFRESH -> onTokenRefresh(src, frame);
            case MSG_TYPE_BYE -> onBye(src);
            case MSG_TYPE_SUBSCRIBE -> {
                final Subscribe sub = (Subscribe) frame.payload();
                session.runIfCurrent(src, () -> session.onSubscribe(frame.subId(), sub));
            }
            case MSG_TYPE_VIEWPORT -> {
                if (frame.payload() instanceof final ViewportUpdate update) {
                    session.runIfCurrent(src, () -> session.onViewport(frame.subId(), update));
                }
            }
            case MSG_TYPE_SUBSCRIBE_UPDATE -> {
                if (frame.payload() instanceof final SubscribeUpdate update) {
                    session.runIfCurrent(src, () -> session.onSubscribeUpdate(frame.subId(), update));
                }
            }
            case MSG_TYPE_UNSUBSCRIBE -> session.runIfCurrent(src, () -> session.onUnsubscribe(frame.subId()));
            case MSG_TYPE_METADATA_GET -> onMetadataGet(frame);
            case MSG_TYPE_HELLO -> log.debug("SWP duplicate HELLO ignored");
            default -> log.debug("SWP ignoring {}", frame.type());
        }
    }

    private void onHello(final Session src, final SwpFrame frame) {
        if (!(frame.payload() instanceof final Hello hello)) {
            close(src, CLOSE_PROTOCOL, "malformed HELLO");
            return;
        }
        // Reject an incompatible protocol major before the handshake (ADR-0015; additive minors ok).
        if (hello.getProto().getMajor() != SwpProtocol.VERSION_MAJOR) {
            sendPreHandshake(MsgType.MSG_TYPE_ERROR, error(ErrorCode.ERROR_CODE_UNSUPPORTED_VERSION,
                    "unsupported protocol version"));
            close(src, CLOSE_PROTOCOL, "unsupported protocol version");
            return;
        }
        this.clientApp = hello.getClient().getApp();
        try {
            this.principal = auth.authenticate(hello.getToken());
        } catch (final TokenValidationException e) {
            log.info("SWP auth rejected: {}", e.getMessage());
            sendPreHandshake(MsgType.MSG_TYPE_ERROR, error(ErrorCode.ERROR_CODE_UNAUTHENTICATED,
                    "authentication failed"));
            close(src, CLOSE_UNAUTHORIZED, "unauthenticated");
            return;
        }
        // Reconnect path: rejoin the named session if it is still retained and ours.
        final Resume resume = hello.hasResume() ? hello.getResume() : null;
        if (resume != null && !resume.getSessionToken().isEmpty()) {
            final ResumableSession resumed = sessions.resume(resume.getSessionToken(), socket, principal);
            if (resumed != null) {
                this.session = resumed;
                this.handshaken = true;
                resumed.resume(resume.getLastSeqMap(), resume.getControlSeq());
                return;
            }
            // Unknown/expired/foreign token: fall through to a fresh session (new WELCOME).
        }
        this.session = sessions.create(socket, principal, backend);
        this.handshaken = true;
        session.sendWelcome();
    }

    private void onTokenRefresh(final Session src, final SwpFrame frame) {
        final String token = frame.payload() instanceof final TokenRefresh tr ? tr.getToken() : "";
        final AuthPrincipal refreshed;
        try {
            refreshed = auth.authenticate(token);
        } catch (final TokenValidationException e) {
            session.send(0, MsgType.MSG_TYPE_ERROR, error(ErrorCode.ERROR_CODE_TOKEN_EXPIRED,
                    "token refresh rejected"));
            close(src, CLOSE_UNAUTHORIZED, "token refresh rejected");
            return;
        }
        // A refresh must not switch identity on a live session (session fixation / privilege change).
        if (!refreshed.subject().equals(principal.subject())) {
            session.send(0, MsgType.MSG_TYPE_ERROR, error(ErrorCode.ERROR_CODE_UNAUTHENTICATED,
                    "refresh identity mismatch"));
            close(src, CLOSE_UNAUTHORIZED, "refresh identity mismatch");
            return;
        }
        this.principal = refreshed; // roles re-evaluated on each refresh
        // Update the live session's RBAC roles only while this socket still owns it (atomic wrt a
        // reconnect rebind) — a stale socket must not overwrite a resumed session's role cache.
        session.runIfCurrent(src, () -> session.updateRoles(refreshed.roles()));
    }

    /** METADATA_GET → METADATA (doc 08): the active Application Definition, ETag-cached. */
    private void onMetadataGet(final SwpFrame frame) {
        final MetadataGet get = frame.payload() instanceof final MetadataGet g
                ? g : MetadataGet.getDefaultInstance();
        final String appId = get.getAppId().isBlank() ? clientApp : get.getAppId();
        final Metadata.Builder reply = Metadata.newBuilder().setAppId(appId);
        final Optional<AppDefinition> definition =
                metadata == null ? Optional.empty() : metadata.active(appId);
        if (definition.isPresent()) {
            final AppDefinition def = definition.get();
            reply.setVersion(def.version()).setEtag(def.etag());
            if (get.getEtag().equals(def.etag())) {
                reply.setNotModified(true); // client cache is current — omit the body
            } else {
                reply.setDefinition(def.json());
            }
        }
        session.send(0, MsgType.MSG_TYPE_METADATA, frame.correlation(), reply.build());
    }

    private void onBye(final Session src) {
        // End only if this socket still owns the session (atomic wrt a concurrent reconnect rebind);
        // an old socket's stray BYE must not tear down the session a newer socket just resumed.
        if (session != null && session.endIfCurrent(src)) {
            sessions.unregister(session);
        }
        close(src, CLOSE_NORMAL, "bye");
    }

    @OnClose
    public void onClose(final Session src) {
        if (session != null) {
            sessions.detach(session, src); // keep for the retention window; resume can rebind
        }
        log.debug("SWP socket closed");
    }

    @OnError
    public void onError(final Session src, final Throwable t) {
        log.warn("SWP error", t);
    }

    private static Pong pong(final SwpFrame ping) {
        final long echo = ping.payload() instanceof final Ping p ? p.getTs() : 0L;
        return Pong.newBuilder().setEchoTs(echo).setTs(System.currentTimeMillis()).build();
    }

    private static Error error(final ErrorCode code, final String message) {
        return Error.newBuilder().setCode(code).setMessage(message).build();
    }

    /** Sends a frame before any session exists (pre-handshake rejections); best-effort, then close. */
    private void sendPreHandshake(final MsgType type, final Message payload) {
        final byte[] bytes =
                codec.encodeProto(new SwpFrame(preSeq.incrementAndGet(), type, 0, 0, payload));
        try {
            socket.getBasicRemote().sendBinary(ByteBuffer.wrap(bytes));
        } catch (final IOException e) {
            log.warn("SWP pre-handshake send failed", e);
        }
    }

    private void close(final Session src, final int code, final String reason) {
        log.info("SWP closing ({}): {}", code, reason);
        try {
            src.close(new CloseReason(() -> code, reason));
        } catch (final IOException e) {
            log.warn("SWP close failed", e);
        }
    }
}
