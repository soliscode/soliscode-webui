package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.websocket.CloseReason;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.ServerEndpoint;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;
import com.soliscode.webui.command.CommandContext;
import com.soliscode.webui.command.CommandEvent;
import com.soliscode.webui.command.CommandFrame;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.MetadataFilter;
import com.soliscode.webui.observability.Metrics;
import com.soliscode.webui.protocol.SwpProtocol;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpCodecException;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.codec.SwpUnsupportedTypeException;
import com.soliscode.webui.protocol.generated.v1.ActionLog;
import com.soliscode.webui.protocol.generated.v1.ActionParamsGet;
import com.soliscode.webui.protocol.generated.v1.Bye;
import com.soliscode.webui.protocol.generated.v1.ClientMetrics;
import com.soliscode.webui.protocol.generated.v1.Command;
import com.soliscode.webui.protocol.generated.v1.CommandAck;
import com.soliscode.webui.protocol.generated.v1.CommandFieldError;
import com.soliscode.webui.protocol.generated.v1.CommandReject;
import com.soliscode.webui.protocol.generated.v1.CommandResult;
import com.soliscode.webui.protocol.generated.v1.CommandTimeout;
import com.soliscode.webui.protocol.generated.v1.Error;
import com.soliscode.webui.protocol.generated.v1.ErrorCode;
import com.soliscode.webui.protocol.generated.v1.Hello;
import com.soliscode.webui.protocol.generated.v1.Locate;
import com.soliscode.webui.protocol.generated.v1.Metadata;
import com.soliscode.webui.protocol.generated.v1.MetadataGet;
import com.soliscode.webui.protocol.generated.v1.MetadataUpdate;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Notifications;
import com.soliscode.webui.protocol.generated.v1.NotificationsGet;
import com.soliscode.webui.protocol.generated.v1.Ping;
import com.soliscode.webui.protocol.generated.v1.Pong;
import com.soliscode.webui.protocol.generated.v1.Range;
import com.soliscode.webui.protocol.generated.v1.Resume;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.SubscribeUpdate;
import com.soliscode.webui.protocol.generated.v1.TokenRefresh;
import com.soliscode.webui.protocol.generated.v1.ViewportUpdate;
import com.soliscode.webui.protocol.generated.v1.WsDelete;
import com.soliscode.webui.protocol.generated.v1.WsEntry;
import com.soliscode.webui.protocol.generated.v1.WsGet;
import com.soliscode.webui.protocol.generated.v1.WsList;
import com.soliscode.webui.protocol.generated.v1.WsPut;
import com.soliscode.webui.protocol.generated.v1.WsResult;
import com.soliscode.webui.repository.SettingDoc;
import com.soliscode.webui.repository.ThemeDoc;
import com.soliscode.webui.workspace.Workspace;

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
@ServerEndpoint(value = "/swp", configurator = SourceAddress.Handshake.class)
public final class SwpEndpoint {

    /**
     * Lines a connection can cause BEFORE it authenticates, JVM-wide (#264): 20 a minute, the rest
     * counted into the next. Anyone can open a socket, so without this the log's volume is theirs.
     */
    static final LogBudget PRE_AUTH_LOG = new LogBudget(20, 60_000_000_000L, System::nanoTime);
    /**
     * After the handshake, the malformed frame that closes the socket (4400, gateway.md §Inbound path):
     * the ones before it are answered {@code ERROR{MALFORMED}}, and this one ends it (#267).
     */
    static final int MALFORMED_FRAME_LIMIT = 3;

    private static final Logger LOG = LoggerFactory.getLogger(SwpEndpoint.class);
    // WebSocket close codes (gateway.md): 1000 normal, 4400 protocol violation, 4401 unauthorized.
    private static final int CLOSE_NORMAL = 1000;
    private static final int CLOSE_PROTOCOL = 4400;
    private static final int CLOSE_UNAUTHORIZED = 4401;
    // WS_* resource kinds (the frame's `resource` discriminator); an unknown kind degrades to an empty
    // result (forward-compat). Workspaces + settings are subject-scoped; themes are (subject, app)-scoped.
    // Settings persist one opaque document per scope path (`global` / `app:<appId>`), id-keyed like
    // workspaces but LISTED with bodies like themes (the client hydrates its whole cascade in one trip).
    private static final String WORKSPACE_RESOURCE = "workspace";
    private static final String THEME_RESOURCE = "theme";
    private static final String SETTINGS_RESOURCE = "settings";

    private final SwpCodec codec = new SwpCodec();
    // Seq for the handful of frames sent before a session exists (pre-handshake ERRORs).
    private final AtomicLong preSeq = new AtomicLong(0);

    /** Set by {@link #onOpen} only when every required service is up: null before it, and after a refused open. */
    private @Nullable Services services;
    // The optional services: each may be null briefly at startup, and every handler guards its own.
    private @Nullable MetadataService metadata;
    private @Nullable WorkspaceService workspaces;
    private @Nullable ThemeService themes;
    private @Nullable SettingsService settings;
    /** Who the HELLO authenticated: null until then, and assigned before {@link #session}. */
    private @Nullable AuthPrincipal principal;
    /** This connection's session: null until the handshake, which sets it before {@link #handshaken}. */
    private @Nullable ResumableSession session;
    private String clientApp = "";
    /**
     * This connection's source address (ADR-0053 D5), read once at {@link #onOpen}: one endpoint per
     * connection, so every row this endpoint writes names the socket its frame arrived on.
     */
    private String sourceAddress = "";
    /** Read by onError, which the container may call on another thread; only ever goes false → true. */
    private volatile boolean handshaken;
    /** Malformed frames this socket sent after its handshake; {@code @OnMessage} is single-threaded. */
    private int malformedFrames;
    /**
     * Set by the first refused token refresh (ADR-0044 D3). The socket is closing; any refresh frames
     * already read are refused without another audit write or count, so one socket is one refresh
     * failure. One endpoint per connection and {@code @OnMessage} single-threaded, so a plain field.
     *
     * <p>UNCOVERED, not passing: with this latch removed, the IT that sends two refusals in flight still
     * sees one audit row, because Tomcat stopped dispatching the socket's frames once it was closing.
     * The latch is kept for a container that does deliver them; no socket test here can reach that.
     */
    private boolean refreshRejected;

    /**
     * The no-arg constructor the WebSocket container calls, once per connection. The shared services are
     * looked up in {@link #onOpen}, not here.
     */
    public SwpEndpoint() {
        // Per-connection state starts empty; onOpen and the HELLO handshake fill it.
    }

    /**
     * A refusal before the handshake: its close code, its WIRE reason (byte-identical to the strings
     * these closes always sent) and its metric tag (ADR-0044 D2). Post-handshake closes keep strings —
     * they are not refusals of a stranger.
     */
    private enum Refusal {
        SERVICE_UNAVAILABLE(CLOSE_PROTOCOL, "service unavailable", "service_unavailable"),
        MALFORMED_FRAME(CLOSE_PROTOCOL, "malformed frame", "malformed_frame"),
        EXPECTED_HELLO(CLOSE_PROTOCOL, "expected HELLO", "expected_hello"),
        MALFORMED_HELLO(CLOSE_PROTOCOL, "malformed HELLO", "malformed_hello"),
        UNSUPPORTED_VERSION(CLOSE_PROTOCOL, "unsupported protocol version", "unsupported_version"),
        UNAUTHENTICATED(CLOSE_UNAUTHORIZED, "unauthenticated", "unauthenticated");

        private final int code;
        private final String wire;
        private final String tag;

        Refusal(final int closeCode, final String wireReason, final String metricTag) {
            this.code = closeCode;
            this.wire = wireReason;
            this.tag = metricTag;
        }
    }

    /** The services a connection cannot handshake without, all present: see {@link #services}. */
    private record Services(MarketDataBackend backend, AuthService auth, SessionManager sessions) { }

    /**
     * A socket opened: looks up the shared services and caps the container's binary buffer at
     * {@link SessionLimits#maxFrameBytes()}. If the backend, auth service, session manager or limits are not
     * up (the startup and shutdown windows), the socket is refused and closed (4400, service unavailable).
     *
     * @param newSocket the new connection's socket
     */
    @OnOpen
    public void onOpen(final Session newSocket) {
        this.sourceAddress = SourceAddress.of(newSocket);
        final MarketDataBackend backend = MarketDataBackend.instance();
        final AuthService auth = AuthService.instance();
        final SessionManager sessions = SessionManager.instance();
        final SessionLimits limits = SessionLimits.instance();
        this.metadata = MetadataService.instance(); // may be null briefly at startup — handled lazily
        this.workspaces = WorkspaceService.instance(); // likewise — guarded per handler
        this.themes = ThemeService.instance(); // likewise — guarded per handler
        this.settings = SettingsService.instance(); // likewise — guarded per handler
        if (backend == null || auth == null || sessions == null || limits == null) {
            // Startup/shutdown window: a required service is not available yet.
            refuse(newSocket, Refusal.SERVICE_UNAVAILABLE, null);
            return;
        }
        this.services = new Services(backend, auth, sessions);
        // Make the SWP frame cap authoritative: cap the container's binary buffer to it (otherwise
        // the container's smaller default would reject large-but-valid frames first). The explicit
        // onMessage check is then a same-cap defense-in-depth.
        newSocket.setMaxBinaryMessageBufferSize(limits.maxFrameBytes());
        LOG.debug("SWP socket open");
    }

    /**
     * One inbound binary frame. Before the handshake only a HELLO is accepted, and anything else is refused
     * and the socket closed (4400).
     * After it, an unknown message type is answered with {@code ERROR{UNSUPPORTED_TYPE}}, a malformed frame
     * with {@code ERROR{MALFORMED}} until the limit closes the socket (4400), and every other frame from the
     * session's current socket is dispatched to the session; a rebound session's older socket is ignored.
     *
     * @param data the frame's bytes
     * @param src  the socket it arrived on
     */
    @OnMessage
    public void onMessage(final byte[] data, final Session src) {
        // @OnMessage is single-threaded per session (Jakarta WebSocket contract). The frame-size
        // resource limit (doc 09) is enforced by the container's binary buffer cap set in onOpen,
        // which rejects an oversized frame (close 1009) before it is fully buffered or reaches here.
        if (!handshaken) {
            // Before the handshake a frame that does not decode is refused like any other non-HELLO,
            // rather than thrown into onError, which logged a WARN and stack trace per frame and left the
            // socket open for the next (#264).
            final SwpFrame frame;
            try {
                frame = codec.decodeProto(data);
            } catch (final SwpUnsupportedTypeException unknown) {
                refuse(src, Refusal.EXPECTED_HELLO, null);   // well-formed, and still not a HELLO
                return;
            } catch (final SwpCodecException malformed) {
                refuse(src, Refusal.MALFORMED_FRAME, null);
                return;
            }
            if (frame.type() == MsgType.MSG_TYPE_HELLO) {
                onHello(src, frame);
            } else {
                refuse(src, Refusal.EXPECTED_HELLO, null);
            }
            return;
        }
        // Handshaken, so the session is set: onHello binds it before it sets the flag.
        final ResumableSession live = session();
        final SwpFrame frame;
        try {
            frame = codec.decodeProto(data);
        } catch (final SwpUnsupportedTypeException unknown) {
            // Not malformed: a type this server does not know (a newer minor's). Doc 08 §Versioning
            // answers it without closing, and it does not count towards the malformed limit.
            live.runIfCurrent(src, () -> live.send(0, MsgType.MSG_TYPE_ERROR, unknown.correlation(),
                    error(ErrorCode.ERROR_CODE_UNSUPPORTED_TYPE, "unsupported message type")));
            return;
        } catch (final SwpCodecException malformed) {
            onMalformed(src);
            return;
        }
        // If a reconnect has already rebound the session to a newer socket, this (older) socket is
        // defunct: ignore its late frames. State-mutating ops are additionally guarded atomically
        // inside the session (runIfCurrent/endIfCurrent) to close the check-then-act race.
        if (!live.isCurrent(src)) {
            return;
        }
        switch (frame.type()) {
            case MSG_TYPE_PING -> live.send(0, MsgType.MSG_TYPE_PONG, pong(frame));
            case MSG_TYPE_TOKEN_REFRESH -> onTokenRefresh(src, frame);
            case MSG_TYPE_BYE -> onBye(src, frame.payload() instanceof final Bye bye ? bye.getReason() : "");
            case MSG_TYPE_SUBSCRIBE -> {
                final Subscribe sub = (Subscribe) frame.payload();
                live.runIfCurrent(src, () -> live.onSubscribe(frame.subId(), sub));
            }
            case MSG_TYPE_VIEWPORT -> {
                if (frame.payload() instanceof final ViewportUpdate update) {
                    live.runIfCurrent(src, () -> live.onViewport(frame.subId(), update));
                }
            }
            case MSG_TYPE_SUBSCRIBE_UPDATE -> {
                if (frame.payload() instanceof final SubscribeUpdate update) {
                    live.runIfCurrent(src, () -> live.onSubscribeUpdate(frame.subId(), update));
                }
            }
            case MSG_TYPE_UNSUBSCRIBE -> live.runIfCurrent(src, () -> live.onUnsubscribe(frame.subId()));
            case MSG_TYPE_LOCATE -> {
                // Correlated row-locator query on a subscription (full-table type-ahead, #53): replies LOCATED.
                if (frame.payload() instanceof final Locate request) {
                    live.runIfCurrent(src,
                            () -> live.onLocate(frame.subId(), frame.correlation(), request));
                }
            }
            case MSG_TYPE_REFRESH -> {
                // Re-read this subscription's scope from its source (ADR-0035 slice 4d): replies
                // REFRESHED, always, because a pending control with no answer is the failure the
                // whole design is shaped around.
                live.runIfCurrent(src, () -> live.onRefresh(frame.subId(), frame.correlation()));
            }
            case MSG_TYPE_ACTION_PARAMS_GET -> {
                // Server-supplied action parameter defaults + option lists (ADR-0029 §7): replies
                // ACTION_PARAMS. Unlike LOCATE/RANGE it addresses no subscription, so it carries no
                // sub_id to fence — and unlike the WS_* ops it does NOT run wholly under the
                // lifecycle lock: see the handler for why.
                if (frame.payload() instanceof final ActionParamsGet request) {
                    onActionParams(src, live, frame.correlation(), request);
                }
            }
            case MSG_TYPE_RANGE -> {
                // Correlated key-range query on a subscription (selection across an unloaded anchor, #53
                // slice 2): replies RANGED with the range's key set.
                if (frame.payload() instanceof final Range request) {
                    live.runIfCurrent(src,
                            () -> live.onRange(frame.subId(), frame.correlation(), request));
                }
            }
            // Commands route to the router (no owner-scoped state) and reply via the resumable session, so
            // they need no lifecycle lock — the onMessage isCurrent gate above already fenced a stale socket,
            // and holding the lock across the router's synchronous reject/audit path would block the session.
            case MSG_TYPE_COMMAND -> onCommand(frame);
            case MSG_TYPE_ACTION_LOG -> onActionLog(frame);
            case MSG_TYPE_CLIENT_METRICS -> onClientMetrics(frame);
            case MSG_TYPE_METADATA_GET -> onMetadataGet(frame);
            case MSG_TYPE_NOTIFICATIONS_GET -> onNotificationsGet(src, frame);
            // WS_* read and mutate owner-scoped state and reply on this socket; guard atomically (like
            // the subscription ops) so a stale socket that loses the session to a reconnect mid-flight
            // can't still persist/serve through the newly bound one (runIfCurrent holds the lifecycleLock).
            case MSG_TYPE_WS_GET -> live.runIfCurrent(src, () -> onWsGet(frame));
            case MSG_TYPE_WS_PUT -> live.runIfCurrent(src, () -> onWsPut(frame));
            case MSG_TYPE_WS_LIST -> live.runIfCurrent(src, () -> onWsList(frame));
            case MSG_TYPE_WS_DELETE -> live.runIfCurrent(src, () -> onWsDelete(frame));
            case MSG_TYPE_HELLO -> LOG.debug("SWP duplicate HELLO ignored");
            default -> LOG.debug("SWP ignoring {}", frame.type());
        }
    }

    /** This connection's session. Read only after the handshake, which sets it before {@link #handshaken}. */
    private ResumableSession session() {
        return Objects.requireNonNull(session, "the handshake sets the session before handshaken");
    }

    /** Who this connection authenticated as. Read only after the handshake, which sets it first. */
    private AuthPrincipal principal() {
        return Objects.requireNonNull(principal, "the handshake sets the principal before the session");
    }

    /** The required services. Read only once a session exists, which a HELLO creates only with them. */
    private Services services() {
        return Objects.requireNonNull(services, "a session exists only after a HELLO that found the services");
    }

    /**
     * A frame that does not decode, from an authenticated socket: answered {@code ERROR{MALFORMED}}, and
     * the {@link #MALFORMED_FRAME_LIMIT}th closes the socket 4400 (gateway.md §Inbound path). Before
     * this it escaped to {@code onError}: a WARN with a stack trace per frame, the socket left open for
     * the next (#267). Now one INFO line per socket, the close's own, and none for the replies. The
     * client's text is never logged: the codec's message names only the frame type.
     *
     * <p>A socket a reconnect has replaced gets nothing, like any of its frames: the reply would go
     * to the session's NEW socket, which sent nothing wrong. UNCOVERED, not passing: with the
     * {@code isCurrent} check removed every socket test stays green — none sends garbage on a socket
     * a resume has already replaced.
     */
    private void onMalformed(final Session src) {
        if (!session().isCurrent(src)) {
            return;
        }
        malformedFrames++;
        if (malformedFrames > MALFORMED_FRAME_LIMIT) {
            // Already closing: a frame the container still delivers costs no second line. UNCOVERED, not
            // passing: removed, every test stays green — Tomcat stops dispatching once the close is sent.
            return;
        }
        if (malformedFrames == MALFORMED_FRAME_LIMIT) {
            close(src, CLOSE_PROTOCOL, "malformed frames");
            return;
        }
        session().runIfCurrent(src, () -> session().send(0, MsgType.MSG_TYPE_ERROR,
                error(ErrorCode.ERROR_CODE_MALFORMED, "malformed frame")));
    }

    /**
     * Submit a COMMAND to the command router. The lifecycle events come back asynchronously (on router
     * threads) and are translated to SWP frames on the session. Role/validation/routing failures arrive as
     * a single COMMAND_REJECT; a malformed frame (blank command id, undecodable param) is rejected as
     * {@code BAD_REQUEST} rather than escaping the message handler. A reply produced during a brief
     * disconnect window may be missed — the client then sees COMMAND_TIMEOUT and resubmits idempotently
     * (forms.md T10), the designed degraded path.
     */
    private void onCommand(final SwpFrame frame) {
        final CommandService commands = services().backend().commandService();
        if (commands == null || !(frame.payload() instanceof final Command command)) {
            return;
        }
        final int subId = frame.subId();
        final CommandFrame parsed;
        try {
            parsed = new CommandFrame(subId, frame.correlation(), command.getCommandId(),
                    FieldValues.toFieldMap(command.getParamsMap()), command.getGroupId());
        } catch (final RuntimeException malformed) {
            emitCommand(subId, new CommandEvent.Reject(frame.correlation(), "BAD_REQUEST",
                    "malformed command frame", List.of()));
            return;
        }
        final CommandContext context = new CommandContext(session().sessionId(), sourceAddress,
                principal().subject(), trustedAppId(), principal().roles(), Map.of(),
                event -> emitCommand(subId, event));
        commands.submit(context, parsed);
    }

    /**
     * Client user-action batch (ACTION_LOG, doc 10): hand to the audit gateway, which enriches each
     * event with this session's identity + server receive time and writes it async. Fire-and-forget —
     * the lowest-priority lane, no reply. Detail is already redacted at capture (doc 09).
     */
    private void onActionLog(final SwpFrame frame) {
        final AuditGateway gateway = AuditGateway.instance();
        if (gateway != null && frame.payload() instanceof final ActionLog actionLog) {
            gateway.recordActions(session().sessionId(), sourceAddress, principal().subject(),
                    trustedAppId(), actionLog.getEventsList());
        }
    }

    /**
     * Client telemetry batch (CLIENT_METRICS, doc 10): record the samples into Micrometer (origin=client)
     * for the client-fleet dashboard. Fire-and-forget, no reply.
     */
    private void onClientMetrics(final SwpFrame frame) {
        final AuditGateway gateway = AuditGateway.instance();
        if (gateway != null && frame.payload() instanceof final ClientMetrics metrics) {
            gateway.recordClientMetrics(metrics.getSamplesList());
        }
    }

    private void emitCommand(final int subId, final CommandEvent event) {
        switch (event) {
            case CommandEvent.Ack ack -> session().send(subId, MsgType.MSG_TYPE_COMMAND_ACK, ack.correlation(),
                    CommandAck.newBuilder().setServerTsMicros(ack.serverTsMicros()).build());
            case CommandEvent.Result result -> session().send(subId, MsgType.MSG_TYPE_COMMAND_RESULT,
                    result.correlation(),
                    CommandResult.newBuilder().putAllPayload(FieldValues.toProtoMap(result.payload())).build());
            case CommandEvent.Reject reject -> session().send(subId, MsgType.MSG_TYPE_COMMAND_REJECT,
                    reject.correlation(), CommandReject.newBuilder().setCode(reject.code())
                            .setMessage(reject.message())
                            .addAllFieldErrors(reject.fieldErrors().stream()
                                    .map(fieldError -> CommandFieldError.newBuilder().setField(fieldError.field())
                                            .setMessage(fieldError.message()).build()).toList())
                            .build());
            case CommandEvent.Timeout timeout -> session().send(subId, MsgType.MSG_TYPE_COMMAND_TIMEOUT,
                    timeout.correlation(),
                    CommandTimeout.newBuilder().setTimeoutMs(timeout.timeoutMs()).build());
        }
    }

    private void onHello(final Session src, final SwpFrame frame) {
        final Services svc = services;
        if (svc == null) {
            // onOpen refused this socket (a required service was not up), or never ran. Refused again
            // rather than authenticated against nothing: a HELLO the container still delivers to a
            // closing socket must not reach a handshake.
            refuse(src, Refusal.SERVICE_UNAVAILABLE, null);
            return;
        }
        if (!(frame.payload() instanceof final Hello hello)) {
            refuse(src, Refusal.MALFORMED_HELLO, null);
            return;
        }
        // Reject an incompatible protocol major before the handshake (ADR-0015; additive minors ok).
        // The message names the client's version and only this server's MAJOR (doc 08 §Versioning,
        // #319): the major is already learnable by probing, the minor is told to no client, and this
        // goes out before authentication. Both halves are integers, so nothing client-supplied but
        // digits reaches the text.
        if (hello.getProto().getMajor() != SwpProtocol.VERSION_MAJOR) {
            sendPreHandshake(src, MsgType.MSG_TYPE_ERROR, error(ErrorCode.ERROR_CODE_UNSUPPORTED_VERSION,
                    unsupportedVersionMessage(hello.getProto().getMajor(), hello.getProto().getMinor())));
            refuse(src, Refusal.UNSUPPORTED_VERSION, null);
            return;
        }
        // The HELLO client app is a NON-AUTHORITATIVE label (which client build connected). It must never
        // scope server-side state: see trustedAppId(). Kept only for diagnostics/logging.
        this.clientApp = hello.getClient().getApp();
        final AuthPrincipal authenticated;
        try {
            authenticated = svc.auth().authenticate(hello.getToken());
        } catch (final TokenValidationException e) {
            sendPreHandshake(src, MsgType.MSG_TYPE_ERROR, error(ErrorCode.ERROR_CODE_UNAUTHENTICATED,
                    "authentication failed"));
            // The validator's reason (expired, wrong audience, …) is what an operator needs, and part
            // of it can be the client's own bytes: a token's `typ` is reported before its signature is
            // checked. Escaped and bounded, on the one budgeted line this refusal costs (#264).
            final AuthFailureLedger ledger = AuthFailureLedger.instance();
            if (ledger != null) {
                ledger.authFailed(Metrics.PHASE_HELLO, e.reason(), sourceAddress);
            }
            refuse(src, Refusal.UNAUTHENTICATED, e.getMessage());
            return;
        }
        this.principal = authenticated;
        // Reconnect path: rejoin the named session if it is still retained and ours.
        // This HELLO's minor rides the bind/rebind atomically (a version-gated push racing the rebind
        // must never gate on the previous binding's version, #51).
        final int negotiatedMinor = hello.getProto().getMinor();
        final Resume resume = hello.hasResume() ? hello.getResume() : null;
        if (resume != null && !resume.getSessionToken().isEmpty()) {
            final SessionManager.Resumed rebound =
                    svc.sessions().resume(resume.getSessionToken(), src, authenticated, negotiatedMinor);
            if (rebound != null) {
                final ResumableSession resumed = rebound.session();
                this.session = resumed;
                this.handshaken = true;
                try {
                    resumed.resume(resume.getLastSeqMap(), resume.getControlSeq());
                } finally {
                    // AFTER the replay, not before it as session.start precedes the WELCOME (#352): the new
                    // socket is bound already, and flushes are held off only inside resume(), so a sync
                    // audit write ahead of it would hold open the window in which a DELTA reaches the
                    // client before RESUMED and is then replayed. In a finally, because the rebind has
                    // happened even if a replay write throws (a client that drops mid-replay), and the row
                    // records the rebind; the write catches its own failures, so it masks no exception.
                    // UNCOVERED by a test, both: no seam can hold the write and time a flush into it, or
                    // fail a replay write after RESUMED.
                    final AuditGateway resumeGateway = AuditGateway.instance();
                    if (resumeGateway != null) {
                        resumeGateway.recordSessionResume(resumed.sessionId(), sourceAddress,
                                authenticated.subject(), trustedAppId(), rebound.previousAddress());
                    }
                }
                return;
            }
            // Unknown/expired/foreign token: fall through to a fresh session (new WELCOME).
        }
        final ResumableSession created = svc.sessions().create(src, authenticated, svc.backend(), negotiatedMinor);
        this.session = created;
        this.handshaken = true;
        // Server-originated session-start audit (#84). Recorded HERE — after authentication, where the
        // subject, session id and app id are all known and server-derived — rather than relying on the
        // client to report its own login over the lowest-priority telemetry lane, which cannot survive
        // the page teardown that immediately follows a login redirect. Doc 10 lists auth among the
        // server-originated events, and repository-and-audit.md puts login/logout on the SYNC (durable)
        // path, which is what recordSessionStart uses.
        final AuditGateway startGateway = AuditGateway.instance();
        if (startGateway != null) {
            startGateway.recordSessionStart(created.sessionId(), sourceAddress, authenticated.subject(),
                    trustedAppId());
        }
        // The client label is diagnostic only (which client build connected) — server-side state is scoped
        // by trustedAppId(), never by this. Logged so the distinction is visible when they disagree.
        LOG.debug("SWP handshake complete: clientLabel={} trustedApp={}",
                UntrustedText.forLog(clientApp, UntrustedText.LOG_LIMIT), trustedAppId());
        // BEFORE the WELCOME, because the capability is advertised from it (ADR-0029 §7). Bound
        // later, an already-connected client would keep believing the deployment has no such feature
        // — and keep believing it, because it never asks again.
        created.bindActionParams(ActionParamsRegistry.instance());
        created.sendWelcome();
    }

    /**
     * The refusal text for a protocol major this server does not speak (#319). The proto fields are
     * {@code uint32}; {@link Integer#toUnsignedString} prints a value above {@code 2^31} as the client
     * sent it rather than as a negative number.
     */
    static String unsupportedVersionMessage(final int clientMajor, final int clientMinor) {
        return "unsupported protocol version " + Integer.toUnsignedString(clientMajor) + "."
                + Integer.toUnsignedString(clientMinor) + ": this server speaks protocol "
                + SwpProtocol.VERSION_MAJOR;
    }

    private void onTokenRefresh(final Session src, final SwpFrame frame) {
        if (refreshRejected) {
            return;   // this socket is already closing on a refused refresh; one failure per socket
        }
        final String token = frame.payload() instanceof final TokenRefresh tr ? tr.getToken() : "";
        final AuthPrincipal refreshed;
        try {
            refreshed = services().auth().authenticate(token);
        } catch (final TokenValidationException e) {
            refreshRefused(e.reason());
            session().send(0, MsgType.MSG_TYPE_ERROR, error(ErrorCode.ERROR_CODE_TOKEN_EXPIRED,
                    "token refresh rejected"));
            close(src, CLOSE_UNAUTHORIZED, "token refresh rejected");
            return;
        }
        // A refresh must not switch identity on a live session (session fixation / privilege change).
        if (!refreshed.subject().equals(principal().subject())) {
            refreshRefused(TokenValidationException.Reason.IDENTITY_MISMATCH);
            session().send(0, MsgType.MSG_TYPE_ERROR, error(ErrorCode.ERROR_CODE_UNAUTHENTICATED,
                    "refresh identity mismatch"));
            close(src, CLOSE_UNAUTHORIZED, "refresh identity mismatch");
            return;
        }
        // Roles AND claims re-evaluated on each refresh. NOTE this write is unconditional while the
        // session update below is guarded by runIfCurrent: when a stale socket has lost the session to
        // a reconnect, this field moves and the session's does not. That is safe only because the
        // SESSION's snapshot is the single reader for scope injection — nothing injects from
        // `this.principal.claims()` — so the two cannot disagree about what a subscription was
        // scoped by (#197).
        this.principal = refreshed;
        // Update the live session's RBAC roles only while this socket still owns it (atomic wrt a
        // reconnect rebind) — a stale socket must not overwrite a resumed session's role cache. On a role-set
        // CHANGE: (1) drop any active subscription the new roles no longer entitle (#100 — a downgrade must
        // not keep streaming data authorized under the old roles), stopping the unauthorized flow FIRST, then
        // (2) nudge this session to re-fetch its entitlement-filtered metadata (#68 — a same-version
        // METADATA_UPDATE; the client re-fetches with its cached filtered etag, so the nudge etag is advisory).
        session().runIfCurrent(src, () -> {
            if (session().updateRolesAndReauthorize(refreshed.roles(), refreshed.claims())) {
                nudgeMetadataRefresh();
            }
        });
    }

    /** Push a same-version METADATA_UPDATE to THIS session so it re-fetches its entitlement-filtered doc
     *  after a role-set change (#68). No-op when metadata is unavailable. */
    private void nudgeMetadataRefresh() {
        final String appId = trustedAppId();
        if (metadata == null || appId.isBlank()) {
            return;
        }
        metadata.active(appId).ifPresent(def -> session().send(0, MsgType.MSG_TYPE_METADATA_UPDATE,
                MetadataUpdate.newBuilder()
                        .setAppId(def.appId())
                        .setVersion(def.version())
                        .setEtag(def.etag()) // advisory only: the client re-fetches with its cached filtered etag
                        .build()));
    }

    /**
     * The **authoritative** app id for scoping server-side state (audit rows, per-app theme storage).
     *
     * <p>Derived from the server's active (profile-selected) Application Definition — never from the HELLO
     * {@code client.app} label, which the client asserts and can set to anything. Using the client's label
     * meant audit rows were attributed to whatever the client claimed (the shipped worker hard-coded
     * {@code dev-harness}) and let a client choose which app's theme namespace it read and wrote.
     *
     * <p>Returns blank when metadata is not yet available; every caller must then **fail closed** rather
     * than fall back to the client label — an unscoped write is worse than a refused one.
     */
    private String trustedAppId() {
        MetadataService current = metadata;
        if (current == null) {
            // The field is captured at onOpen, where the service may not have published yet — and it was
            // never re-read, so a client that connected during startup would keep a null reference for the
            // WHOLE connection and be refused theme/settings access until it happened to reconnect.
            // Re-resolve here so a blank trusted id is genuinely transient rather than sticky.
            current = MetadataService.instance();
            this.metadata = current;
        }
        return current == null ? "" : current.activeAppId();
    }

    /**
     * Whether a settings scope-path id is one this session may address.
     *
     * <p>Settings persist one document per scope path — {@code global} or {@code app:<appId>}. The id is
     * client-supplied, so without this check a client could read, overwrite, or delete {@code app:anything}
     * within its own subject, and a LIST would return every app's settings for that user. Only the
     * server's ACTIVE app is addressable, for the same reason theme storage is scoped by
     * {@link #trustedAppId()}: the client does not get to choose which app's state it touches.
     *
     * <p>Cross-USER isolation is separately guaranteed by {@code session.subject()}; this is the
     * cross-APP boundary.
     */
    private boolean isAddressableSettingsScope(final String id) {
        if ("global".equals(id)) {
            return true;
        }
        final String app = trustedAppId();
        if (app.isBlank()) {
            return false;   // no trusted app ⇒ only `global` is addressable (handled above)
        }
        // The client encodes the id with encodeURIComponent; URLEncoder is form-encoding and differs for a
        // few characters, so accept BOTH forms rather than locking out a legitimate id on an encoding
        // mismatch. App ids are a restricted charset anyway, so in practice these coincide.
        final String raw = "app:" + app;
        final String encoded = "app:" + URLEncoder.encode(app, StandardCharsets.UTF_8);
        return raw.equals(id) || encoded.equals(id);
    }

    /**
     * ACTION_PARAMS_GET → ACTION_PARAMS (ADR-0029 §7, #148 slice 6).
     *
     * <p>The endpoint resolves the metadata and builds the index; the session applies the rules and
     * replies. The split is where the entitlement lives: the index is built from the definition
     * <strong>filtered for THIS session's roles</strong>, exactly as delivery is, so an action the
     * principal cannot see is not in it and answers "no such action". The alternative — indexing the
     * unfiltered document and checking roles afterwards — leaks the existence of an action through the
     * difference between two error codes.
     *
     * <p>The filtered ETag is passed through too, because a client holding the same VERSION but a
     * different filtered view of it resolved its id against a different set of actions.
     */
    private void onActionParams(final Session src, final ResumableSession target,
            final long correlation, final ActionParamsGet request) {
        // OUTSIDE the lifecycle lock, deliberately, and this is the whole reason the handler is shaped
        // this way. The work below is a full metadata filter (parse + rewrite), a second parse to
        // build the index, a serialize + SHA-256 for the ETag — and then a SERVICER, which from the
        // next slice is arbitrary plugin code of unbounded duration. Holding `lifecycleLock` across
        // that blocks session rebind, detach and teardown behind a plugin's round trip. The
        // notification-history read two methods down documents the same discipline; the reply is the
        // only part that needs the lock, because only the reply touches the socket.
        // The session TENURE this whole answer belongs to, read before anything it depends on. A
        // RESUME can rebind and reauthorize underneath the work below, and the roles snapshot, the
        // index and the ETag would then all describe a principal that is no longer on this socket.
        // Passing the generation down lets the reply refuse to answer on someone else's tenure.
        final long tenure = target.bindGen();
        // When the server started working on this, so the caller's deadline (1.17) is measured against
        // the work this server actually did. A receive timestamp is the only honest clock here — the
        // client's own deadline started earlier, and neither end can measure the other's.
        final long admittedNanos = System.nanoTime();
        // The rate limit is checked HERE, before the filter — everything below this line is the cost
        // it exists to bound (a full metadata filter, a second parse for the index, and a SHA-256 of
        // the whole definition), and a bound applied after them would be bounding nothing.
        if (!target.admitActionParams(src, correlation, tenure)) {
            return;
        }
        final String active = trustedAppId();
        final Optional<AppDefinition> definition =
                metadata == null ? Optional.empty() : metadata.active(active);
        // Snapshot the roles ONCE, for the same reason the metadata reply does: they are volatile, and
        // filtering the index for one set while etagging for another would compare two different views.
        final Set<String> roleSnapshot = Set.copyOf(target.roles());
        final ActionIndex index;
        final String version;
        final String etag;
        if (definition.isEmpty()) {
            index = ActionIndex.empty();
            version = "";
            etag = "";
        } else {
            final AppDefinition def = definition.get();
            final String filtered = MetadataFilter.filter(def.json(), roleSnapshot);
            index = ActionIndex.forRoles(def.json(), roleSnapshot);
            version = def.version();
            etag = MetadataFilter.etag(filtered, roleSnapshot);
        }
        target.resolveActionParams(src, correlation, request, index, version, etag, tenure, admittedNanos);
    }

    /** METADATA_GET → METADATA (doc 08): the active Application Definition, ETag-cached. */
    private void onMetadataGet(final SwpFrame frame) {
        final MetadataGet get = frame.payload() instanceof final MetadataGet g
                ? g : MetadataGet.getDefaultInstance();
        // A blank appId means "this server's app" → the active (bundled) definition, NOT the HELLO client
        // label: the monolith is single-active-app, and the active app is profile-selected (e.g. demo).
        // With metadata unavailable this stays blank and the lookup below finds nothing, rather than
        // falling back to the client's self-asserted label.
        final String active = trustedAppId();
        final String appId = get.getAppId().isBlank() ? active : get.getAppId();
        final Metadata.Builder reply = Metadata.newBuilder().setAppId(appId);
        final Optional<AppDefinition> definition =
                metadata == null ? Optional.empty() : metadata.active(appId);
        if (definition.isPresent()) {
            final AppDefinition def = definition.get();
            // Entitlement-filtered delivery (doc 09, #68): prune the definition to the affordances this
            // session's roles entitle, and key the ETag on the FILTERED content + role set so a client's
            // cache is per-role (a role change ⇒ a different tag). The subscribe/command checks stay
            // authoritative regardless — this hides UI, it is not the only enforcement point. Snapshot the
            // roles ONCE (they are volatile; a concurrent resume must not filter the body for one set and
            // etag for another).
            final Set<String> roleSnapshot = Set.copyOf(session().roles());
            final String filtered = MetadataFilter.filter(def.json(), roleSnapshot);
            final String roleEtag = MetadataFilter.etag(filtered, roleSnapshot);
            reply.setVersion(def.version()).setEtag(roleEtag);
            if (get.getEtag().equals(roleEtag)) {
                reply.setNotModified(true); // client cache is current — omit the body
            } else {
                reply.setDefinition(filtered);
            }
        }
        session().send(0, MsgType.MSG_TYPE_METADATA, frame.correlation(), reply.build());
    }

    /**
     * NOTIFICATIONS_GET → NOTIFICATIONS (doc 08 §Notification recovery, #51): the session's
     * entitlement-scoped recent history (subject + roles are server-derived, never client input), for
     * panel backfill on connect/reconnect and NOTIFICATION_GAP healing. Ordering matters: the overflow
     * episode is re-armed BEFORE the read (a drop after the rearm re-signals; the reverse order would
     * consume the gap signal against a read that missed the drop), and both state-touching steps run
     * under {@code runIfCurrent} so a stale socket that lost the session to a reconnect can neither
     * clear the new binding's episode nor emit its reply — while the history read itself (which may
     * park briefly on the drain barrier) stays OUTSIDE the lifecycle lock. Gateway not up yet → empty
     * reply, the correlated contract still holds.
     */
    private void onNotificationsGet(final Session src, final SwpFrame frame) {
        final NotificationsGet get = frame.payload() instanceof final NotificationsGet g
                ? g : NotificationsGet.getDefaultInstance();
        final NotificationGateway gateway = NotificationGateway.instance();
        if (gateway == null) {
            session().runIfCurrent(src, () -> session().send(0, MsgType.MSG_TYPE_NOTIFICATIONS,
                    frame.correlation(), Notifications.getDefaultInstance()));
            return;
        }
        if (!session().runIfCurrent(src, () -> gateway.healServed(session().sessionId()))) {
            return; // superseded by a reconnect: the new binding heals itself on WELCOME/RESUMED
        }
        final Notifications reply =
                gateway.recentAsProto(session().subject(), Set.copyOf(session().roles()), get.getLimit());
        session().runIfCurrent(src,
                () -> session().send(0, MsgType.MSG_TYPE_NOTIFICATIONS, frame.correlation(), reply));
    }

    // Owner-scoped resource CRUD (doc 08 §workspace; doc 09 §Tenancy). Every op is scoped to the
    // authenticated session's subject (`sub`), so a user only ever reaches their own resources — the
    // ownership check is the repository key, never a value the client supplies. Replies are WS_RESULT
    // with the request's correlation echoed. The "workspace", "theme", and "settings" kinds are served;
    // an unknown kind yields an empty result (forward-compat: a newer client's kind degrades, not errors).
    private void onWsGet(final SwpFrame frame) {
        final WsGet get = frame.payload() instanceof final WsGet g ? g : WsGet.getDefaultInstance();
        final WsResult.Builder reply = WsResult.newBuilder().setResource(get.getResource());
        if (workspaces != null && WORKSPACE_RESOURCE.equals(get.getResource())) {
            workspaces.get(session().subject(), get.getId())
                    .ifPresent(workspace -> reply.addEntries(entry(workspace, true)));
        } else if (themes != null && THEME_RESOURCE.equals(get.getResource()) && !trustedAppId().isBlank()) {
            themes.get(session().subject(), trustedAppId(), get.getId())
                    .ifPresent(theme -> reply.addEntries(entry(theme, true)));
        } else if (settings != null && SETTINGS_RESOURCE.equals(get.getResource())
                && isAddressableSettingsScope(get.getId())) {
            settings.get(session().subject(), get.getId())
                    .ifPresent(doc -> reply.addEntries(entry(doc, true)));
        }
        session().send(0, MsgType.MSG_TYPE_WS_RESULT, frame.correlation(), reply.build());
    }

    private void onWsPut(final SwpFrame frame) {
        final WsPut put = frame.payload() instanceof final WsPut p ? p : WsPut.getDefaultInstance();
        final WsResult.Builder reply = WsResult.newBuilder().setResource(put.getResource());
        // Empty result ⇒ rejected (oversized or at the per-user cap, doc 09); the client treats a
        // PUT that returns no entry as "not saved". A resource this server does not serve logs nothing.
        boolean served = true;
        Optional<WsEntry> stored = Optional.empty();
        if (workspaces != null && WORKSPACE_RESOURCE.equals(put.getResource())
                && !put.getId().isBlank()) {
            stored = workspaces.put(session().subject(), put.getId(), put.getName(), put.getDocument())
                    .map(w -> entry(w, true));
        } else if (themes != null && THEME_RESOURCE.equals(put.getResource()) && !put.getId().isBlank()
                && !trustedAppId().isBlank()) {
            // owner = session.subject(), app = trustedAppId() are the tenancy invariants (BOTH
            // server-derived); the client document is stored verbatim and is never trusted for
            // owner/provenance/app scope.
            stored = themes.put(session().subject(), trustedAppId(),
                            new ThemeDoc(put.getId(), put.getName(), put.getDocument(), 0L, 0L))
                    .map(t -> entry(t, true));
        } else if (settings != null && SETTINGS_RESOURCE.equals(put.getResource())
                && !put.getId().isBlank() && isAddressableSettingsScope(put.getId())) {
            // owner = session.subject() is the tenancy invariant (server-derived); the client document
            // (a {settingId: value} map for one scope path) is stored verbatim and never parsed here.
            stored = settings.put(session().subject(),
                            new SettingDoc(put.getId(), put.getName(), put.getDocument(), 0L, 0L))
                    .map(d -> entry(d, true));
        } else {
            served = false;
        }
        if (served) {
            // ONE line for all three, so no resource can be the one left logging the id raw (#267). The
            // resource is one of the three constants here; the id is the client's.
            stored.ifPresentOrElse(reply::addEntries, () -> LOG.debug(
                    "WS_PUT {} rejected (resource limit or content) for id \"{}\"", put.getResource(),
                    UntrustedText.forLog(put.getId(), UntrustedText.LOG_LIMIT)));
        }
        session().send(0, MsgType.MSG_TYPE_WS_RESULT, frame.correlation(), reply.build());
    }

    private void onWsList(final SwpFrame frame) {
        final WsList list = frame.payload() instanceof final WsList l ? l : WsList.getDefaultInstance();
        final WsResult.Builder reply = WsResult.newBuilder().setResource(list.getResource());
        if (workspaces != null && WORKSPACE_RESOURCE.equals(list.getResource())) {
            // Workspace listings carry metadata only; the document body is fetched per-resource via WS_GET.
            for (final Workspace workspace : workspaces.list(session().subject())) {
                reply.addEntries(entry(workspace, false));
            }
        } else if (themes != null && THEME_RESOURCE.equals(list.getResource())) {
            // A blank trusted app id must NOT resolve as a successful empty list: the client's
            // loadUserThemes() treats an empty result as "no saved themes", marks itself loaded, and never
            // retries — hiding the user's themes for the whole session. Refuse the frame instead so the
            // client sees a failure it can retry. (The MetadataService init reorder makes this unlikely,
            // but "unlikely" is not "impossible", and the silent-loss mode is the bad one.)
            if (trustedAppId().isBlank()) {
                // Correlated so the failure is attributable to this request: a correlated ERROR frame is the
                // resource protocol's failure channel (WS_RESULT has no success/failure discriminator), and
                // the worker now routes it to the pending request as an immediate rejection (#96) — not a
                // successful-looking empty list, which loadUserThemes() would latch as "no themes".
                LOG.warn("WS_LIST theme refused: no active app id yet");
                session().send(0, MsgType.MSG_TYPE_ERROR, frame.correlation(),
                        error(ErrorCode.ERROR_CODE_INTERNAL, "theme storage unavailable"));
                return;
            }
            // Themes are few + small, so the listing carries the full document — the client theme store
            // needs the complete definitions to populate the picker (theme-engine.md).
            for (final ThemeDoc theme : themes.list(session().subject(), trustedAppId())) {
                reply.addEntries(entry(theme, true));
            }
        } else if (settings != null && SETTINGS_RESOURCE.equals(list.getResource())) {
            // Settings documents are few (global + one per app) + small, so the listing carries the full
            // body — the client hydrates its whole settings cascade from this one round trip at login.
            for (final SettingDoc doc : settings.list(session().subject())) {
                // Filter to the scopes this session may address: a stored document for some OTHER app
                // (e.g. written before this boundary existed) must not leak into the cascade.
                if (isAddressableSettingsScope(doc.id())) {
                    reply.addEntries(entry(doc, true));
                }
            }
        }
        session().send(0, MsgType.MSG_TYPE_WS_RESULT, frame.correlation(), reply.build());
    }

    private void onWsDelete(final SwpFrame frame) {
        final WsDelete del =
                frame.payload() instanceof final WsDelete d ? d : WsDelete.getDefaultInstance();
        final WsResult.Builder reply = WsResult.newBuilder().setResource(del.getResource());
        if (workspaces != null && WORKSPACE_RESOURCE.equals(del.getResource())) {
            workspaces.delete(session().subject(), del.getId()); // idempotent; empty result either way
        } else if (themes != null && THEME_RESOURCE.equals(del.getResource()) && !trustedAppId().isBlank()) {
            themes.delete(session().subject(), trustedAppId(), del.getId()); // idempotent
        } else if (settings != null && SETTINGS_RESOURCE.equals(del.getResource())
                && isAddressableSettingsScope(del.getId())) {
            settings.delete(session().subject(), del.getId()); // idempotent
        }
        session().send(0, MsgType.MSG_TYPE_WS_RESULT, frame.correlation(), reply.build());
    }

    private static WsEntry entry(final Workspace workspace, final boolean includeDocument) {
        final WsEntry.Builder entry = WsEntry.newBuilder()
                .setId(workspace.id())
                .setName(workspace.name())
                .setRevision(workspace.revision())
                .setModifiedMs(workspace.modifiedMs());
        if (includeDocument) {
            entry.setDocument(workspace.document());
        }
        return entry.build();
    }

    private static WsEntry entry(final ThemeDoc theme, final boolean includeDocument) {
        final WsEntry.Builder entry = WsEntry.newBuilder()
                .setId(theme.id())
                .setName(theme.name())
                .setRevision(theme.revision())
                .setModifiedMs(theme.modifiedMs());
        if (includeDocument) {
            entry.setDocument(theme.documentJson());
        }
        return entry.build();
    }

    private static WsEntry entry(final SettingDoc doc, final boolean includeDocument) {
        final WsEntry.Builder entry = WsEntry.newBuilder()
                .setId(doc.id())
                .setName(doc.name())
                .setRevision(doc.revision())
                .setModifiedMs(doc.modifiedMs());
        if (includeDocument) {
            entry.setDocument(doc.documentJson());
        }
        return entry.build();
    }

    private void onBye(final Session src, final String reason) {
        // End only if this socket still owns the session (atomic wrt a concurrent reconnect rebind);
        // an old socket's stray BYE must not tear down the session a newer socket just resumed.
        final ResumableSession current = session;
        if (current != null && current.endIfCurrent(src)) {
            // Audit the session end HERE, where endIfCurrent has won — not in @OnClose, which only
            // detaches for the resume window and would fire on every transient disconnect (#84).
            final AuditGateway gateway = AuditGateway.instance();
            final AuthPrincipal who = principal;
            if (gateway != null && who != null) {
                gateway.recordSessionEnd(current.sessionId(), sourceAddress, who.subject(), trustedAppId(),
                        reason.isBlank() ? "bye" : reason);
            }
            services().sessions().unregister(current);
        }
        close(src, CLOSE_NORMAL, "bye");
    }

    /**
     * The socket closed: the session, if the handshake made one, is detached and kept for the retention
     * window so a reconnect can resume it (a no-op if a reconnect already rebound it); a close alone never
     * ends the session at once, as a {@code BYE} does.
     *
     * @param src the socket that closed
     */
    @OnClose
    public void onClose(final Session src) {
        final ResumableSession current = session;
        if (current != null) {
            services().sessions().detach(current, src); // keep for the retention window; resume can rebind
        }
        LOG.debug("SWP socket closed");
    }

    /**
     * A container-reported error, logged only. Before the handshake it is one line from the pre-auth log
     * budget, with a stack only for a server fault; after it, a socket I/O failure is INFO without a stack,
     * and anything else is WARN with one.
     *
     * @param src the socket the error belongs to
     * @param t   the error
     */
    @OnError
    public void onError(final Session src, final Throwable t) {
        if (!handshaken) {
            // Reachable with no frame at all: complete the upgrade, drop the TCP connection, and
            // Tomcat reports an EOFException here. A WARN with a stack trace per connection is the
            // most a stranger could cost the log, so it is one budgeted line, no stack (#264).
            // A container IOException (EOF, bad framing) is the stranger's doing and gets no stack. Anything
            // else here is a server fault and keeps its stack — still budgeted, so volume stays bounded.
            preAuthLine("SWP error before handshake: " + t.getClass().getSimpleName(),
                    isContainerIo(t) ? null : t);
            return;
        }
        // After it, the same split (#267): an authenticated client dropping its TCP connection — or a
        // laptop going to sleep — is Tomcat's EOF here, once per disconnect, and is not a server fault.
        if (isContainerIo(t)) {
            LOG.info("SWP error: {}", t.getClass().getSimpleName());
        } else {
            LOG.warn("SWP error", t);
        }
    }

    /** An I/O failure of the socket itself: the peer's doing, not the server's, so no stack trace. */
    private static boolean isContainerIo(final Throwable t) {
        return t instanceof IOException || t instanceof UncheckedIOException;
    }

    private static Pong pong(final SwpFrame ping) {
        final long echo = ping.payload() instanceof final Ping p ? p.getTs() : 0L;
        return Pong.newBuilder().setEchoTs(echo).setTs(System.currentTimeMillis()).build();
    }

    private static Error error(final ErrorCode code, final String message) {
        return Error.newBuilder().setCode(code).setMessage(message).build();
    }

    /** Sends a frame before any session exists (pre-handshake rejections); best-effort, then close. */
    private void sendPreHandshake(final Session src, final MsgType type, final Message payload) {
        final byte[] bytes =
                codec.encodeProto(new SwpFrame(preSeq.incrementAndGet(), type, 0, 0, payload));
        try {
            src.getBasicRemote().sendBinary(ByteBuffer.wrap(bytes));
        } catch (final IOException e) {
            // A client that hangs up on its own refusal; budgeted like every pre-handshake line (#264).
            preAuthLine("SWP pre-handshake send failed: " + e.getClass().getSimpleName(), null);
        }
    }

    /**
     * A refused token refresh: counted, and audited per event with the identity this session already
     * has (ADR-0044 D3) — at most once per socket, by the latch.
     */
    private void refreshRefused(final TokenValidationException.Reason reason) {
        refreshRejected = true;
        final AuthFailureLedger ledger = AuthFailureLedger.instance();
        if (ledger != null) {
            ledger.authFailed(Metrics.PHASE_REFRESH, reason, sourceAddress);
        }
        final AuditGateway gateway = AuditGateway.instance();
        if (gateway != null) {
            gateway.recordTokenRefreshRejected(session().sessionId(), sourceAddress, principal().subject(),
                    trustedAppId(), reason.tag());
        }
    }

    /**
     * Refuse a connection before its handshake: counted, never budgeted (ADR-0044 D2), then closed with
     * the one budgeted log line (#264). Every pre-handshake close goes through here.
     */
    private void refuse(final Session src, final Refusal refusal, final @Nullable String detail) {
        final AuthFailureLedger ledger = AuthFailureLedger.instance();
        if (ledger != null) {
            ledger.refused(refusal.tag);
        }
        close(src, refusal.code, refusal.wire, detail);
    }

    private void close(final Session src, final int code, final String reason) {
        close(src, code, reason, null);
    }

    /**
     * Closes with a FIXED {@code reason} (it goes on the wire); {@code detail}, if any, is logged only,
     * escaped and bounded. Before the handshake the line is budgeted: anyone can cause it (#264).
     */
    private void close(final Session src, final int code, final String reason, final @Nullable String detail) {
        // Quoted, so the client's text is one value however a log parser splits the line: unquoted,
        // a detail of `x level=ERROR` hands a key=value parser a field the server never wrote.
        final String logged = detail == null ? reason
                : reason + ": \"" + UntrustedText.forLog(detail, UntrustedText.LOG_LIMIT) + "\"";
        if (handshaken) {
            LOG.info("SWP closing ({}): {}", code, logged);
        } else {
            preAuthLine("SWP closing before handshake (" + code + "): " + logged, null);
        }
        try {
            src.close(new CloseReason(() -> code, reason));
        } catch (final IOException e) {
            if (handshaken) {
                LOG.warn("SWP close failed", e);
            } else {
                preAuthLine("SWP close failed before handshake: " + e.getClass().getSimpleName(), null);
            }
        }
    }

    /**
     * One line that a connection can cause before it authenticates: INFO, through the JVM-wide
     * {@link #PRE_AUTH_LOG} budget, carrying the count of any lines the budget dropped. {@code line} must
     * be server-written or already escaped; {@code fault}, if given, is a server-side failure whose stack
     * is worth its place in the budget (#264).
     */
    private static void preAuthLine(final String line, final @Nullable Throwable fault) {
        final long dropped = PRE_AUTH_LOG.admit();
        if (dropped == LogBudget.SUPPRESSED) {
            return;
        }
        final String text = dropped == 0 ? line : line + " (" + dropped + " similar lines suppressed)";
        if (fault == null) {
            LOG.info("{}", text);
        } else {
            LOG.info("{}", text, fault);
        }
    }
}
