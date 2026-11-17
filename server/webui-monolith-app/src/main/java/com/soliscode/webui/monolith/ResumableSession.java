package com.soliscode.webui.monolith;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.websocket.Session;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.protobuf.Message;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.conflation.ConflationScheduler;
import com.soliscode.webui.monolith.ResumeBuffer.SentFrame;
import com.soliscode.webui.protocol.codec.SwpCodec;
import com.soliscode.webui.protocol.codec.SwpFrame;
import com.soliscode.webui.protocol.generated.v1.ActionParams;
import com.soliscode.webui.protocol.generated.v1.ActionParamsError;
import com.soliscode.webui.protocol.generated.v1.ActionParamsGet;
import com.soliscode.webui.protocol.generated.v1.Locate;
import com.soliscode.webui.protocol.generated.v1.Located;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.protocol.generated.v1.Range;
import com.soliscode.webui.protocol.generated.v1.Ranged;
import com.soliscode.webui.protocol.generated.v1.RefreshOutcome;
import com.soliscode.webui.protocol.generated.v1.Refreshed;
import com.soliscode.webui.protocol.generated.v1.ResumeVerdict;
import com.soliscode.webui.protocol.generated.v1.Resumed;
import com.soliscode.webui.protocol.generated.v1.SubResume;
import com.soliscode.webui.protocol.generated.v1.SubState;
import com.soliscode.webui.protocol.generated.v1.Subscribe;
import com.soliscode.webui.protocol.generated.v1.SubscribeReject;
import com.soliscode.webui.protocol.generated.v1.SubscribeRejectCode;
import com.soliscode.webui.protocol.generated.v1.SubscribeUpdate;
import com.soliscode.webui.protocol.generated.v1.Subscribed;
import com.soliscode.webui.protocol.generated.v1.TableHealth;
import com.soliscode.webui.protocol.generated.v1.ViewportUpdate;
import com.soliscode.webui.protocol.generated.v1.Welcome;
import com.soliscode.webui.transport.spi.TableScope;
import com.soliscode.webui.view.FilterCompileException;
import com.soliscode.webui.view.LocateResult;
import com.soliscode.webui.view.RangeResult;
import com.soliscode.webui.view.RowFilter;
import com.soliscode.webui.view.RowFilters;
import com.soliscode.webui.view.SortKey;
import com.soliscode.webui.view.SubscriptionView;
import com.soliscode.webui.view.ViewDelta;
import com.soliscode.webui.view.ViewDeltaSink;
import com.soliscode.webui.view.Viewport;

/**
 * Durable per-session state that <b>outlives the WebSocket</b> (doc 06 session-manager; doc 08
 * §resume). Owns the session-scoped {@code seq}, the per-subscription views + conflation, and a
 * bounded {@link ResumeBuffer} of sent frames. The socket is bound on connect and re-bound on
 * resume; while detached the conflation keeps flushing into the buffer so a quick reconnect can
 * replay exactly what was missed, and a long one overflows the buffer into a per-subscription GAP.
 *
 * <p>Lock discipline: {@code seq} assignment, buffer append, and the socket write happen together
 * under {@code sendLock} (reentrant), so wire order matches seq order across the @OnMessage thread
 * and the conflation timer thread, and a resume's RESUMED+replay can't interleave with a live flush.
 */
final class ResumableSession {

    private static final Logger LOG = LoggerFactory.getLogger(ResumableSession.class);
    private static final int HEARTBEAT_MS = 5000;
    private static final int DEFAULT_CADENCE_MS = 100;
    // Welcome capability advertising the LOCATE row-locator query (full-table type-ahead, #53).
    private static final String CAPABILITY_LOCATE = "locate";
    // A type-ahead prefix beyond this cannot be a real prefix; a longer one fails closed (matches
    // RowFilters.MAX_VALUE_LENGTH intent) so a client cannot spam giant-prefix LOCATE frames.
    private static final int MAX_LOCATE_PREFIX = 256;
    // Welcome capability advertising the RANGE key-range query (selection across an unloaded anchor, #53).
    private static final String CAPABILITY_RANGE = "range";
    // Welcome capability advertising the NOTIFICATIONS_GET recent-history query (gap/heal recovery, #51).
    private static final String CAPABILITY_NOTIFICATION_RECOVERY = "notification-recovery";
    // Welcome capability advertising ACTION_PARAMS_GET (ADR-0029 §7, #148). Advertised ONLY when a
    // servicer is bound: the string is a statement about this deployment, not about this build, and a
    // client that hears it stops falling back to the values its document declares.
    private static final String CAPABILITY_ACTION_PARAMS = "action-params";
    // Welcome capability advertising Subscribe.params — a subscription may carry a SCOPE (ADR-0035,
    // #184). Unconditional, unlike "action-params": this one is a statement about the BUILD, because
    // whether any table is parameterised is a property of the document and can change on a republish
    // without a new session. A client that hears it and subscribes to an unparameterised table simply
    // sends no params.
    //
    // The gate matters in the other direction. proto3 DISCARDS an unknown field, so a client that
    // sent params to a server without this capability would be served the table UNSCOPED — another
    // directory's files, with nothing anywhere reporting it. Every comparable SWP addition is gated
    // the same way, and for weaker reasons than this one.
    private static final String CAPABILITY_TABLE_PARAMS = "table-params";

    /**
     * The whole cold-paint contract, named as one capability (slice 3b-i): the widened `SUB_STATE`,
     * the forced greeting after SUBSCRIBED, and the unconditional first re-assert on resume.
     */
    private static final String CAPABILITY_SUB_STATE_PENDING = "sub-state-pending";

    /** `SUB_STATE.pending` requires this minor; below it the frame carries `incomplete` alone. */
    private static final int SUB_STATE_PENDING_MINOR = 21;

    /**
     * Manual re-reads of a subscription's scope (ADR-0035 slice 4d).
     *
     * <p>Gated because the CONTROL must not be offered where the frame would go unanswered: a client
     * against an older server would render a button, send a REFRESH nothing decodes, and wait for an
     * answer that cannot come — which is the pending-with-no-answer failure this slice is shaped
     * around, arriving by way of the version skew rather than the design.
     */
    private static final String CAPABILITY_REFRESH = "refresh";

    /**
     * ACTION_PARAMS_GET per second, per session. A form or a dropdown OPENS on a user gesture, so this
     * is far above anything a person generates and only bites on a client in a loop or a hostile one —
     * which is the case worth bounding, because each request costs a metadata filter before it costs a
     * servicer anything.
     */
    private static final double ACTION_PARAMS_PER_SECOND = 5.0;
    // A RANGE spanning more rows than this, or whose keys exceed the byte budget, truncates (no keys) rather
    // than partial-selecting. The byte budget keeps one RANGED reply well under the 1 MB default max frame
    // size and a small fraction of the resume buffer, whatever the key lengths.
    private static final int MAX_RANGE_KEYS = 10_000;
    private static final long MAX_RANGE_KEY_BYTES = 512L * 1024;

    private final String sessionId;
    private final String resumeToken;
    private final String subject;

    /**
     * What this session can supply per claim — every {@code principal} param's value (#197).
     *
     * <p>NOT final: a token carries different claims than the last. Written only by the two
     * reauthorize paths, read only on the subscribe path, all three under {@code lifecycleLock}
     * ({@code runIfCurrent} holds it for a whole handler) — which is what makes "a new subscription
     * is injected under the CURRENT snapshot" enforced rather than likely.
     */
    private SessionClaimValues claims;
    private final ResourceAuthorizer authorizer;
    private final SessionLimits limits;
    // The session's role set (doc 09); re-evaluated on every TOKEN_REFRESH / resume.
    private volatile Set<String> roles;

    /** How a forced drop is reported, and which kind is audited (#233). */
    private final SubscriptionRejects rejects;

    /** WHICH live subscriptions must go, asked of the gate as it stands now (#233). */
    private final SubscriptionSweep sweep;
    /**
     * The SCOPE each live subscription holds (ADR-0035): sub id → (table, params).
     *
     * <p>Two readers with different needs. The cap counts DISTINCT scopes, because two panels on one
     * directory cost one source subscription, not two. The demand coordinator unions them across
     * sessions, which is what turns a user's navigation into a source being told what to load — so a
     * subscription dropped without removing its entry here leaks a scope, and the source keeps
     * enumerating a directory nobody is looking at.
     */
    private final Map<Integer, TableScope> scopes = new ConcurrentHashMap<>();
    // SUBSCRIBE and manual-REFRESH rate buckets (touched only on the single-threaded message path).
    private final RateBucket subscribeTokens;
    private final RateBucket refreshTokens;
    private final MarketDataBackend backend;
    private final SwpCodec codec = new SwpCodec();
    private final AtomicLong seq = new AtomicLong(0);
    private final Map<Integer, SubscriptionView> views = new ConcurrentHashMap<>();
    /**
     * The ADR-0029 §7 servicer, or {@code null} when this deployment has none — which is every
     * deployment until the {@code ActionPlugin} SPI lands. Null is not a degraded mode: the capability
     * is then never advertised, so a client never asks, and its controls fall back to what the
     * document declares. Volatile because WELCOME is built on the connect thread and a bind may come
     * from wiring on another.
     */
    // ACTION_PARAMS_GET token bucket, same shape as the SUBSCRIBE one and touched from the same
    // per-socket message thread. This is the bound the ADR's "one in flight per session" was reaching
    // for and could not deliver: the cost is a metadata filter, a second parse for the index and a
    // SHA-256 of the whole definition, all spent BEFORE a servicer is reached — so the only place a
    // bound bites is before the filter, and an in-flight slot cannot refuse the request a user
    // actually wants (the newest one) without inverting the client's own supersession rule.
    private final RateBucket actionParamsTokens = new RateBucket(() -> ACTION_PARAMS_PER_SECOND);
    private volatile @Nullable ActionParamsService actionParams;   // null: this deployment services none
    // Per-subscription column types, so a SUBSCRIBE_UPDATE can recompile its user filter (tables.md T8).
    private final Map<Integer, Map<String, FieldType>> subFieldTypes = new ConcurrentHashMap<>();
    private final Map<Integer, Long> lastTotal = new ConcurrentHashMap<>();
    // Per-subscription table ref, so a role downgrade can re-run canSubscribe against each active sub (#100).
    private final Map<Integer, String> subTableRefs = new ConcurrentHashMap<>();
    /**
     * The last `SUB_STATE` each subscription was sent — the suppression's memory.
     *
     * <p>WRITTEN under `sendLock`, which is what makes the compare-and-send atomic. It is also
     * REMOVED from on the teardown paths without it, deliberately: an entry for a sub id nobody
     * holds can only be stale, and taking the send lock to forget one would order a teardown
     * behind whatever is currently writing to a socket.
     */
    private final Map<Integer, SubState> lastSubState = new ConcurrentHashMap<>();
    /**
     * Which OCCUPANT of each sub id is current (ADR-0035 slice 4d).
     *
     * <p>A sub id is not a durable address: a client can drop it and re-SUBSCRIBE it to another table
     * while a source read is running for the old one, and no lock spans a source read. Every
     * subscribe stamps a new tenure, so an answer that comes back to a moved id can be recognised and
     * dropped instead of delivered to whoever holds that id now.
     */
    private final Map<Integer, Long> subTenure = new ConcurrentHashMap<>();
    /**
     * Which claims each subscription was scoped by, and what a claim change invalidates (#197). Its
     * own class: it holds the three rules that make the record trustworthy and needs no socket.
     */
    private final InjectedClaims injectedClaims = new InjectedClaims();
    /**
     * What each live subscription's table MEANT when it was validated (ADR-0035 §5).
     *
     * <p>A SUBSCRIBE_UPDATE re-resolves the live handle and rebuilds the scoped predicate, so a
     * contract change whose fence has not yet reached this session would let an update apply a
     * new-contract predicate to a subscription that agreed to the old one.
     *
     * <p><strong>The CONTRACT, not the generation</strong> (#191). This held the scope generation,
     * and compared it with {@code settledAt} — which asks "is this value still current", not "does
     * what I agreed to still hold". The generation is a SEQLOCK: it is bumped unconditionally on
     * every activation, including the exit where nothing compiled differently, and a stamp taken at
     * subscribe is never re-taken. So after ANY republish it was permanently stale and every scoped
     * subscription was dropped on its next update — while {@code republishContract} deliberately
     * fences only the tables whose contract actually changed, which is the whole point of comparing
     * route partitions with labels projected out. A counter that moved is not a contract that
     * changed. Comparing the {@link VirtualScopeContract.Table} itself asks the real question, with
     * the same equality the fence uses, so the two cannot drift.
     */
    private final Map<Integer, VirtualScopeContract.Table> subScopeContracts =
            new ConcurrentHashMap<>();
    private final AtomicLong tenureSeq = new AtomicLong();
    // Terminal STALE rejects for subscriptions dropped by a schema change while DETACHED (#45): a detached
    // send would buffer-and-lose them, so they are queued and flushed on the next rebind. Guarded by
    // lifecycleLock (populated + drained under it, atomic with the bound-socket transition).
    private final List<DroppedSub> pendingStaleRejects = new ArrayList<>();
    /**
     * Told when this session's scope set changes, so demand can be republished (ADR-0035).
     *
     * <p>A {@link Runnable} rather than a reference to the coordinator, because the coordinator is a
     * UI-server concern and a session should not know one exists. Defaults to a no-op so every
     * existing construction — and every test — keeps working unchanged.
     */
    private volatile Runnable onScopesChanged = () -> { };
    /**
     * Guards the subscription MAPS against a status send racing a drop.
     *
     * <p>Distinct from {@link #sendLock} (the per-frame write path): this one is held across reading
     * which subscriptions are on a table and sending to them, so a sub id cannot be dropped and
     * reused for another table in between — which would route a status frame to a panel it is not
     * about.
     */
    private final Object subsLock = new Object();
    private final Object sendLock = new Object();
    private final ResumeBuffer resumeBuffer;
    private final ConflationScheduler conflation;
    private final SwpFrameMetrics frameMetrics;

    // Guards the socket/bound/closed lifecycle transitions (bind/rebind/detach/teardown/end) so a
    // retention teardown can't race a reconnect. Distinct from sendLock (the per-frame write path).
    private final Object lifecycleLock = new Object();
    private volatile @Nullable Session socket;   // null while detached
    private volatile boolean bound;
    private volatile boolean closed;
    // The minor the CURRENT binding's HELLO negotiated (per-binding: a client may upgrade between
    // connects). Gates unsolicited pushes a pre-1.15 codec would reject (NOTIFICATION_GAP, #51).
    private volatile int clientProtocolMinor;
    // The address of the socket last bound, kept through a detach: a resume usually arrives after the old
    // socket closed, and its `session.resume` row names the binding it replaced (ADR-0053 as amended, #352).
    // Guarded by lifecycleLock; read only by rebindAndReauthorize. Not boundAddress(), which is "" while
    // detached.
    private String lastBoundAddress = "";
    // Bumped on every bind/detach; lets a stale retention-teardown task detect it was superseded.
    private final AtomicLong bindGen = new AtomicLong();

    ResumableSession(final String id, final String token, final AuthPrincipal principal,
            final ResourceAuthorizer resourceAuthorizer, final SessionLimits sessionLimits,
            final MarketDataBackend dataBackend, final int bufferFrames, final long bufferBytes,
            final SwpFrameMetrics swpFrameMetrics) {
        this.sessionId = id;
        this.resumeToken = token;
        this.subject = principal.subject();
        this.claims = principal.claims();
        this.roles = principal.roles();
        this.authorizer = resourceAuthorizer;
        this.limits = sessionLimits;
        this.subscribeTokens = new RateBucket(sessionLimits::subscribesPerSecond);
        this.refreshTokens = new RateBucket(sessionLimits::refreshesPerSecond);
        this.backend = dataBackend;
        this.resumeBuffer = new ResumeBuffer(bufferFrames, bufferBytes);
        this.conflation = new ConflationScheduler(this::onConflatedFlush);
        this.conflation.start(DEFAULT_CADENCE_MS);
        this.frameMetrics = swpFrameMetrics;
        // Everything mutable by SUPPLIER: a pooled sweep reads the roles, the contract and the bindings
        // while the socket thread may be changing them, and the snapshot it must use is the live one.
        this.rejects = new SubscriptionRejects(this::send, id, principal.subject());
        this.sweep = new SubscriptionSweep(resourceAuthorizer, () -> roles,
                ref -> dataBackend.scopeContract().of(ref), subScopeContracts::get, subTableRefs::get,
                this::dropSub, () -> List.copyOf(views.keySet()));
    }

    /**
     * Bind the §7 servicer. Must happen BEFORE {@link #sendWelcome()}, because the capability is
     * advertised from it — binding later would leave a client that already heard "no" asking nothing.
     * A null {@code service} binds none: the capability is not advertised.
     */
    void bindActionParams(final @Nullable ActionParamsService service) {
        this.actionParams = service;
    }

    /** Active subscriptions on this session (observability gauge, doc 10 §UI server / C3). */
    int subscriptionCount() {
        return views.size();
    }

    /** Total windowed rows across this session's subscriptions (observability gauge, C3). */
    long windowedRowCount() {
        long total = 0;
        for (final long rows : lastTotal.values()) {
            total += rows;
        }
        return total;
    }

    /**
     * Mid-session (TOKEN_REFRESH) reauthorize: swap the cached role set (doc 09) and, on a CHANGE, drop +
     * reject every active subscription the new roles no longer entitle (#100). The socket is already bound
     * here, so drop and reject run together. Returns whether the role set changed (the caller nudges a
     * metadata re-fetch on a change, #68). One operation so a caller can't swap roles yet forget the sweep.
     */
    boolean updateRolesAndReauthorize(final Set<String> newRoles,
            final SessionClaimValues newClaims) {
        final boolean changed = !newRoles.equals(this.roles);
        this.roles = newRoles;
        // The claim diff is taken BEFORE the swap, and the swap happens before the sweeps so both see
        // the new session. A refresh can move roles and claims in one token.
        final Set<String> movedClaims = newClaims.changedFrom(this.claims);
        this.claims = newClaims;
        // UNCONDITIONAL since #233 (it was `if (changed)`): the answer can move without the roles moving,
        // because a republish changes what a subscription READS. `changed` is now only the #68 nudge.
        // The caller's runIfCurrent holds lifecycleLock and this socket is bound: the address is the
        // decision's, read under the same lock (ADR-0053 D5).
        final String decidedFor = boundAddress();
        final SubscriptionSweep.Dropped dropped = dropForbiddenSubscriptions();
        rejects.unauthorized(dropped.forbidden(), dropped.decidedUnder(), decidedFor);
        // Emission side differs from rebindAndReauthorize: this takes no lock itself and its caller
        // wraps it in `runIfCurrent`, so both emissions are INSIDE lifecycleLock. Pre-existing (the
        // unauthorized one always ran here), stated rather than called symmetric.
        rejects.stale(dropClaimChangedSubscriptions(movedClaims, dropped.forbidden()));
        return changed;
    }

    /**
     * Reconnect (RESUME) reauthorize (#100), all under {@code lifecycleLock} so it is atomic with
     * teardown/detach: DETACH any still-bound old socket FIRST (a resume can race a stale close, so the old
     * socket may still be attached), swap roles, FENCE (drop the server stream of) every now-forbidden
     * subscription, THEN bind the new socket. Nulling the socket before the fence makes {@code writeBytes}
     * buffer, so a conflation flush cannot stream a now-forbidden DELTA to the old OR new socket while the
     * fence is being installed (an already in-flight write is the only residual, as on the refresh path).
     * The terminal rejects are emitted AFTER the lock, since a detached send would only buffer-and-lose
     * them. Returns the address of the binding this one replaced ({@code ""} is an address too: a socket
     * with none), or null if the session was torn down concurrently (the caller starts a fresh session).
     */
    @Nullable String rebindAndReauthorize(final Session newSocket, final Set<String> newRoles,
            final SessionClaimValues newClaims, final int negotiatedMinor) {
        final SubscriptionSweep.Dropped dropped;
        final List<DroppedSub> stale;
        final String previousAddress;
        // The sweep runs while `this.socket` is null, deciding for the NEW socket: its address, not the
        // old one's (ADR-0053 D5). Read from the socket in hand, so no later rebind can change it.
        final String decidedFor = SourceAddress.of(newSocket);
        synchronized (lifecycleLock) {
            if (closed) {
                return null; // torn down concurrently: the caller starts a fresh session
            }
            // Read here and replaced with the socket below, in the critical section that swaps it, so racing
            // resumes (#237) form a chain: each names the binding the one before it bound. UNCOVERED by a
            // test: no socket test can place one rebind inside another; the sequential chain is tested.
            previousAddress = lastBoundAddress;
            this.socket = null; // detach the old socket first → writeBytes buffers while we fence
            this.bound = false;
            this.roles = newRoles;
            // A claim can change while DETACHED and `resume()` replays every sub id still in
            // `views`, so the diff happens here — before THIS resume's replay, which is a separate
            // later call (SwpEndpoint). It is not atomic with it: `resume()` is not fenced to the
            // socket that rebound, so two concurrent resumes for one token can interleave as A
            // rebinds, B rebinds, A replays against B's binding. Pre-existing and not introduced
            // here — the role sweep above has the same shape, and it is #237 — so the guarantee is
            // "no resume replays a scope whose claim this rebind saw move", not "the replay is
            // atomic with the rebind".
            final Set<String> movedClaims = newClaims.changedFrom(this.claims);
            this.claims = newClaims;
            // UNCONDITIONAL since #233: `changed ? ... : List.of()` let a same-token resume replay a sub
            // whose table now reads what this session may not. Pinned on the policy edge, where it is the
            // only observer IF the pooled reauthorizeNow ran while still detached (ordering, not structure).
            // On a re-point the queued fence got here first; a RESUME beating it is UNCOVERED (#258).
            dropped = dropForbiddenSubscriptions();
            // The minor is per-binding and must be visible BEFORE the session re-attaches: a
            // version-gated push (NOTIFICATION_GAP, #51) racing the rebind must never gate on the
            // previous binding's version (a downgraded reconnect would receive an undecodable frame).
            this.clientProtocolMinor = negotiatedMinor;
            this.socket = newSocket; // bind the new socket now that the forbidden streams are deregistered
            this.lastBoundAddress = decidedFor;
            this.bound = true;
            bindGen.incrementAndGet();
            // Deliver any STALE rejects for subscriptions the schema-change dropped while we were detached.
            // Claim-change drops join the queued schema-change ones: both are STALE, both delivered
            // now the socket is bound again.
            final List<DroppedSub> byClaim =
                    dropClaimChangedSubscriptions(movedClaims, dropped.forbidden());
            final List<DroppedSub> queued = new ArrayList<>(pendingStaleRejects);
            queued.addAll(byClaim);
            stale = List.copyOf(queued);
            pendingStaleRejects.clear();
        }
        rejects.unauthorized(dropped.forbidden(), dropped.decidedUnder(), decidedFor);
        rejects.stale(stale);
        return previousAddress;
    }

    /**
     * Drop (deregister + remove) every active subscription the current roles no longer entitle, returning
     * them so the caller can emit the terminal rejects once the socket is writable. Mirrors the subscribe-
     * time gate, as {@link SubscriptionSweep} asks it. {@code dropSub} deregisters conflation, which
     * drains any in-flight flush and fences future ones, so once this returns no forbidden DELTA can be
     * produced.
     */
    private SubscriptionSweep.Dropped dropForbiddenSubscriptions() {
        return sweep.run();
    }

    /**
     * Drop every subscription whose scope was injected from a claim that has just CHANGED (#197).
     *
     * <p>Why it is a separate pass from {@link SubscriptionSweep}, why a WITHDRAWN claim is STALE
     * too, and why the sweep's denials are subtracted rather than ordered against: see
     * {@link InjectedClaims}. Caller holds {@code lifecycleLock}; {@code dropSub} takes
     * {@code subsLock}, the usual order.
     */
    private List<DroppedSub> dropClaimChangedSubscriptions(final Set<String> movedClaims,
            final List<DroppedSub> alreadyDenied) {
        final List<DroppedSub> dropped = injectedClaims.dropChanged(movedClaims, alreadyDenied,
                List.copyOf(views.keySet()), subTableRefs::get, this::dropSub);
        if (!dropped.isEmpty()) {
            LOG.info("SWP claim change dropped {} subscription(s): session={} claims={}",
                    dropped.size(), sessionId, movedClaims);
        }
        return dropped;
    }

    /**
     * A virtual table republished with a DIFFERENT output schema (#45): drop every subscription on
     * {@code tableRef} whose captured schema differs from {@code newSchema}, and emit a terminal STALE reject
     * so the client re-subscribes to pick up the new columns. A subscription that already carries the new
     * schema (one that subscribed AFTER the table was swapped) is left alone — so this is race-safe with a
     * concurrent SUBSCRIBE. If the socket is detached the reject is QUEUED and flushed on the next rebind (a
     * detached send would buffer-and-lose it), so a client offline during the change still learns to
     * re-subscribe when it resumes.
     */
    void invalidateSchemaChangedSubscriptions(final String tableRef, final Map<String, FieldType> newSchema) {
        final List<DroppedSub> dropped = new ArrayList<>();
        final boolean deliverNow;
        synchronized (lifecycleLock) {
            if (closed) {
                return;
            }
            dropped.addAll(StaleDrops.schemaChanged(tableRef, newSchema,
                    List.copyOf(views.keySet()), subTableRefs::get,
                    subId -> subFieldTypes.getOrDefault(subId, Map.of()), this::dropSub));
            deliverNow = bound;
            if (!deliverNow) {
                pendingStaleRejects.addAll(dropped); // flushed on the next rebind (see rebindAndReauthorize)
            }
        }
        if (deliverNow) {
            rejects.stale(dropped);
        }
    }

    /**
     * Re-authorize every active subscription after an ACTIVATION and drop what this session may no longer
     * read (doc 09, #233). Pooled per session by {@code SessionManager.reauthorizeAll} on BOTH edges that
     * can change the answer — the republished contract and the re-indexed RBAC policy — because nothing
     * orders those two metadata listeners. Select and drop under {@code lifecycleLock} so this is atomic
     * with detach/bind; emit OUTSIDE it, because a socket write must not be held under a session lock.
     * Both exactly as {@link #invalidateSchemaChangedSubscriptions} does from the same pool.
     *
     * <p><strong>Bound only.</strong> A detached session is covered by the RESUME sweep, unconditional
     * since #233 — it drops before {@code resume()} replays. Queueing here would need
     * {@code pendingStaleRejects} to carry a KIND (it flushes as STALE, no audit), which is a second
     * mechanism for a case already covered. {@link SubscriptionSweep} says why a sub with no readable
     * binding is dropped as indeterminate rather than denied.
     *
     * <p>UNCOVERED rather than passing: the interleavings this guards — an activation landing inside a
     * subscribe's unbounded view build, and the mid-install/mid-move window — cannot be placed by this
     * suite. A detach between the lock release and the send loses that reject, as on the refresh path.
     */
    void reauthorizeNow() {
        final SubscriptionSweep.Dropped dropped;
        final String decidedFor;
        synchronized (lifecycleLock) {
            if (closed || !bound) {
                return;
            }
            decidedFor = boundAddress(); // under the deciding lock, like decidedUnder (ADR-0053 D5)
            dropped = sweep.run();
        }
        rejects.unauthorized(dropped.forbidden(), dropped.decidedUnder(), decidedFor);
    }

    /**
     * Schema equality by value AND column order — mirrors {@code VirtualTableService.sameSchema}, so the
     * subscription-drop decision is consistent with the fresh-output-table decision (a reorder is a change).
     */
    String sessionId() {
        return sessionId;
    }

    String resumeToken() {
        return resumeToken;
    }

    String subject() {
        return subject;
    }

    Set<String> roles() {
        return roles;
    }

    long bindGen() {
        return bindGen.get();
    }

    @SuppressWarnings("ReferenceEquality") // Session identity (same instance), not value equality.
    boolean isCurrent(final Session candidate) {
        return this.socket == candidate;
    }

    /**
     * True when a live socket is currently bound. A racy hint for best-effort broadcasts (e.g.
     * METADATA_UPDATE): a detached session is skipped rather than buffering a control push it would
     * never replay — a reconnecting client re-fetches instead.
     */
    boolean attached() {
        final Session sock = this.socket;
        return bound && !closed && sock != null && sock.isOpen();
    }

    /** The bound socket's source address, or {@code ""} while detached. Callers hold {@code lifecycleLock}. */
    private String boundAddress() {
        final Session sock = this.socket;
        return sock == null ? "" : SourceAddress.of(sock);
    }

    /**
     * Runs a state-mutating op from {@code origin} only while it is still the bound socket, atomically
     * with rebind/detach/teardown (under lifecycleLock) — so a reconnect can't slip in between an
     * identity check and the mutation (TOCTOU) and let a superseded socket alter the live session.
     */
    @SuppressWarnings("ReferenceEquality")
    boolean runIfCurrent(final Session origin, final Runnable action) {
        synchronized (lifecycleLock) {
            if (closed || this.socket != origin) {
                return false;
            }
            action.run();
            return true;
        }
    }

    /** Ends the session iff {@code origin} is still its bound socket (graceful BYE); else a no-op. */
    @SuppressWarnings("ReferenceEquality")
    boolean endIfCurrent(final Session origin) {
        synchronized (lifecycleLock) {
            if (closed || this.socket != origin) {
                return false;
            }
            closed = true;
        }
        closeResources();
        return true;
    }

    /** Binds the initial socket on session creation, recording the binding's negotiated minor with it. */
    void bind(final Session newSocket, final int negotiatedMinor) {
        synchronized (lifecycleLock) {
            this.clientProtocolMinor = negotiatedMinor;
            this.socket = newSocket;
            this.lastBoundAddress = SourceAddress.of(newSocket);
            this.bound = true;
            bindGen.incrementAndGet();
        }
    }

    /** Whether the current thread is inside one of this session's socket writes (#245). */
    boolean writingOnCurrentThread() {
        return Thread.holdsLock(sendLock);
    }

    /**
     * Detaches on socket close, but only if {@code closing} is still the bound socket — a reconnect
     * may have already rebound a newer one, and that older socket's late close must not detach it.
     * Returns whether it actually detached (so the caller schedules teardown only then).
     */
    @SuppressWarnings("ReferenceEquality") // Session identity (same instance), not value equality.
    boolean detach(final Session closing) {
        SessionLockOrder.requireNotWriting(sendLock, sessionId);
        synchronized (lifecycleLock) {
            if (closed || this.socket != closing) {
                return false;
            }
            this.socket = null;
            this.bound = false;
            bindGen.incrementAndGet();
            return true;
        }
    }

    /**
     * Retention expiry: tear down iff still detached at the scheduled generation. The decision and
     * the {@code closed} latch are atomic with bind/rebind/detach (under lifecycleLock); the heavy
     * resource release runs outside the lock. Returns whether it tore down (caller unregisters).
     */
    boolean teardownIfStale(final long scheduledGen) {
        synchronized (lifecycleLock) {
            if (closed || bound || bindGen.get() != scheduledGen) {
                return false;
            }
            closed = true;
        }
        closeResources();
        return true;
    }

    /** Ends the session immediately (graceful BYE / shutdown), idempotently. */
    void endNow() {
        synchronized (lifecycleLock) {
            if (closed) {
                return;
            }
            closed = true;
        }
        closeResources();
    }

    void sendWelcome() {
        send(0, MsgType.MSG_TYPE_WELCOME, Welcome.newBuilder()
                .setSessionId(sessionId)
                .setResumeToken(resumeToken)
                .setHeartbeatMs(HEARTBEAT_MS)
                .setServerTs(System.currentTimeMillis())
                // Advertise the LOCATE row-locator capability so a 1.12 client enables off-window type-ahead
                // (#53); an older client ignores the field, a 1.11 server never sends it (fail closed).
                .addCapabilities(CAPABILITY_LOCATE)
                // Advertise RANGE so a client extends a Shift range across an unloaded anchor (#53 slice 2).
                .addCapabilities(CAPABILITY_RANGE)
                // Advertise the recent-history backfill query so a 1.15 client heals gaps (#51).
                .addCapabilities(CAPABILITY_NOTIFICATION_RECOVERY)
                .addAllCapabilities(actionParams == null ? List.of() : List.of(CAPABILITY_ACTION_PARAMS))
                // Advertise scoped subscriptions so a 1.18 client sends params rather than folding
                // them into `filter` — where a source would never see them (ADR-0035 §1).
                .addCapabilities(CAPABILITY_TABLE_PARAMS)
                // Advertise manual refresh so a 1.20 client offers the control only where the frame
                // will be answered (slice 4d).
                .addCapabilities(CAPABILITY_REFRESH)
                // ...and the cold-paint contract, so a client knows it may wait for authority
                // before rendering "no such record" over a scope nothing has read (slice 3b-i).
                .addCapabilities(CAPABILITY_SUB_STATE_PENDING)
                .build());
    }

    /**
     * Push the CURRENT source health to every live subscription on {@code tableId} (doc 08).
     *
     * <p>Per SUBSCRIPTION, not per session: the frame rides a `sub_id`, and a client routes it to the
     * panel that owns that subscription — which is what lets one panel show staleness while another
     * shows none.
     *
     * <p><strong>The status is read HERE, not passed in.</strong> Fan-out runs on a pool, so two
     * transitions can be delivered out of order; carrying the value would let an older one arrive last
     * and leave a client believing it. Reading the current fact at send time makes the order
     * irrelevant.
     *
     * <p>Guarded by {@link #subsLock}, which {@link #dropSub} also takes. Without it a status task can
     * read sub 7's table, the client can drop 7 and re-subscribe it to a DIFFERENT table, and the
     * frame then lands on a panel it is not about.
     */
    void sendCurrentTableStatus(final String tableId) {
        if (!attached()) {
            return;
        }
        SessionLockOrder.requireSubsBeforeSend(sendLock, subsLock, sessionId);
        synchronized (subsLock) {
            for (final Map.Entry<Integer, String> entry : subTableRefs.entrySet()) {
                if (tableId.equals(entry.getValue())) {
                    sendCurrentTableStatus(entry.getKey(), tableId);
                }
            }
        }
    }

    /**
     * Tell ONE subscription the current health of its table, if anything is known about it.
     *
     * <p>The value is read inside {@link #sendUnretained}, under the lock that orders sends. Reading
     * it out here — even a few lines earlier — reopens the race the whole design is against: two
     * fan-out tasks would each capture a value, then serialize on the send lock in the other order,
     * and the client would be left holding the older one with nothing to correct it. "Read at send
     * time" has to mean the same critical section as the write, not merely the same method.
     */
    private void sendCurrentTableStatus(final int subId, final String tableId) {
        sendUnretained(subId, tableId);
    }

    /**
     * Send a `TABLE_STATUS` that is NOT retained: nothing is buffered, and nothing is sent at all
     * unless a socket is bound at the moment of the write.
     *
     * <p>The attachment check on its own only narrows the race — a socket can go away between the
     * check and the write, and an ordinary {@code send} would then leave the frame in the resume
     * buffer to be REPLAYED on reconnect. A claim about health expires; replaying one delivers a fact
     * that was true when it was made and may not be when it lands, which is the whole failure this
     * signal has to avoid. So the check lives under {@code sendLock} (where it cannot interleave with
     * a flush) and the frame consumes no seq and leaves no entry when it does not go out.
     *
     * <p>Nothing is lost by not retaining it: {@link #resume} re-asserts the current health for every
     * table the session still holds, which is a better answer than any buffered frame could be.
     */
    private void sendUnretained(final int subId, final String tableId) {
        synchronized (sendLock) {
            if (!attached()) {
                return;
            }
            // Read here, holding the lock that decides the order frames go out in. Whoever writes
            // last necessarily read last, so the final frame carries the final fact.
            final Optional<com.soliscode.webui.transport.spi.TableStatus> current =
                    backend.tableStatus(tableId);
            if (current.isEmpty()) {
                return;
            }
            writeBytes(codec.encodeProto(new SwpFrame(seq.incrementAndGet(),
                    MsgType.MSG_TYPE_TABLE_STATUS, subId, 0L, statusFrame(current.get()))));
        }
        frameMetrics.recordOut(MsgType.MSG_TYPE_TABLE_STATUS);
    }

    /**
     * Push the CURRENT data state of {@code scope} to every live subscription reading it (ADR-0035 §4).
     *
     * <p>Scope-derived, subscription-addressed: two subscriptions on one scope always carry the same
     * pair, because there is one materialisation behind them. An unscoped subscription's scope is the
     * table with empty params — a pull table with no params still has exactly one.
     */
    void sendCurrentSubState(final TableScope scope) {
        if (!attached()) {
            return;
        }
        SessionLockOrder.requireSubsBeforeSend(sendLock, subsLock, sessionId);
        synchronized (subsLock) {
            for (final Map.Entry<Integer, String> entry : subTableRefs.entrySet()) {
                // FORWARDS. A wake announces a PHYSICAL scope, and the subscriptions that care are
                // found by asking each what it reads. The reverse — an index from physical scope
                // back to the virtual subscriptions above it — cannot be built, because a `ref` edge
                // carries a VALUE, so inverting it means enumerating every value any subscription
                // might hold.
                final VirtualScopeContract.Reads reads =
                        backend.readsOf(entry.getValue(), scopeOf(entry.getKey(), entry.getValue()));
                if (reads != null && reads.scopes().contains(scope)) {
                    sendCurrentSubState(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    /**
     * Re-send every live subscription's data state (the activation re-assert, slice 5c-ii).
     *
     * <p>HELD ACROSS THE SENDS, not copied out of. A snapshot-then-send would read `subTableRefs`
     * and `scopes` at different moments from the re-SUBSCRIBE that writes both under this lock: the
     * pair torn between them names neither subscription, the frame lands on a sub id that now
     * renders a different table, and the value overwrites the suppression memory the re-subscribe
     * had just cleared. {@link #resendTableStatuses} looks like it copies out of the lock and does
     * not — its only caller holds `subsLock` across it. This one runs on the broadcast pool with no
     * outer lock, so it takes its own.
     */
    void resendSubStates() {
        if (!attached()) {
            return;
        }
        SessionLockOrder.requireSubsBeforeSend(sendLock, subsLock, sessionId);
        synchronized (subsLock) {
            subTableRefs.forEach((subId, tableRef) -> sendCurrentSubState(subId, tableRef));
        }
    }

    /** Tell ONE subscription its data state, if anything it reads has one to give. */
    private void sendCurrentSubState(final int subId, final String tableRef) {
        sendCurrentSubState(subId, tableRef, false);
    }

    /**
     * @param force send even when the frame equals what the client already holds — the GREETING,
     *              which must arrive for a capable client precisely when it is default-valued,
     *              because "whole, and something has looked" is the fact a record view needs before
     *              it may say "no such record". Clearing the suppression memory is not enough: the
     *              default-valued frame would then match the default and be eaten by the very rule
     *              the greeting exists to override.
     */
    private void sendCurrentSubState(final int subId, final String tableRef, final boolean force) {
        synchronized (sendLock) {
            if (!attached()) {
                return;
            }
            // DERIVED INSIDE THE LOCK, not passed in. A read set derived outside it is an input
            // sampled before the send is ordered, so two pooled tasks — two activations landing
            // close together — can derive from contracts A and B, and whichever wins the lock
            // second writes the value it computed first. That is 4b's out-of-order defect moved one
            // level up from where the state reads closed it. Re-deriving here cannot make the frame
            // wrong: it always yields what is true at the moment of the write. The caller's read
            // set, where there is one, is only a membership FILTER.
            final VirtualScopeContract.Reads reads =
                    backend.readsOf(tableRef, scopeOf(subId, tableRef));
            // THE WHOLE AGGREGATION is under the lock that orders sends, not just one lookup. 4b's
            // rule is "read at send time", and a SET-VALUED read is not a read: two concurrent wakes
            // can interleave their per-scope lookups so the one that writes last did not read last
            // for every scope — 4b's out-of-order defect rebuilt inside a single frame. Deriving the
            // read set may sit outside this lock; reading the scopes' states may not.
            //
            // Empty means SAY NOTHING: unknown has nowhere to go on a wire that carries a boolean,
            // so the client is left holding what it holds (slice 5c-ii).
            final SubscriptionDataState.DataState current = backend.subscriptionState(reads);
            // GATED ON THE BINDING, and these two reads are ordered for a reason a later edit must
            // not undo. A 1.20 client discards an unknown field and reads `{pending:true}` as a
            // CLEAR of a truncation it holds. The gate cannot take `lifecycleLock` — this runs
            // inside `subsLock`, which is the documented order reversed — so it leans on the order
            // `rebindAndReauthorize` writes in: the minor is assigned BEFORE the socket, both
            // volatile, so SOCKET-then-MINOR gives a minor at least as new as that binding. And the
            // frame is written to THAT binding (see `writeBytesTo`): re-reading the field at write
            // time would gate nothing.
            final Session writingTo = socket;
            if (writingTo == null || !writingTo.isOpen()) {
                return;
            }
            final boolean modern = clientProtocolMinor >= SUB_STATE_PENDING_MINOR;
            final SubState frame = SubscriptionDataState.frameFor(current, modern);
            if (frame == null) {
                return;   // withheld from a client that would misread it — see `frameFor`
            }
            // Do not re-send a state the client already holds — and treat "never told" as the
            // default, so a subscription that opens on a whole scope is sent NOTHING rather than a
            // frame that says nothing is wrong. The wake only fires on a change, but the greeting and
            // the resume re-assert do not go through it, and two subscriptions on one scope share
            // every wake — so the suppression belongs per SUB, where the claim about what a client
            // holds actually lives.
            // THE FORCE IS GATED TOO. Below 1.21 a client must see exactly what it sees today, and
            // today a default-valued greeting is suppressed. Forcing it there would hand an old
            // client a frame it has never received before — not a wrong value, but not "exactly
            // today" either, and this slice's whole compatibility claim is that nothing changes for
            // a client that cannot use the new field.
            if (!(force && modern)
                    && frame.equals(lastSubState.getOrDefault(subId, SubState.getDefaultInstance()))) {
                return;
            }
            if (!writeBytesTo(writingTo, codec.encodeProto(new SwpFrame(seq.incrementAndGet(),
                    MsgType.MSG_TYPE_SUB_STATE, subId, 0L, frame)))) {
                // Rebound before the write: the client never saw this, so the memory must not claim
                // it did — the next transition has to be free to send.
                return;
            }
            lastSubState.put(subId, frame);
        }
        frameMetrics.recordOut(MsgType.MSG_TYPE_SUB_STATE);
    }

    /**
     * The scope a subscription is reading: its declared params, or the table unscoped.
     *
     * <p>{@link #scopes} holds an entry only for a subscription that NARROWED to something — a table
     * with no params has one scope and needs no entry to say so. Reading the absence as "no scope"
     * rather than "the whole table" is how a pull table with no params would silently never be told
     * anything.
     */
    private TableScope scopeOf(final int subId, final String tableRef) {
        final TableScope declared = scopes.get(subId);
        return declared != null ? declared : TableScope.unscoped(tableRef);
    }

    /**
     * The wire form of a source's health.
     *
     * <p><strong>The detail does not travel.</strong> A source's health detail is operator-facing and
     * is written by plugin code: it routinely carries a JDBC URL, an exception message, a host or a
     * path, and this frame goes to every entitled client. The state is what a panel renders; the
     * reason belongs in the server log, where it already is.
     */
    private static com.soliscode.webui.protocol.generated.v1.TableStatus statusFrame(
            final com.soliscode.webui.transport.spi.TableStatus status) {
        final TableHealth health = switch (status.state()) {
            case LIVE -> TableHealth.TABLE_HEALTH_LIVE;
            case STALE -> TableHealth.TABLE_HEALTH_STALE;
            case ERROR -> TableHealth.TABLE_HEALTH_ERROR;
        };
        return com.soliscode.webui.protocol.generated.v1.TableStatus.newBuilder().setHealth(health).build();
    }

    /** Register the listener told when this session's scope set changes (ADR-0035). */
    void onScopesChanged(final Runnable listener) {
        this.onScopesChanged = Objects.requireNonNull(listener, "listener");
    }

    /**
     * The distinct scopes this session currently holds.
     *
     * <p>Distinct, because two panels on one directory are one source subscription and not two — the
     * same reason the cap counts distinct scopes rather than subscriptions.
     */
    Set<TableScope> heldScopes() {
        return Set.copyOf(scopes.values());
    }

    /** The current binding's negotiated protocol minor — gates version-sensitive unsolicited pushes. */
    int clientProtocolMinor() {
        return clientProtocolMinor;
    }

    /**
     * Sends {@code payload} only if the CURRENT binding's negotiated minor is at least
     * {@code minMinor}, atomically with rebind (under {@code lifecycleLock}) — closing the gate-then-send
     * TOCTOU where a version-gated push passes the gate on an old binding, stalls, and then writes to a
     * since-downgraded client's socket (#51). Same lock discipline as {@link #runIfCurrent} (the
     * lifecycleLock → sendLock order is already established by the WS_* reply path; nothing takes them
     * in reverse). Returns whether the frame was sent.
     */
    boolean sendIfMinorAtLeast(final int minMinor, final int subId, final MsgType type,
            final Message payload) {
        synchronized (lifecycleLock) {
            if (closed || clientProtocolMinor < minMinor) {
                return false;
            }
            send(subId, type, payload);
            return true;
        }
    }

    /** Sends a control frame on this session's seq/buffer/socket (PONG/ERROR/etc.). */
    void send(final int subId, final MsgType type, final Message payload) {
        send(subId, type, 0L, payload);
    }

    /** Sends a frame echoing {@code correlation} (request/response, e.g. METADATA_GET → METADATA). */
    void send(final int subId, final MsgType type, final long correlation, final Message payload) {
        synchronized (sendLock) {
            final long s = seq.incrementAndGet();
            final byte[] bytes = codec.encodeProto(new SwpFrame(s, type, subId, correlation, payload));
            resumeBuffer.append(new SentFrame(s, subId, bytes));
            writeBytes(bytes);
        }
        // Count the frame on its writer lane (swp.frames.out, SLO D1). Resume-replay (writeBytes of an
        // already-buffered frame) is not re-counted — only the original production here.
        frameMetrics.recordOut(type);
    }

    /**
     * Writes to ONE specific binding, or not at all; true when the bytes were handed to it.
     *
     * <p>For a frame whose CONTENT depends on which client is bound — today only `SUB_STATE`, whose
     * shape is gated on the negotiated minor. Choosing a frame for the socket bound now and writing
     * to whatever is bound a moment later is not a gate at all.
     */
    // IDENTITY is the question: "is the socket bound now the very binding the frame was chosen for".
    // Two distinct bindings are never interchangeable, whatever a Session's equals might say.
    @SuppressWarnings("ReferenceEquality")
    private boolean writeBytesTo(final Session expected, final byte[] bytes) {
        if (this.socket != expected || !expected.isOpen()) {
            return false;
        }
        try {
            expected.getBasicRemote().sendBinary(ByteBuffer.wrap(bytes));
        } catch (final IOException e) {
            throw new UncheckedIOException("SWP send failed: session=" + sessionId, e);
        }
        return true;
    }

    /** Writes already-encoded bytes to the bound socket; a no-op while detached (buffer only). */
    private void writeBytes(final byte[] bytes) {
        writeTo(this.socket, bytes);
    }

    /** Write to {@code sock}, read by the caller; nothing if it is null or closed. */
    private void writeTo(final @Nullable Session sock, final byte[] bytes) {
        if (sock == null || !sock.isOpen()) {
            return;
        }
        try {
            sock.getBasicRemote().sendBinary(ByteBuffer.wrap(bytes));
        } catch (final IOException e) {
            throw new UncheckedIOException("SWP send failed: session=" + sessionId, e);
        }
    }

    /**
     * Reconnect (doc 08 §resume): per active subscription decide CONTINUOUS (the buffer still covers
     * the client's last seq for that stream) vs GAP (it overflowed), send RESUMED, replay the missed
     * frames for the continuous ones, and drop the gapped ones (the client re-subscribes). Held under
     * the conflation flush lock (no flush is in flight or starts) and {@code sendLock}. The replay
     * frames are captured <em>before</em> RESUMED is sent, because appending RESUMED can itself evict
     * the oldest buffered frame.
     */
    void resume(final Map<Integer, Long> lastSeqBySub, final long controlSeq) {
        // `subsLock` OUTSIDE `sendLock` — this session's one order — so the gapped subs can be dropped
        // while the send lock is STILL HELD. Dropping them after releasing it (the shape this had for
        // one round) leaves a window in which the conflation timer can flush a DELTA for a stream the
        // client has just been told to re-snapshot: the client re-SUBSCRIBEs that sub id immediately
        // and routes deltas on it unconditionally, so old-view rows land in the pending reset.
        SessionLockOrder.requireSubsBeforeSend(sendLock, subsLock, sessionId);
        synchronized (subsLock) {
            // The flush lock BEFORE `sendLock`: the gapped drop deregisters under `sendLock`, and a
            // deregister waits out an in-flight flush, which waits for `sendLock` to send (#245).
            conflation.excludingFlushes(() -> resumeLocked(lastSeqBySub, controlSeq));
            // Re-assert source health after the replay, with `sendLock` released (each frame takes it
            // again). A status is never retained, so a session that was detached heard nothing while
            // it was gone — and the source may have recovered in that time. This is the frame that
            // makes what the client holds current, rather than whatever it last heard.
            resendTableStatuses();
        }
    }

    /** {@link #resume}'s critical section: the caller holds `subsLock` and the conflation flush lock. */
    private void resumeLocked(final Map<Integer, Long> lastSeqBySub, final long controlSeq) {
        synchronized (sendLock) {
            final List<SubResume> verdicts = new ArrayList<>();
            // Control scope (sub 0) is never gapped — RESUMED itself re-establishes it.
            verdicts.add(SubResume.newBuilder().setSubId(0)
                    .setVerdict(ResumeVerdict.RESUME_VERDICT_CONTINUOUS).build());
            final List<Integer> gapped = new ArrayList<>();
            final List<SentFrame> toReplay = new ArrayList<>();
            for (final int subId : new ArrayList<>(views.keySet())) {
                final long last = lastSeqBySub.getOrDefault(subId, 0L);
                final boolean continuous = resumeBuffer.covers(subId, last);
                verdicts.add(SubResume.newBuilder().setSubId(subId).setVerdict(continuous
                        ? ResumeVerdict.RESUME_VERDICT_CONTINUOUS
                        : ResumeVerdict.RESUME_VERDICT_GAP).build());
                if (continuous) {
                    toReplay.addAll(resumeBuffer.replay(subId, last));
                } else {
                    gapped.add(subId);
                }
            }
            // Dropped BEFORE anything is written: a write that fails below would otherwise leave a sub
            // registered that RESUMED has already told the client is gapped. `dropSub` re-enters
            // `subsLock` (already held, so not an inversion) and sends nothing.
            for (final int subId : gapped) {
                dropSub(subId);
            }
            // Replay in original send order across streams.
            toReplay.sort((a, b) -> Long.compare(a.seq(), b.seq()));
            send(0, MsgType.MSG_TYPE_RESUMED, Resumed.newBuilder().addAllSubs(verdicts).build());
            for (final SentFrame frame : toReplay) {
                writeBytes(frame.bytes());
            }
            LOG.info("SWP resumed session={} controlSeq={} gap={}", sessionId, controlSeq, gapped);
        }
    }

    /** Push the current health and data state of everything this session still subscribes to. */
    private void resendTableStatuses() {
        final Set<String> tables;
        final Map<Integer, TableScope> subScopes = new LinkedHashMap<>();
        SessionLockOrder.requireSubsBeforeSend(sendLock, subsLock, sessionId);
        synchronized (subsLock) {
            tables = new LinkedHashSet<>(subTableRefs.values());
            for (final Map.Entry<Integer, String> entry : subTableRefs.entrySet()) {
                subScopes.put(entry.getKey(), scopeOf(entry.getKey(), entry.getValue()));
            }
        }
        for (final String tableId : tables) {
            sendCurrentTableStatus(tableId);
        }
        // Sent per SUB, because that is the address the state is delivered on. FORCED (slice 3b-i),
        // and forced rather than CLEARED, which is the distinction a test caught: `SUB_STATE` is
        // never buffered for replay — a replayed data state delivers a claim that has since expired
        // — so a frame written to a socket that then died is simply gone and the local `attached()`
        // check cannot see it. The memory would then hold a value the client never received and
        // silence the very re-assert meant to repair it. But CLEARING the memory asserts the client
        // holds NOTHING, which is equally false: on the legacy path the projection can withhold the
        // frame, and a cleared memory then suppresses the next real transition as a no-op. Forcing
        // updates the memory only when something is actually written. `TABLE_STATUS` needs no
        // equivalent: it keeps no such memory.
        for (final Map.Entry<Integer, TableScope> entry : subScopes.entrySet()) {
            sendCurrentSubState(entry.getKey(), entry.getValue().tableId(), true);
        }
    }

    void onSubscribe(final int subId, final Subscribe sub) {
        final String tableRef = sub.getTableRef();
        // One call, because the ORDER matters and a convention cannot be checked: the generation
        // must be sampled BEFORE the handle, or an activation in between hands us a stale handle
        // under a generation still current at commit. See MarketDataBackend.ScopedLookup.
        final MarketDataBackend.ScopedLookup read = backend.lookupForSubscribe(tableRef);
        final long generation = read.generation();
        final Optional<MarketDataBackend.TableHandle> lookup = read.handle();
        if (lookup.isEmpty()) {
            send(subId, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SubscribeReject.newBuilder()
                    .setCode(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNKNOWN_TABLE)
                    .setMessage("unknown table: " + tableRef)
                    .build());
            return;
        }
        // Resource-level RBAC (doc 09): the session's roles must satisfy the table's requiredRoles —
        // AND every table it reads (#203, see ResourceAuthorizer.canRead). ONE check and one message,
        // because the two are one question and a client must not be able to tell them apart: a reject
        // that said "its input" would name the existence of a table this session may not read, which
        // is the existence oracle `ScopeResolver.refusedBySource` collapses a refusal reason for. The
        // contract is the one READ WITH THIS GENERATION, not a fresh whole-contract read.
        if (!authorizer.canRead(roles, tableRef, read.contract())) {
            send(subId, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SubscribeReject.newBuilder()
                    .setCode(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_UNAUTHORIZED)
                    .setMessage("not entitled to " + tableRef)
                    .build());
            return;
        }
        final MarketDataBackend.TableHandle handle = lookup.get();
        // Tree descriptor: validate parent_key is a real column BEFORE tearing down the live sub, so a
        // typo rejects without disturbing an existing subscription on this subId (doc 08 §Tree views).
        final String parentKey = sub.hasHierarchy() ? sub.getHierarchy().getParentKey() : null;
        if (parentKey != null && !ColumnSchemas.isColumn(handle.schema(), parentKey)) {
            send(subId, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SubscribeReject.newBuilder()
                    .setCode(SubscribeRejectCode.SUBSCRIBE_REJECT_CODE_INVALID_HIERARCHY)
                    .setMessage("unknown hierarchy parent_key column: " + parentKey)
                    .build());
            return;
        }
        // Rate limit (doc 09) BEFORE the (more expensive) filter compile, so invalid-filter attempts
        // still consume a token and can't bypass the SUBSCRIBE limiter.
        if (!subscribeTokens.tryTake()) {
            rejectLimit(subId, "subscribe rate exceeded");
            return;
        }
        // User filter (tables.md T8): a tree view can't filter (MVP), and the filter is compiled +
        // validated against the schema BEFORE any teardown so a bad filter rejects without disturbing
        // an existing subscription on this subId (cf. the hierarchy validation above).
        final Map<String, FieldType> fieldTypes = ColumnSchemas.fieldTypes(handle.schema());
        if (parentKey != null && !sub.getFilter().isBlank()) {
            rejectFilter(subId, "filter is not supported with a hierarchy view");
            return;
        }
        // A TREE view cannot carry a scope, so a scoped table may not be subscribed as one.
        //
        // `createTreeView` takes no filter and `TreeViewInstance.applyUpdate` ignores the one it is
        // handed — a tree's membership is its parent/child closure, not a predicate. A scoped table
        // served that way would show every scope resident in the shared store, which is the exact
        // failure the membership predicate exists to prevent, arriving through the one view type that
        // cannot apply it. This sits beside the existing "filter is not supported with a hierarchy
        // view" rule because it is the same limitation seen from the other side.
        if (parentKey != null && !handle.params().isEmpty()) {
            rejectParams(subId, "a table that declares params cannot be subscribed as a hierarchy"
                    + " view: a tree's membership is its parent/child closure, so the scope could not"
                    + " be applied");
            return;
        }
        // The SCOPE (ADR-0035), resolved before the filter because a rejected scope should not pay for
        // a filter compile — and because the scope decides what the filter is ANDed onto.
        final Optional<ScopeResolver.ScopeResult> resolved = resolveScope(subId, sub, handle);
        if (resolved.isEmpty()) {
            return;   // already rejected, with the reason
        }
        final FieldMap scope = Objects.requireNonNull(resolved.get().scope(), "an unrejected result has a scope");
        final Set<String> injected = resolved.get().injectedClaims();
        // The scope is about to be carried to this table's INPUTS, and their own `values`/`pattern`
        // are not this table's. Translated demand never passes back through the source-side
        // resolver, so a virtual param with no constraint feeding a constrained one would WIDEN it:
        // the client supplies a value this table permits and the source's own declaration forbids.
        // Checked HERE, before SUBSCRIBED and before the view exists, because the demand boundary
        // has no sub id and nothing to reject with.
        boolean contractRaced = false;
        final String widened = backend.scopeContract().refuse(tableRef, scope);
        if (widened != null) {
            rejectParams(subId, widened);
            return;
        }
        // ...and now the SOURCE's own answer (ADR-0035 §6, slice 8) — see ScopeResolver.refusedBySource
        // for which scopes are asked about and why here is the only place that can ask.
        final String refused = ScopeResolver.refusedBySource(backend, tableRef, scope,
                read.contract().reached(), table -> authorizer.canSubscribe(roles, table));
        if (refused != null) {
            rejectParams(subId, refused);
            return;
        }
        final RowFilter filter;
        try {
            // Params BOTH demand and narrow (ADR-0035). The scope reaches the source as a contract,
            // and it ALSO becomes a membership predicate here — because every scope of a table shares
            // one MaterializedTable, so without it a subscription to /home would see the rows another
            // subscription pulled in for /etc. This is not the push-down §1 rejects: the param still
            // travels to the source. It is the consumer-side separation §3 requires.
            filter = scopedFilter(sub.getFilter(), fieldTypes, scope, handle);
        } catch (final FilterCompileException e) {
            rejectFilter(subId, SubscribeRejects.messageOf(e));
            return;
        }
        // Max concurrent subscriptions (C3 cap); a re-SUBSCRIBE of a live sub doesn't add one.
        if (!views.containsKey(subId) && views.size() >= limits.maxSubscriptions()) {
            rejectLimit(subId, "subscription limit reached");
            return;
        }
        // A re-SUBSCRIBE on a live subId tears the old subscription down first (no leak).
        //
        // The BINDING goes first, and under `subsLock`. Everything from here to the rebind below is a
        // window in which this sub id is between tables: the old view is gone, the new one is not
        // built, and `SUBSCRIBED` for the new table may already have been sent. A status fan-out that
        // found the old binding in that window would deliver the OLD table's health on a sub id the
        // client has just been told is reading a different table. With no binding, it delivers
        // nothing — which is the right answer for a subscription that is mid-move.
        //
        // Not merged with the rebind block below: this must happen BEFORE the teardown, and that
        // must happen AFTER `SUBSCRIBED`, and holding the lock across a view build is holding it
        // across the one thing here that is not bounded.
        SessionLockOrder.requireSubsBeforeSend(sendLock, subsLock, sessionId);
        synchronized (subsLock) {
            subTableRefs.remove(subId);
        }
        final SubscriptionView previous = views.remove(subId);
        if (previous != null) {
            previous.close();
            conflation.deregister(subId);
        }
        // Buffer the view seed; register conflation only after SUBSCRIBED so no DELTA precedes it.
        final SubSink subSink = new SubSink(conflation, subId);
        final List<SortKey> sort = SubscribeMapping.sort(sub.getSortList());
        final Viewport viewport = SubscribeMapping.viewport(sub, limits.maxViewportRows());
        final SubscriptionView view = parentKey == null
                ? handle.table().createView(filter, sort, viewport, subSink)
                : handle.table().createTreeView(parentKey, sort,
                        mapExpanded(sub.getHierarchyExpandList()), viewport, subSink);
        send(subId, MsgType.MSG_TYPE_SUBSCRIBED, Subscribed.newBuilder()
                .addAllSchema(handle.schema())
                .setTotalRows(view.membershipSize())
                .build());
        final ViewDeltaSink conflationSink = conflation.register(subId);
        subSink.activate(conflationSink);
        views.put(subId, view);
        // What this sub id NOW points at, rebound atomically against the status fan-out.
        //
        // `subsLock` is the lock that says what a sub id is for. A re-SUBSCRIBE moves a live sub id to
        // another table, and a status task that read the binding either side of an unsynchronised
        // rebind would send one table's health on a subscription that is now reading another's —
        // which is the routing this frame exists to get right. Reading under the lock (there) and
        // writing outside it (here) is not a guard, it is half of one.
        SessionLockOrder.requireSubsBeforeSend(sendLock, subsLock, sessionId);
        synchronized (subsLock) {
            // Register the scope so the demand coordinator can union it. A scoped table is only fed
            // BECAUSE something demanded this scope, so the entry and the subscription must have the
            // same lifetime exactly — see dropSub and closeResources, which are both teardown paths.
            // TWO inputs to one decision, re-checked where it becomes durable: `settledAt` owns the
            // CONTRACT generation, `canKeep` the POLICY — which has no generation, and which no sweep can
            // catch here, because this subscribe was authorized before an unbounded view build and until
            // `views.put` ran there was no subscription for an activation's sweep to find (#233). The
            // PINNED contract on both sides, since `settledAt` already owns a contract that moved.
            // UNCOVERED and measured: removing the policy conjunct leaves the whole suite green, because
            // the interleaving it guards cannot be placed here. Recorded, not claimed.
            if (!backend.settledAt(generation)
                    || !authorizer.canKeep(roles, tableRef, read.contract(), read.contract())) {
                // An activation replaced the contract between the validation above and this install.
                // The validation is therefore about a contract that is gone, and the activation's
                // own fence could not have seen this subscription — it is not registered yet, so
                // nothing else will ever catch it. Dropped HERE and told to re-subscribe, which
                // validates against what the table now means (and refuses then, if it now says so).
                dropSubLocked(subId);
                contractRaced = true;
            } else if (scope.size() > 0) {
                scopes.put(subId, new TableScope(tableRef, scope));
                this.injectedClaims.record(subId, injected);
                // The contract READ WITH THE GENERATION, not a fresh one. `settledAt` above proves
                // nothing intervened since that read, so this is the contract the validation above
                // actually used. Re-reading here would stamp a subscription validated against A as
                // having agreed to B, and it could then never self-fence: every later comparison
                // against B says "unchanged".
                subScopeContracts.put(subId, read.contract());
            } else if (!read.contract().reached().isEmpty()
                    || !read.contract().inputs().isEmpty()) {
                // No scope of its own, but it READS one — a literal-pinned pipeline. It still has a
                // contract, so it still has to notice when that contract changes.
                //
                // ...OR it READS a table (#203): a virtual table with no params has an empty `reached`
                // and a non-empty input set, so this branch used to fall through to the `remove` below
                // and the role sweep then had nothing but the subscribed id to re-check. That is the
                // drift the input check at subscribe would otherwise acquire the moment a role
                // changed: gated at SUBSCRIBE, ungated on DOWNGRADE. `inputs` and not `closure`,
                // because `inputs` is what the sweep re-checks — one condition, one subject.
                scopes.remove(subId);
                this.injectedClaims.record(subId, injected);
                subScopeContracts.put(subId, read.contract());
            } else {
                scopes.remove(subId);   // a re-SUBSCRIBE of a live sub may have narrowed to nothing
                this.injectedClaims.record(subId, injected);
                // ...and so must the generation, or the false positive survives a REUSED sub id: a
                // re-SUBSCRIBE moves this id from a guarded table to a plain one without going
                // through `dropSubLocked`, so a stale entry left here would drop the new, untracked
                // subscription on the next activation it happened to race. Every branch of this
                // commit now either puts or removes — the stale-entry class is gone by exhaustion
                // rather than by remembering.
                subScopeContracts.remove(subId);
            }
            if (contractRaced) {
                // Nothing further is installed: this sub id points at nothing now.
                LOG.info("SWP contract/policy race on subscribe: session={} subId={} table={}",
                        sessionId, subId, tableRef);
            } else {
            // Remembered so a later SUBSCRIBE_UPDATE recompiles its filter / a role downgrade can
            // re-authorize this sub (#100).
            subFieldTypes.put(subId, fieldTypes);
            subTableRefs.put(subId, tableRef);
            // A NEW occupant of this sub id, even when the table is the same: anything still in
            // flight for the previous one is no longer addressed to anybody (slice 4d).
            subTenure.put(subId, tenureSeq.incrementAndGet());
            // Tell this subscription the CURRENT health of its table, right after the echo — inside
            // the lock, so it is the health of the table this sub id points at as of now. Forwarding
            // only transitions left a client that subscribed to an already-failing source believing
            // it was live forever: there was no further change to report, and nothing had ever told
            // it the state. A status is a fact about now, so a new subscription is entitled to it.
            sendCurrentTableStatus(subId, tableRef);
            // ...and its DATA state, for the same reason: a scope that is already truncated reports
            // no further change, so a transitions-only path would leave this client believing it
            // holds the whole thing.
            lastSubState.remove(subId);   // a re-SUBSCRIBE is a different subscription on this id
            // FORCED, so a capable client is told even when the answer is the default: silence
            // means "fine" for a push table and "not yet" for a cold pull scope, and nothing on the
            // wire tells them apart. `{false,false}` is "whole, and something has looked".
            sendCurrentSubState(subId, tableRef, true);
            }
        }
        if (contractRaced) {
            rejects.stale(List.of(new DroppedSub(subId, tableRef)));
            onScopesChanged.run();
            return;
        }
        // Outside the lock ON THIS PATH ONLY. !446 read this as "never under a session lock", made the
        // coordinator's end synchronized, and deadlocked: the two sites below fire it holding one.
        onScopesChanged.run();
        conflation.flush(subId);
    }

    void onViewport(final int subId, final ViewportUpdate update) {
        final SubscriptionView view = views.get(subId);
        if (view != null) {
            view.setViewport(SubscribeMapping.viewport(update.getViewport(), limits.maxViewportRows()));
        }
    }

    /**
     * Answer a LOCATE query on a subscription with a correlated LOCATED reply (#53). A prefix query drives
     * full-table type-ahead; a missing view or an unanswerable/no-match query (or the slice-2 key query)
     * yields {@code found = false}, so the client keeps its loaded-window behaviour.
     */
    void onLocate(final int subId, final long correlation, final Locate request) {
        final SubscriptionView view = views.get(subId);
        final LocateResult result = view != null && request.hasPrefix()
                ? locatePrefix(subId, view, request.getPrefix())
                : LocateResult.notFound();
        send(subId, MsgType.MSG_TYPE_LOCATED, correlation, Located.newBuilder()
                .setFound(result.found())
                .setIndex(result.found() ? result.index() : 0)
                .setKey(result.found() ? result.key() : "")
                .build());
    }

    /**
     * Answer an ACTION_PARAMS_GET with a correlated ACTION_PARAMS reply (ADR-0029 §7, #148 slice 6).
     *
     * <p>The order of the checks is the design: <strong>resolve the id against the metadata this
     * session is entitled to see BEFORE handing it to a servicer</strong>. An id that names nothing —
     * or names something the principal's roles hide — answers {@code UNKNOWN_ACTION}, never
     * "forbidden", so the reply cannot be used to discover that an action exists that delivery hides.
     * A servicer then only ever sees an id that has already been proven real.
     *
     * <p>Every failure is a typed code, and every one of them is the client's cue to fail that surface
     * closed. The single exception is a missing servicer, which the client should never reach: the
     * capability was not advertised, so it should not have asked. Answering rather than ignoring is
     * deliberate — a request that gets no reply is indistinguishable from a lost one, and the client
     * would sit on it until its own deadline.
     */
    void resolveActionParams(final Session src, final long correlation,
            final ActionParamsGet request, final ActionIndex index, final String activeVersion,
            final String activeEtag, final long tenure, final long admittedNanos) {
        // There is DELIBERATELY no per-session in-flight slot. Slice 6 kept one — set, cleared, and
        // read by nothing — under a comment describing a supersession it did not perform, which is
        // worse than no bound at all: the next reader takes it for a guarantee. The bound that does
        // exist is the caller's own `deadline_ms` (1.17), checked below before any servicer runs, and
        // it is enforced where the cost actually is.
        final ActionParamsService service = actionParams;
        // `table_ref` is CLIENT-SUPPLIED and reaches the servicer, which will read rows for the
        // selection keys under it. Resource RBAC is the same check a SUBSCRIBE makes (doc 09), and
        // skipping it would let a request name a table the session cannot see — with the servicer's
        // javadoc telling its implementer the ACTION was checked, which they would reasonably read as
        // "and so was everything else in the request". Fails as UNKNOWN, not as forbidden, for the
        // same reason the action check does: a distinct code proves the table exists.
        //
        // `canRead`, not `canSubscribe` (#203): for a GLOBAL or PANEL action `tableBelongsToAction`
        // answers true whatever the ref is — its own javadoc says so, there being no view table to
        // match — so this is the ONLY gate on the ref, and a ref naming an ungated virtual table over
        // a gated source would be exactly the laundering the subscribe gate refuses. Read fresh here,
        // unlike the subscribe gate's generation-pinned read: there is no commit to agree with, and
        // the activation that changed it is the one whose answer should be used.
        final boolean tableAllowed = request.getTableRef().isEmpty()
                || authorizer.canRead(roles, request.getTableRef(),
                        backend.scopeContract().of(request.getTableRef()));
        final ActionParamsRules.Rejection rejection = ActionParamsRules.classify(
                request, index, activeVersion, activeEtag,
                service != null, tableAllowed, (System.nanoTime() - admittedNanos) / 1_000_000L);
        // ADMISSION AND REPLY MUST BE THE SAME TENURE. Everything above — the index, the ETag, the
        // roles, the table check — was computed outside the lifecycle lock, on purpose (it is a full
        // metadata filter plus, below, arbitrary plugin code). The cost of being out there is that a
        // RESUME can rebind and REAUTHORIZE this session underneath it, and `runIfCurrent` alone does
        // not see that: a reauthorize on the SAME socket leaves the socket identical and changes the
        // principal. `bindGen` is bumped by every bind, rebind and detach, so pinning both ends of this
        // handler to the generation the admission was computed under is what makes them agree.
        //
        // Dropping silently is right: the client that asked is gone with its tenure, and a reply on the
        // new one would answer a question the new principal never asked.
        //
        // What this does NOT do is make entering the servicer atomic with the check — a detach or
        // rebind can land between these two statements, and closing that would mean holding the
        // lifecycle lock across plugin code, which is the thing the earlier fix removed. The bound it
        // buys is the one that matters: the staleness shrinks from "however long a metadata filter,
        // a second parse and a SHA-256 take" to two adjacent statements, and the REPLY is fenced
        // regardless, so nothing a doomed servicer produces is ever delivered.
        if (!sameTenure(src, tenure)) {
            return;
        }
        if (rejection != null) {
            replyActionParamsError(src, correlation, tenure, rejection.code(), rejection.message());
            return;
        }
        final ActionParamsService.Answer answer;
        try {
            // The TARGET COMMAND comes from the same index entry that proved the action exists, not
            // from a catalog looked up separately. Two lookups against two snapshots can disagree
            // about the same id, and the servicer would then answer about a different command than
            // the one the client is about to invoke.
            answer = Objects.requireNonNull(service, "classify refuses when no servicer is bound")
                    .resolve(ActionParamsRules.serviceable(request, index));
        } catch (final RuntimeException e) {
            // Containment, as the command bridge does it: a servicer that throws must fail ONE surface,
            // not the session.
            replyActionParamsError(src, correlation, tenure, "ACTION_PARAMS_FAILED",
                    e.getMessage() == null ? "the servicer failed" : e.getMessage());
            return;
        }
        final ActionParams built;
        try {
            built = ActionParamsRules.build(answer);
        } catch (final RuntimeException e) {
            // The BUILD is inside the containment too. A servicer answering a null map, or an option
            // list holding a null string, would otherwise NPE past `runIfCurrent`, land in @OnError,
            // and be logged — leaving the client with NO REPLY AT ALL, which this method's own
            // contract calls unacceptable: an unanswered request is indistinguishable from a lost one.
            replyActionParamsError(src, correlation, tenure, "ACTION_PARAMS_FAILED",
                    "the servicer answered something that could not be encoded");
            return;
        }
        // The far end of the same fence, and the half that IS total: the servicer ran outside the
        // lock, so the tenure may have ended while it was running, and this is what guarantees its
        // answer never leaves on anyone else's.
        sendIfSameTenure(src, tenure, () -> send(0, MsgType.MSG_TYPE_ACTION_PARAMS, correlation, built));
    }

    /**
     * Admit an ACTION_PARAMS_GET, or refuse it as rate-limited — BEFORE the caller spends a metadata
     * filter on it. Refused rather than dropped, for this handler's standing reason: an unanswered
     * request is indistinguishable from a lost one, and the client would sit on it until its deadline.
     */
    boolean admitActionParams(final Session src, final long correlation, final long tenure) {
        if (actionParamsTokens.tryTake()) {
            return true;
        }
        replyActionParamsError(src, correlation, tenure, "ACTION_PARAMS_RATE_LIMITED",
                "at most " + (int) ACTION_PARAMS_PER_SECOND + " action-parameter requests per second");
        return false;
    }

    /** True while {@code origin} is still this session's socket AND the binding generation is unchanged. */
    @SuppressWarnings("ReferenceEquality") // Session identity (same instance), not value equality.
    private boolean sameTenure(final Session origin, final long tenure) {
        synchronized (lifecycleLock) {
            return !closed && this.socket == origin && bindGen.get() == tenure;
        }
    }

    /** {@link #runIfCurrent}, additionally fenced on the binding generation. */
    private boolean sendIfSameTenure(final Session origin, final long tenure, final Runnable action) {
        synchronized (lifecycleLock) {
            // The lock is reentrant, so this is the SAME predicate the admission used — one definition,
            // not two that could be corrected apart.
            if (!sameTenure(origin, tenure)) {
                return false;
            }
            action.run();
            return true;
        }
    }

    void replyActionParamsError(final Session src, final long correlation, final long tenure,
            final String code, final String message) {
        // Through the lock, like every other reply, and fenced on the TENURE like this handler's
        // success path: a stale socket that lost the session to a reconnect mid-flight must not answer
        // through the newly bound one, and every reply from here leaves on the tenure that asked.
        sendIfSameTenure(src, tenure, () -> send(0, MsgType.MSG_TYPE_ACTION_PARAMS, correlation,
                ActionParams.newBuilder()
                        .setError(ActionParamsError.newBuilder().setCode(code).setMessage(message)
                                .build())
                        .build()));
    }

    /**
     * Answer a RANGE query on a subscription with a correlated RANGED reply (#53 slice 2): the key set of the
     * selection range between the two anchors, from the view's order tree. A missing view or an anchor no
     * longer in the view yields {@code resolved = false}, and a span over {@link #MAX_RANGE_KEYS} rows /
     * {@link #MAX_RANGE_KEY_BYTES} yields {@code truncated} (no keys) — in both cases the client keeps a
     * single-select of the target.
     */
    void onRange(final int subId, final long correlation, final Range request) {
        final SubscriptionView view = views.get(subId);
        final RangeResult result = view != null
                ? view.range(request.getAnchorKey(), request.getTargetKey(), MAX_RANGE_KEYS, MAX_RANGE_KEY_BYTES)
                : RangeResult.unresolved();
        send(subId, MsgType.MSG_TYPE_RANGED, correlation, Ranged.newBuilder()
                .setResolved(result.resolved())
                .setTruncated(result.truncated())
                .addAllKeys(result.keys())
                .setSpanCount(result.spanCount())
                .build());
    }

    /**
     * Resolves a prefix LOCATE, failing closed unless the column is <em>declared</em> STRING and the prefix
     * is within {@link #MAX_LOCATE_PREFIX}. The declared-type gate is authoritative: ENUM (and other) columns
     * carry as a Java String but are not string type-ahead columns, so the view engine's carrier probe alone
     * would wrongly answer them — the schema type recorded at subscribe time is the source of truth.
     */
    private LocateResult locatePrefix(final int subId, final SubscriptionView view, final Locate.Prefix prefix) {
        final String column = prefix.getColumn();
        if (prefix.getPrefix().length() > MAX_LOCATE_PREFIX
                || subFieldTypes.getOrDefault(subId, Map.of()).get(column) != FieldType.STRING) {
            return LocateResult.notFound();
        }
        return view.locatePrefix(column, prefix.getPrefix(), prefix.getFromIndex(), prefix.getForward());
    }

    private void rejectLimit(final int subId, final String message) {
        send(subId, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SubscribeRejects.limit(message));
    }

    /**
     * Re-read this subscription's scope from its source, now (ADR-0035 slice 4d) — and always answer.
     *
     * <p>The checks run in one order, and the order is the design: is this subscription still yours
     * and refreshable, then the session's budget, then the scope's floor, then join/queue/start. The
     * floor is checked BEFORE anything is queued, because a control left pending while it waits out
     * a rate limit is the pending-with-no-answer failure this is all shaped around.
     *
     * <p>The scope comes from the server's own accepted-subscription map — never from the client,
     * which would let a caller refresh a scope it never opened.
     */
    void onRefresh(final int subId, final long correlation) {
        final TableScope scope;
        final long tenure;
        SessionLockOrder.requireSubsBeforeSend(sendLock, subsLock, sessionId);
        synchronized (subsLock) {
            final String tableRef = subTableRefs.get(subId);
            if (tableRef == null || !views.containsKey(subId)) {
                replyRefreshed(subId, correlation, RefreshOutcome.REFRESH_OUTCOME_UNKNOWN_SUBSCRIPTION);
                return;
            }
            scope = scopeOf(subId, tableRef);
            tenure = subTenure.getOrDefault(subId, 0L);
        }
        if (!backend.isPullTable(scope.tableId())) {
            // A push table, or a virtual table over one: there is nothing to re-materialise. Refused
            // here as well as hidden client-side, because a `visibleWhen` guard is an affordance and
            // not a permission.
            replyRefreshed(subId, correlation, RefreshOutcome.REFRESH_OUTCOME_NOT_REFRESHABLE);
            return;
        }
        if (backend.scopeState(scope).isEmpty()) {
            // The table IS re-readable; this SCOPE has no materialisation at all — the subscription
            // is moments old and its materialisation is still opening. "Not re-readable" here would
            // be a lie about the table when the truth is about the timing. EMPTY, not `!known()`:
            // 5c-i's UNREAD means the entry EXISTS and nothing has read it, and a manual read is
            // exactly what such a scope wants — the entry is registered before the first read is
            // scheduled, so this test asks what it always asked.
            replyRefreshed(subId, correlation, RefreshOutcome.REFRESH_OUTCOME_NOT_READY);
            return;
        }
        if (!refreshTokens.tryTake() || !backend.allowManualRefresh(scope)) {
            replyRefreshed(subId, correlation, RefreshOutcome.REFRESH_OUTCOME_RATE_LIMITED);
            return;
        }
        final Optional<CompletionStage<com.soliscode.webui.plugin.host.RefreshOutcome>> started =
                backend.refresh(scope);
        if (started.isEmpty()) {
            replyRefreshed(subId, correlation, RefreshOutcome.REFRESH_OUTCOME_NOT_REFRESHABLE);
            return;
        }
        started.get().whenComplete((outcome, error) -> {
            // The tenure check, the flush and the reply are ONE critical section. Checked and then
            // released, the sub id can be dropped or re-subscribed in the gap — and the answer would
            // be flushed and delivered to whoever holds that id now, which is the very thing the
            // tenure exists to prevent. `subsLock` before `sendLock`, this session's one order.
            SessionLockOrder.requireSubsBeforeSend(sendLock, subsLock, sessionId);
            synchronized (subsLock) {
                if (tenure != subTenure.getOrDefault(subId, -1L)) {
                    // The sub id moved on while the source was reading. Whoever holds it now did not
                    // ask for this, and the view that did has gone — so this is addressed to nobody.
                    return;
                }
                if (error != null) {
                    // Escaped (scope params are the client's, #267). Not a plugin's failure — that is an
                    // outcome, logged by SourceRuntime. UNCOVERED, not passing: no test reaches this.
                    LOG.warn("refresh of \"{}\" failed for session {}",
                            UntrustedText.forLog(String.valueOf(scope), UntrustedText.LOG_LIMIT), sessionId, error);
                    replyRefreshed(subId, correlation, RefreshOutcome.REFRESH_OUTCOME_SOURCE_FAILED);
                    return;
                }
                // FLUSH, then answer. The diff reaches this client through the subscription's
                // conflation, which runs on its own cadence: answering first would resolve the
                // control while the grid still showed the old rows. What the reply then means is
                // exactly "a read completed, its diff was applied, and this subscription's pending
                // deltas went out before this frame" — not that anything on screen changed (a
                // refresh may find nothing) and nothing about paint.
                conflation.flush(subId);
                replyRefreshed(subId, correlation, wireOutcome(outcome));
            }
        });
    }

    private static RefreshOutcome wireOutcome(
            final com.soliscode.webui.plugin.host.RefreshOutcome outcome) {
        return switch (outcome) {
            case APPLIED -> RefreshOutcome.REFRESH_OUTCOME_APPLIED;
            case SOURCE_FAILED -> RefreshOutcome.REFRESH_OUTCOME_SOURCE_FAILED;
            case CANCELLED -> RefreshOutcome.REFRESH_OUTCOME_CANCELLED;
        };
    }

    /**
     * Answer one REFRESH.
     *
     * <p>Unretained, like the status and data-state frames: an answer to a question asked over a
     * socket that no longer exists is not worth delivering, and a replayed one would resolve a
     * control in a view that has since re-subscribed.
     */
    private void replyRefreshed(final int subId, final long correlation, final RefreshOutcome outcome) {
        final Refreshed frame = Refreshed.newBuilder().setOutcome(outcome).build();
        final String writtenTo;
        synchronized (sendLock) {
            // The socket is read ONCE: written to, and its address recorded, so the row names the socket
            // the outcome went to even if a rebind swaps `this.socket` meanwhile (ADR-0053 D5).
            final Session sock = this.socket;
            if (sock == null || !bound || closed || !sock.isOpen()) { // attached(), on the same read
                return;
            }
            writtenTo = SourceAddress.of(sock);
            writeTo(sock, codec.encodeProto(new SwpFrame(seq.incrementAndGet(),
                    MsgType.MSG_TYPE_REFRESHED, subId, correlation, frame)));
        }
        frameMetrics.recordOut(MsgType.MSG_TYPE_REFRESHED);
        // Audited on the OUTCOME, refusals included: a rate-limited or unknown-subscription refresh
        // is what an operator goes looking for after a source falls over, and it is invisible in the
        // data plane. (#109: auditing the dispatch records intentions, not events.)
        final AuditGateway audit = AuditGateway.instance();
        final MetadataService metadata = MetadataService.instance();
        if (audit != null) {
            audit.recordRefresh(sessionId, writtenTo, subject, metadata == null ? "" : metadata.activeAppId(),
                    subId, outcome.name(), subTableRefs.getOrDefault(subId, ""));
        }
    }

    void onSubscribeUpdate(final int subId, final SubscribeUpdate update) {
        final SubscriptionView view = views.get(subId);
        if (view == null) {
            return;
        }
        if (!view.filtersSupported() && !update.getFilter().isBlank()) {
            rejectFilter(subId, "filter is not supported on this view");
            return;
        }
        // A bad filter rejects the UPDATE (INVALID_FILTER) and leaves the live view/filter untouched;
        // the client treats a post-SUBSCRIBED reject as non-terminal and reverts (handled client-side).
        final Map<String, FieldType> fieldTypes = subFieldTypes.getOrDefault(subId, Map.of());
        final RowFilter filter;
        try {
            // The scope is RE-APPLIED here, and forgetting it was a real bug found by running this.
            //
            // SUBSCRIBE_UPDATE is FULL-STATE: whatever filter it carries REPLACES the live one. The
            // scope predicate was applied only at SUBSCRIBE, so the first update a table view sends —
            // a sort, a search, a link overlay — silently dropped it, and the panel then showed every
            // scope resident in the shared MaterializedTable. It looked like duplicate rows rather
            // than like a missing predicate, because a tid repeats across processes.
            //
            // The ADR says a param says WHICH DATA EXISTS; a filter update cannot be allowed to
            // withdraw that, any more than a sort can.
            final FieldMap held = scopeFilterFor(subId);
            // ONE SNAPSHOT for both, because this method uses them for two different decisions that
            // must agree: the handle rebuilds the scoped predicate, and the contract decides whether
            // this subscription's agreement still holds. Read independently, an activation landing
            // between them rebuilds from a NEW handle while comparing against an OLD contract — the
            // exact thing the comparison below exists to prevent.
            final String liveRef = subTableRefs.getOrDefault(subId, "");
            final MarketDataBackend.ScopedLookup read = backend.lookupForUpdate(liveRef);
            // Read ONCE, for this check and the agreement check below: a teardown clears the map.
            final VirtualScopeContract.Table agreed = subScopeContracts.get(subId);
            if (read == null && agreed != null) {
                // An activation is mid-flight or landed across the reads, and this subscription is
                // one whose meaning could have moved. Terminal, exactly as the same race is on the
                // subscribe path: re-subscribe against what the table means now. Unlike the defect
                // this replaced, it fires only while an activation is actually in flight, not
                // forever afterwards.
                final String dropped = liveRef;
                dropSub(subId);
                rejects.stale(List.of(new DroppedSub(subId, dropped)));
                return;
            }
            final MarketDataBackend.TableHandle handle =
                    read == null ? scopeHandleFor(subId) : read.handle().orElse(null);
            if (held.size() > 0 && handle == null) {
                // The table is gone (a republish removed it) while this subscription still holds a
                // scope. There is no way to rebuild the predicate, and serving the update without one
                // would silently un-scope a LIVE subscription — so the update is refused and the
                // existing view, which is still correctly scoped, is left untouched.
                rejectParams(subId, "this table is no longer available, so its scope cannot be"
                        + " re-applied; re-subscribe");
                return;
            }
            // NOT gated on a non-empty held scope: a literal-pinned table declares no params, so
            // its subscriptions hold nothing, and its contract still changes when the pin moves.
            // A BACKSTOP, said plainly rather than implying coverage it lacks: the contract change
            // already fences these subscribers, so this closes only the window between that fence
            // being submitted (per session, on a pool) and landing. DELETING THIS WHOLE BLOCK LEAVES
            // THE SUITE GREEN — verified, not assumed — because the fence does the work in every
            // case THIS harness can construct. Not "no test could": a gated fake backend could hold
            // an activation open across the read and would pin it. It stays because the window is
            // real; it is recorded as uncovered so nobody later mistakes green for coverage.
            //
            // Only a subscription that RECORDED a contract is guarded by one, and that is the rule
            // both halves of this have needed. Defaulting to "whatever is current" fabricates an
            // agreement the subscription never made; and reading a SEQLOCK here asked whether
            // anything had happened rather than whether THIS table's meaning had changed, which
            // made every scoped subscription stale after any republish (#191). Absent means
            // untracked, not stale — and unchanged means unchanged, however many activations have
            // been and gone.
            // A null `read` with an agreement returned above, so this checks every agreement there is.
            if (agreed != null && read != null && !agreed.equals(read.contract())) {
                // The scope contract changed under a LIVE subscription and this session's fence has
                // not arrived yet. Rebuilding the predicate from the new handle would apply the new
                // contract to a subscription that agreed to the old one — so this is terminal, not a
                // params reject: the sub is dropped and the client re-subscribes against what the
                // table means now. The fence is still coming; arriving twice is harmless, and
                // arriving too late is not.
                // Captured BEFORE the drop: `dropSub` removes the mapping, so reading it afterwards
                // named an empty table in the reject the client is meant to act on.
                final String dropped = liveRef;
                dropSub(subId);
                rejects.stale(List.of(new DroppedSub(subId, dropped)));
                return;
            }
            filter = scopedFilter(update.getFilter(), fieldTypes, held, handle);
        } catch (final FilterCompileException e) {
            rejectFilter(subId, SubscribeRejects.messageOf(e));
            return;
        }
        // SUBSCRIBE_UPDATE is full-state (doc 08 T19): apply sort + filter + the expand set as one atomic
        // change (each view applies its relevant pair) so no intermediate window leaks via the conflation
        // timer.
        view.applyUpdate(SubscribeMapping.sort(update.getSortList()), filter,
                mapExpanded(update.getHierarchyExpandList()));
    }

    void onUnsubscribe(final int subId) {
        dropSub(subId);
    }

    /** @return whether this call removed a LIVE subscription (false if something else got there first). */
    private boolean dropSub(final int subId) {
        SessionLockOrder.requireSubsBeforeSend(sendLock, subsLock, sessionId);
        synchronized (subsLock) {
            return dropSubLocked(subId);
        }
    }

    /**
     * @return whether a live view was removed — the only honest basis for auditing and rejecting a drop
     *     once more than one thread can perform one (#233)
     */
    private boolean dropSubLocked(final int subId) {
        // FIRST, before anything is removed, so a violation leaves the subscription visibly in place.
        SessionLockOrder.requireFlushBeforeSendToDrop(sendLock, conflation, sessionId);
        final SubscriptionView view = views.remove(subId);
        if (view != null) {
            view.close();
        }
        conflation.deregister(subId);
        subFieldTypes.remove(subId);
        lastTotal.remove(subId);
        subTableRefs.remove(subId);
        lastSubState.remove(subId);
        subTenure.remove(subId);
        subScopeContracts.remove(subId);
        injectedClaims.forget(subId);
        if (scopes.remove(subId) != null) {
            // INSIDE `subsLock` (and `sendLock` on resume), so the listener must not block:
            // `sessionScopes` hands the change off and takes no monitor (#242). The lock also makes
            // read-and-hand-over atomic per session, which is the ordering the coordinator needs.
            onScopesChanged.run();
        }
        return view != null;
    }

    /**
     * The SCOPE a subscription is for, resolved from its wire params (ADR-0035 §6, §7).
     *
     * <p>This is where a user-supplied value first reaches this system, so it is where §6's runtime
     * half lives. Publish constrained the DECLARATION; nothing until now has looked at a VALUE.
     *
     * <p>Five refusals and two injections, in the order that makes each one cheap:
     *
     * <ol>
     *   <li>a param the table never declared — a client scoping by something that does not exist;</li>
     *   <li>a client-supplied value for a {@code principal} param, which is a caller choosing its own
     *       entitlement. <b>Rejected, never overridden</b>: silently replacing it would let a client
     *       believe it had asked for one tenant's data and be shown another's;</li>
     *   <li>a value outside the param's declared {@code values} or {@code pattern};</li>
     *   <li>more scopes open than the cap allows — unbounded scopes are unbounded source
     *       subscriptions, which is a denial of service with a friendly name;</li>
     *   <li>a REQUIRED param with no value. Note this is not the ordinary "nothing selected yet",
     *       which is UNSET and never reaches the wire because a client with no value does not
     *       subscribe. This is a SUBSCRIBE that ARRIVED without one — an old client, or a broken
     *       one — where the only alternative to rejecting is serving the table unscoped.</li>
     * </ol>
     *
     * <p>Then {@code principal} params are injected from the session, so a source receives a
     * complete scope however little the client sent — and {@code literal} params from the table
     * declaration's own {@code value} member, which arrived with #187 at metadataVersion 1.21. Before
     * it, no member carried the value a literal was supposed to be fixed at, so the declaration could
     * not be honoured and the param behaved like a {@code client} one; it does not now.
     *
     * @return the resolved scope AND the claims it was injected from, or empty when rejected (the
     *         caller stops). The claims travel with it so the commit does not have to recompute
     *         which params are injected — a second place that would have to agree (#197).
     */
    private Optional<ScopeResolver.ScopeResult> resolveScope(final int subId, final Subscribe sub,
            final MarketDataBackend.TableHandle handle) {
        final ScopeResolver.ScopeResult result = ScopeResolver.resolveScope(
                sub.getParamsMap(), handle.params(), claims,
                (param, reason) -> LOG.warn("session {}: principal param '{}' on '{}' cannot be "
                        + "injected — {}. Check webui.session.claims.{} against what the IdP emits.",
                        sessionId, param, sub.getTableRef(), reason, param),
                scopesHeldByOthers(subId));
        final ActionParamsRules.Rejection rejection = result.rejection();
        if (rejection != null) {
            rejectParams(subId, rejection.message(), result.sessionFault());
            return Optional.empty();
        }
        return Optional.of(result);
    }

    /**
     * Distinct scopes held by subscriptions OTHER than {@code subId} — what the cap must count.
     *
     * <p>Subtracting one from the total was wrong whenever the scope being replaced is SHARED: with
     * two panels on one directory, re-scoping the first releases nothing, so `total - 1` claims a slot
     * that was never freed and the cap admits one scope too many. The distinct set of everyone else is
     * the thing this subscription's new scope is about to be added to, so that is what is counted.
     */
    private int scopesHeldByOthers(final int subId) {
        final Set<TableScope> others = new HashSet<>();
        for (final Map.Entry<Integer, TableScope> entry : scopes.entrySet()) {
            if (entry.getKey() != subId) {
                others.add(entry.getValue());
            }
        }
        return others.size();
    }

    /**
     * Compile a wire filter AND the subscription's scope — the ONLY way a subscription's filter is
     * built, so the scope cannot be left off one path.
     *
     * <p>It was left off one path. The scope predicate was applied at SUBSCRIBE and not at
     * SUBSCRIBE_UPDATE, which is FULL-STATE: the first update a table view sent — a sort, a search, a
     * link overlay — replaced the live filter with one that had no scope in it, and the panel then
     * showed every scope resident in the shared MaterializedTable. It did not look like a missing
     * predicate; it looked like duplicate rows, because a tid repeats across processes.
     *
     * <p>So the two steps are one method rather than two calls a site can make in isolation. The
     * lesson is the one this issue keeps teaching: a rule enforced at each caller is a rule that will
     * be missed at the caller nobody was thinking about.
     *
     * <p>The scope's equality predicate is keyed by param ID on the way in and by COLUMN on the way out:
     * a value travels under the name the source knows, and a row carries it in the column the table
     * declares. Conflating the two silently produces a predicate over a column that does not exist,
     * which matches nothing — an empty panel that looks exactly like an empty directory.
     */
    private static RowFilter scopedFilter(final String wireFilter,
            final Map<String, FieldType> fieldTypes, final FieldMap scope,
            final MarketDataBackend.@Nullable TableHandle handle) throws FilterCompileException {
        return ScopePredicate.and(compileFilter(wireFilter, fieldTypes), scope, handle, fieldTypes);
    }

    /** The live scope of a subscription, or empty — the half a full-state update must not withdraw. */
    private FieldMap scopeFilterFor(final int subId) {
        final TableScope held = scopes.get(subId);
        return held == null ? FieldMap.empty() : held.params();
    }

    /** The handle a scope's columns are resolved against, or null when the table is gone. */
    private MarketDataBackend.@Nullable TableHandle scopeHandleFor(final int subId) {
        final String tableRef = subTableRefs.get(subId);
        return tableRef == null ? null : backend.tableHandle(tableRef).orElse(null);
    }

    private void rejectParams(final int subId, final String message) {
        rejectParams(subId, message, false);
    }

    private void rejectParams(final int subId, final String message, final boolean bySession) {
        send(subId, MsgType.MSG_TYPE_SUBSCRIBE_REJECT,
                bySession ? SubscribeRejects.bySession(message) : SubscribeRejects.params(message));
    }

    /** Typed reject for an unparseable/invalid user filter (tables.md T8; doc 08 §SUBSCRIBE_REJECT). */
    private void rejectFilter(final int subId, final String message) {
        send(subId, MsgType.MSG_TYPE_SUBSCRIBE_REJECT, SubscribeRejects.filter(message));
    }

    /**
     * Compiles the wire filter string into a membership {@link RowFilter} (blank ⇒ admit all). The
     * Phase-3 entitlement predicate (doc 09) composes here as {@code entitlement && userFilter}; the MVP
     * entitlement is a pass-through, so the user filter is the membership filter.
     */
    private static RowFilter compileFilter(final String json, final Map<String, FieldType> fieldTypes) {
        return RowFilters.compile(FilterCodec.parse(json), fieldTypes);
    }

    /** Maps the SWP {@code hierarchy_expand} key strings to the view engine's record keys. */
    private static Set<RecordKey> mapExpanded(final List<String> keys) {
        final Set<RecordKey> expanded = new HashSet<>(keys.size() * 2);
        for (final String key : keys) {
            expanded.add(RecordKey.of(key));
        }
        return expanded;
    }

    /** Conflation flush callback (timer or explicit): encode and send one DELTA per subscription. */
    private void onConflatedFlush(final int subId, final List<ViewDelta> batch) {
        long total = lastTotal.getOrDefault(subId, 0L);
        for (final ViewDelta event : batch) {
            if (event instanceof final ViewDelta.TotalRows totalRows) {
                total = totalRows.total();
            }
        }
        lastTotal.put(subId, total);
        send(subId, MsgType.MSG_TYPE_DELTA, DeltaFrames.buildDelta(batch, total));
    }

    /** Releases views + conflation; callers latch {@code closed} under lifecycleLock before calling. */
    private void closeResources() {
        for (final SubscriptionView view : views.values()) {
            view.close();
        }
        views.clear();
        conflation.close();
        lastTotal.clear();
        subFieldTypes.clear();
        subTableRefs.clear();
        subTenure.clear();
        subScopeContracts.clear();
        injectedClaims.clear();
        lastSubState.clear();
        // The OTHER teardown path. `closeResources` clears `views` without going through `dropSub`, so
        // releasing scopes only there would leak every scope of every session that ends — and a source
        // would keep enumerating a directory after the last tab holding it closed.
        if (!scopes.isEmpty()) {
            scopes.clear();
            onScopesChanged.run();   // inside a lock too — see `dropSubLocked`
        }
    }
}
