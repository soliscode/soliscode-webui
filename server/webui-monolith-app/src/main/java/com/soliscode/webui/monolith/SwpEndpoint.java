package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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

import com.google.protobuf.ByteString;
import com.google.protobuf.Message;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.conflation.ConflationScheduler;
import com.soliscode.webui.protocol.SwpProtocol;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.v1.Delta;
import com.soliscode.webui.protocol.v1.Error;
import com.soliscode.webui.protocol.v1.ErrorCode;
import com.soliscode.webui.protocol.v1.FieldValue;
import com.soliscode.webui.protocol.v1.Hello;
import com.soliscode.webui.protocol.v1.MsgType;
import com.soliscode.webui.protocol.v1.Ping;
import com.soliscode.webui.protocol.v1.Pong;
import com.soliscode.webui.protocol.v1.Row;
import com.soliscode.webui.protocol.v1.RowMove;
import com.soliscode.webui.protocol.v1.RowRef;
import com.soliscode.webui.protocol.v1.Subscribe;
import com.soliscode.webui.protocol.v1.SubscribeReject;
import com.soliscode.webui.protocol.v1.SubscribeRejectCode;
import com.soliscode.webui.protocol.v1.SubscribeUpdate;
import com.soliscode.webui.protocol.v1.Subscribed;
import com.soliscode.webui.protocol.v1.TokenRefresh;
import com.soliscode.webui.protocol.v1.ViewportUpdate;
import com.soliscode.webui.protocol.v1.Welcome;
import com.soliscode.webui.view.RowFilter;
import com.soliscode.webui.view.SortKey;
import com.soliscode.webui.view.ViewDelta;
import com.soliscode.webui.view.ViewDeltaSink;
import com.soliscode.webui.view.ViewInstance;
import com.soliscode.webui.view.Viewport;

/**
 * SWP session endpoint (one prototype instance per connection). Completes the HELLO⇒WELCOME
 * handshake and PING⇒PONG heartbeats (M0), and serves M1 subscriptions: SUBSCRIBE creates a view
 * over the shared {@link MarketDataBackend} table, conflates its deltas per connection, and streams
 * conflated DELTA frames; VIEWPORT/SUBSCRIBE_UPDATE adjust it; UNSUBSCRIBE tears it down.
 *
 * <p>Ordering and lock discipline: the view's seed is buffered in a {@link SubSink} and the
 * conflation subscription is registered <em>after</em> SUBSCRIBED is sent, so no DELTA precedes
 * SUBSCRIBED and the lock order is acyclic (table → subSink → conflation-state → send). v1 delivers
 * the initial viewport as the first conflated DELTA's upserts; the dedicated chunked, priority-lane
 * SNAPSHOT message (defined in the protocol) is wired in a later increment.
 *
 * <p>The container instantiates one endpoint per connection (not a Spring bean — per-session state
 * must not be shared), so the shared backend is obtained from {@link MarketDataBackend#instance()}.
 */
@ServerEndpoint("/swp")
public final class SwpEndpoint {

    private static final Logger log = LoggerFactory.getLogger(SwpEndpoint.class);
    private static final int HEARTBEAT_MS = 5000;
    private static final int DEFAULT_CADENCE_MS = 100;
    private static final int DEFAULT_LIMIT = 100;
    // WebSocket close codes (gateway.md): 1000 normal, 4400 protocol violation, 4401 unauthorized.
    private static final int CLOSE_NORMAL = 1000;
    private static final int CLOSE_PROTOCOL = 4400;
    private static final int CLOSE_UNAUTHORIZED = 4401;

    private final SwpCodec codec = new SwpCodec();
    private final AtomicLong seq = new AtomicLong(0);
    private final String sessionId = "s-" + UUID.randomUUID().toString().substring(0, 8);
    private final Map<Integer, ViewInstance> views = new ConcurrentHashMap<>();
    private final Map<Integer, Long> lastTotal = new ConcurrentHashMap<>();
    private final Object sendLock = new Object();

    private MarketDataBackend backend;
    private Session session;
    private ConflationScheduler conflation;
    private AuthService auth;
    private AuthPrincipal principal;
    private boolean handshaken;

    @OnOpen
    public void onOpen(final Session newSession) {
        this.session = newSession;
        this.backend = MarketDataBackend.instance();
        this.auth = AuthService.instance();
        if (this.backend == null || this.auth == null) {
            // Startup/shutdown window: the data backend / auth service is not available yet.
            close(newSession, CLOSE_PROTOCOL, "service unavailable");
            return;
        }
        this.conflation = new ConflationScheduler(this::onConflatedFlush);
        this.conflation.start(DEFAULT_CADENCE_MS);
        log.info("SWP open: session={}", sessionId);
    }

    @OnMessage
    public void onMessage(final byte[] data, final Session src) {
        // @OnMessage is single-threaded per session (Jakarta WebSocket contract): the handshake
        // flag and view bookkeeping on this path need no synchronization (sends are locked because
        // the conflation timer thread also writes).
        final SwpFrame frame = codec.decodeProto(data);
        if (!handshaken) {
            if (frame.type() == MsgType.MSG_TYPE_HELLO) {
                onHello(src, frame);
            } else {
                close(src, CLOSE_PROTOCOL, "expected HELLO");
            }
            return;
        }
        switch (frame.type()) {
            case MSG_TYPE_PING -> sendRaw(0, MsgType.MSG_TYPE_PONG, pong(frame));
            case MSG_TYPE_TOKEN_REFRESH -> onTokenRefresh(src, frame);
            case MSG_TYPE_BYE -> close(src, CLOSE_NORMAL, "bye");
            case MSG_TYPE_SUBSCRIBE -> onSubscribe(frame);
            case MSG_TYPE_VIEWPORT -> onViewport(frame);
            case MSG_TYPE_SUBSCRIBE_UPDATE -> onSubscribeUpdate(frame);
            case MSG_TYPE_UNSUBSCRIBE -> onUnsubscribe(frame);
            case MSG_TYPE_HELLO -> log.debug("SWP duplicate HELLO ignored on session={}", sessionId);
            default -> log.debug("SWP ignoring {} on session={}", frame.type(), sessionId);
        }
    }

    private void onHello(final Session src, final SwpFrame frame) {
        if (!(frame.payload() instanceof final Hello hello)) {
            close(src, CLOSE_PROTOCOL, "malformed HELLO");
            return;
        }
        // Reject an incompatible protocol major before the handshake (ADR-0015; additive minors ok).
        if (hello.getProto().getMajor() != SwpProtocol.VERSION_MAJOR) {
            sendRaw(0, MsgType.MSG_TYPE_ERROR, error(ErrorCode.ERROR_CODE_UNSUPPORTED_VERSION,
                    "unsupported protocol version"));
            close(src, CLOSE_PROTOCOL, "unsupported protocol version");
            return;
        }
        try {
            this.principal = auth.authenticate(hello.getToken());
        } catch (final TokenValidationException e) {
            log.info("SWP auth rejected on session={}: {}", sessionId, e.getMessage());
            sendRaw(0, MsgType.MSG_TYPE_ERROR, error(ErrorCode.ERROR_CODE_UNAUTHENTICATED,
                    "authentication failed"));
            close(src, CLOSE_UNAUTHORIZED, "unauthenticated");
            return;
        }
        handshaken = true;
        log.info("SWP authenticated session={} user={} roles={}",
                sessionId, principal.username(), principal.roles());
        sendRaw(0, MsgType.MSG_TYPE_WELCOME, welcome());
    }

    private void onTokenRefresh(final Session src, final SwpFrame frame) {
        final String token = frame.payload() instanceof final TokenRefresh tr ? tr.getToken() : "";
        final AuthPrincipal refreshed;
        try {
            refreshed = auth.authenticate(token);
        } catch (final TokenValidationException e) {
            sendRaw(0, MsgType.MSG_TYPE_ERROR, error(ErrorCode.ERROR_CODE_TOKEN_EXPIRED,
                    "token refresh rejected"));
            close(src, CLOSE_UNAUTHORIZED, "token refresh rejected");
            return;
        }
        // A refresh must not switch identity on a live session (session fixation / privilege change).
        if (!refreshed.subject().equals(principal.subject())) {
            sendRaw(0, MsgType.MSG_TYPE_ERROR, error(ErrorCode.ERROR_CODE_UNAUTHENTICATED,
                    "refresh identity mismatch"));
            close(src, CLOSE_UNAUTHORIZED, "refresh identity mismatch");
            return;
        }
        this.principal = refreshed; // roles re-evaluated on each refresh
    }

    @OnClose
    public void onClose(final Session src) {
        for (final ViewInstance view : views.values()) {
            view.close();
        }
        views.clear();
        if (conflation != null) {
            conflation.close();
        }
        lastTotal.clear();
        log.info("SWP close: session={}", sessionId);
    }

    @OnError
    public void onError(final Session src, final Throwable t) {
        log.warn("SWP error: session={}", sessionId, t);
    }

    private void onSubscribe(final SwpFrame frame) {
        final int subId = frame.subId();
        final Subscribe sub = (Subscribe) frame.payload();
        if (!MarketDataBackend.TABLE_REF.equals(sub.getTableRef())) {
            sendRaw(subId, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SubscribeReject.newBuilder()
                    .setCode(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNKNOWN_TABLE)
                    .setMessage("unknown table: " + sub.getTableRef())
                    .build());
            return;
        }
        // A re-SUBSCRIBE on a live subId tears the old subscription down first (no leak).
        final ViewInstance previous = views.remove(subId);
        if (previous != null) {
            previous.close();
            conflation.deregister(subId);
        }
        // Buffer the view seed; register conflation only after SUBSCRIBED so no DELTA precedes it.
        final SubSink subSink = new SubSink(conflation, subId);
        final ViewInstance view = backend.table().createView(
                RowFilter.all(), mapSort(sub.getSortList()), mapViewport(sub), subSink);
        sendRaw(subId, MsgType.MSG_TYPE_SUBSCRIBED, Subscribed.newBuilder()
                .addAllSchema(backend.schema())
                .setTotalRows(view.membershipSize())
                .build());
        final ViewDeltaSink conflationSink = conflation.register(subId);
        subSink.activate(conflationSink);
        views.put(subId, view);
        conflation.flush(subId);
    }

    private void onViewport(final SwpFrame frame) {
        final ViewInstance view = views.get(frame.subId());
        if (view != null && frame.payload() instanceof final ViewportUpdate update) {
            view.setViewport(mapViewport(update.getViewport()));
        }
    }

    private void onSubscribeUpdate(final SwpFrame frame) {
        final ViewInstance view = views.get(frame.subId());
        if (view != null && frame.payload() instanceof final SubscribeUpdate update) {
            view.updateSort(mapSort(update.getSortList()));
        }
    }

    private void onUnsubscribe(final SwpFrame frame) {
        final int subId = frame.subId();
        final ViewInstance view = views.remove(subId);
        if (view != null) {
            view.close();
        }
        // Deregister first (stops further flushes for this sub) before dropping its total, so an
        // in-flight flush can't re-stamp lastTotal after removal.
        conflation.deregister(subId);
        lastTotal.remove(subId);
    }

    /** Conflation flush callback (timer or explicit): encode and send one DELTA per subscription. */
    private void onConflatedFlush(final int subId, final List<ViewDelta> batch) {
        // Carry the authoritative current total on every DELTA: the conflation batch only includes
        // a TotalRows when it changed, but a uint64 wire field defaults to 0, so stamp the tracked
        // value or the client's total would flip to 0 on a no-membership-change flush.
        long total = lastTotal.getOrDefault(subId, 0L);
        for (final ViewDelta event : batch) {
            if (event instanceof final ViewDelta.TotalRows totalRows) {
                total = totalRows.total();
            }
        }
        lastTotal.put(subId, total);
        sendRaw(subId, MsgType.MSG_TYPE_DELTA, buildDelta(batch, total));
    }

    static Delta buildDelta(final List<ViewDelta> batch, final long totalRows) {
        final Delta.Builder delta = Delta.newBuilder();
        for (final ViewDelta event : batch) {
            switch (event) {
                case ViewDelta.Enter enter ->
                        delta.addUpserts(toRow(enter.rank(), enter.key(), enter.fields()));
                case ViewDelta.Patch patch ->
                        delta.addPatches(toRow(patch.rank(), patch.key(), patch.changed()));
                case ViewDelta.Leave leave -> delta.addDeletes(RowRef.newBuilder()
                        .setIndex(leave.rank()).setKey(leave.key().value()).build());
                case ViewDelta.Move move -> delta.addMoves(RowMove.newBuilder()
                        .setFromIndex(move.fromRank()).setToIndex(move.toRank())
                        .setKey(move.key().value()).build());
                case ViewDelta.TotalRows ignored -> { /* folded into totalRows by the caller */ }
            }
        }
        return delta.setTotalRows(totalRows).setFreshnessTs(System.currentTimeMillis() * 1_000L).build();
    }

    private static Row toRow(final int index, final RecordKey key, final FieldMap fields) {
        final Row.Builder row = Row.newBuilder().setIndex(index).setKey(key.value());
        for (final String column : fields.columns()) {
            row.putFields(column, toFieldValue(fields.get(column)));
        }
        return row.build();
    }

    private static FieldValue toFieldValue(final Object value) {
        final FieldValue.Builder fv = FieldValue.newBuilder();
        // Type-driven mapping (schema-aware ENUM/TIMESTAMP encoding is a later refinement):
        // a Long carries INT64 or TIMESTAMP, a String carries STRING or ENUM.
        if (value instanceof final String s) {
            fv.setStringValue(s);
        } else if (value instanceof final Long l) {
            fv.setInt64Value(l);
        } else if (value instanceof final Double d) {
            fv.setFloat64Value(d);
        } else if (value instanceof final BigDecimal bd) {
            fv.setDecimalValue(bd.toPlainString());
        } else if (value instanceof final Boolean b) {
            fv.setBoolValue(b);
        } else if (value instanceof final byte[] bytes) {
            fv.setBytesValue(ByteString.copyFrom(bytes));
        }
        return fv.build();
    }

    private static List<SortKey> mapSort(final List<com.soliscode.webui.protocol.v1.SortKey> sort) {
        final List<SortKey> result = new ArrayList<>(sort.size());
        for (final com.soliscode.webui.protocol.v1.SortKey key : sort) {
            result.add(key.getDir() == com.soliscode.webui.protocol.v1.SortDir.SORT_DIR_DESC
                    ? SortKey.desc(key.getColumn()) : SortKey.asc(key.getColumn()));
        }
        return result;
    }

    private static Viewport mapViewport(final Subscribe sub) {
        return sub.hasViewport() ? mapViewport(sub.getViewport()) : Viewport.of(0, DEFAULT_LIMIT);
    }

    private static Viewport mapViewport(final com.soliscode.webui.protocol.v1.Viewport viewport) {
        final int first = viewport.getFirst();
        final int last = viewport.getLast();
        return Viewport.of(first, last >= first ? last - first + 1 : 0);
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

    private static Error error(final ErrorCode code, final String message) {
        return Error.newBuilder().setCode(code).setMessage(message).build();
    }

    private void sendRaw(final int subId, final MsgType type, final Message payload) {
        // The @OnMessage thread and the conflation timer thread both write. Assign seq *and* send
        // under the same lock so wire seq is monotonic (no reordering between the two writers), and
        // propagate failure so a failed DELTA is not committed by conflation (it retries — D2).
        synchronized (sendLock) {
            final byte[] bytes =
                    codec.encodeProto(new SwpFrame(seq.incrementAndGet(), type, subId, 0, payload));
            try {
                session.getBasicRemote().sendBinary(ByteBuffer.wrap(bytes));
            } catch (final IOException e) {
                throw new UncheckedIOException("SWP send failed: session=" + sessionId, e);
            }
        }
    }

    private void close(final Session src, final int code, final String reason) {
        log.info("SWP closing session={} ({}): {}", sessionId, code, reason);
        try {
            src.close(new CloseReason(() -> code, reason));
        } catch (final IOException e) {
            log.warn("SWP close failed: session={}", sessionId, e);
        }
    }

    /**
     * Buffers a view's seed deltas until {@link #activate}, which feeds the whole seed to conflation
     * atomically (via {@link ConflationScheduler#acceptAll}) and then forwards subsequent deltas
     * live. This guards the window between view creation and conflation registration so nothing is
     * lost, SUBSCRIBED still precedes the first DELTA, and the seed is never split across DELTAs.
     */
    private static final class SubSink implements ViewDeltaSink {

        private final ConflationScheduler scheduler;
        private final int subId;
        private final List<ViewDelta> buffer = new ArrayList<>();
        private ViewDeltaSink liveSink;
        private boolean live;

        private SubSink(final ConflationScheduler conflationScheduler, final int subscriptionId) {
            this.scheduler = conflationScheduler;
            this.subId = subscriptionId;
        }

        @Override
        public synchronized void onViewDelta(final ViewDelta delta) {
            if (live) {
                liveSink.onViewDelta(delta);
            } else {
                buffer.add(delta);
            }
        }

        synchronized void activate(final ViewDeltaSink sink) {
            // Drain the buffered seed under one conflation lock, then go live (no interleave: this
            // method and onViewDelta share the monitor, so no live delta jumps ahead of the seed).
            scheduler.acceptAll(subId, buffer);
            buffer.clear();
            this.liveSink = sink;
            this.live = true;
        }
    }
}
