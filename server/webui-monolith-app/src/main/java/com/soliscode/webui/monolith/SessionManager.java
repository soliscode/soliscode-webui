/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.websocket.Session;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.google.protobuf.Message;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.protocol.generated.v1.MsgType;
import com.soliscode.webui.transport.spi.TableScope;

/**
 * Owns {@link ResumableSession}s across reconnects (doc 06 session-manager; doc 08 §resume). A fresh
 * HELLO {@link #create}s a session; a HELLO with {@code resume} {@link #resume}s it if the token is
 * known <em>and</em> authenticates to the same subject (so a leaked id can't hijack another user's
 * session). On socket close a session is {@link #detach}ed and kept for a short retention window so a
 * quick reconnect can replay; if no reconnect arrives it is torn down. Container-instantiated
 * endpoints reach it via {@link #instance()}.
 */
@Component
public final class SessionManager {

    private static final Logger LOG = LoggerFactory.getLogger(SessionManager.class);
    private static volatile @Nullable SessionManager instance;

    private final ConcurrentHashMap<String, ResumableSession> byToken = new ConcurrentHashMap<>();
    // Notified with a session id when a session is unregistered (e.g. the notification fan-out releases
    // that session's delivery mailbox). Registered at startup; no dependency back from this class.
    private final List<Consumer<String>> sessionClosedListeners = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService retention;
    // Per-session fan-out runs here, not on the caller's thread: a session's write is synchronous and
    // can block under backpressure (a slow/subscribed client), and one such client must not stall the
    // publisher or the other sessions. One task per session → independent, isolated writes.
    private final ExecutorService broadcastPool = Executors.newCachedThreadPool(r -> {
        final Thread t = new Thread(r, "swp-broadcast");
        t.setDaemon(true);
        return t;
    });
    private final long retentionMs;
    private final int bufferFrames;
    private final long bufferBytes;
    private final ResourceAuthorizer authorizer;
    private final SessionLimits limits;
    private final SwpFrameMetrics frameMetrics;

    /**
     * The Spring constructor, with its own daemon retention thread. Reads {@code webui.session.retention-ms}
     * (how long a detached session is kept for resume; default 30 s), {@code resume-buffer-frames} (2048)
     * and {@code resume-buffer-bytes} (8 MiB), the bounds on each session's replay buffer.
     *
     * @param env                the environment the session settings are read from
     * @param resourceAuthorizer each session's resource-level RBAC
     * @param sessionLimits      each session's rate and resource limits
     * @param swpFrameMetrics    the frame metrics every session reports to
     */
    @Autowired
    public SessionManager(final Environment env, final ResourceAuthorizer resourceAuthorizer,
            final SessionLimits sessionLimits, final SwpFrameMetrics swpFrameMetrics) {
        this(env, resourceAuthorizer, sessionLimits, swpFrameMetrics,
                Executors.newSingleThreadScheduledExecutor(r -> {
                    final Thread t = new Thread(r, "swp-session-retention");
                    t.setDaemon(true);
                    return t;
                }));
    }

    /** With the retention executor supplied, so a test can run a deferred detach itself (#245). */
    SessionManager(final Environment env, final ResourceAuthorizer resourceAuthorizer,
            final SessionLimits sessionLimits, final SwpFrameMetrics swpFrameMetrics,
            final ScheduledExecutorService retentionExecutor) {
        this.retention = retentionExecutor;
        this.retentionMs = env.getProperty("webui.session.retention-ms", Long.class, 30_000L);
        this.bufferFrames = env.getProperty("webui.session.resume-buffer-frames", Integer.class, 2048);
        this.bufferBytes = env.getProperty("webui.session.resume-buffer-bytes", Long.class, 8L << 20);
        this.authorizer = resourceAuthorizer;
        this.limits = sessionLimits;
        this.frameMetrics = swpFrameMetrics;
    }

    @PostConstruct
    void register() {
        instance = this;
    }

    @PreDestroy
    void shutdown() {
        instance = null;
        retention.shutdownNow();
        broadcastPool.shutdownNow();
        byToken.values().forEach(ResumableSession::endNow);
        byToken.clear();
    }

    /**
     * The running session manager, or null before startup and after shutdown.
     *
     * @return the registered manager, or null outside the context's lifetime
     */
    public static @Nullable SessionManager instance() {
        return instance;
    }

    /**
     * Creates a fresh session bound to {@code socket}, owned by {@code principal}'s subject.
     * {@code negotiatedMinor} is the HELLO's protocol minor, recorded atomically with the bind (it
     * gates version-sensitive pushes, #51).
     */
    ResumableSession create(final Session socket, final AuthPrincipal principal,
            final MarketDataBackend backend, final int negotiatedMinor) {
        final String sessionId = "s-" + UUID.randomUUID().toString().substring(0, 8);
        // Unguessable resume token (a guessable one would let any client claim the session).
        final String token = "r-" + UUID.randomUUID();
        final ResumableSession session = new ResumableSession(sessionId, token, principal, authorizer,
                limits, backend, bufferFrames, bufferBytes, frameMetrics);
        // A session's scopes are half of this UI server's demand (ADR-0035). Wired here because this
        // is where a session gets an identity, and the contribution is keyed by it.
        final DemandCoordinator coordinator = backend.demandCoordinator();
        if (coordinator != null) {
            session.onScopesChanged(() -> coordinator.sessionScopes(sessionId, session.heldScopes()));
        }
        byToken.put(token, session);
        session.bind(socket, negotiatedMinor);
        LOG.info("SWP session created: session={}", sessionId);
        return session;
    }

    /**
     * A session a reconnect rebound, with the address of the binding it replaced.
     *
     * @param session the rebound session
     * @param previousAddress the replaced binding's source address; {@code ""} when that socket had none
     */
    record Resumed(ResumableSession session, String previousAddress) {
    }

    /**
     * Rebinds an existing session for a reconnect, or null if the token is unknown/expired or the
     * resuming principal is a different subject (no cross-user hijack). The caller then drives
     * {@link ResumableSession#resume}; a null return means fall back to {@link #create}.
     */
    @Nullable Resumed resume(final String token, final Session socket, final AuthPrincipal principal,
            final int negotiatedMinor) {
        final ResumableSession session = byToken.get(token);
        if (session == null || !session.subject().equals(principal.subject())) {
            return null;
        }
        // Roles re-evaluated on every token presentation. rebindAndReauthorize FENCES any now-forbidden
        // subscription while still detached, THEN binds the socket, THEN rejects them (#100) — so a
        // downgraded reconnect leaks no delta during the rebind and the forbidden sub is neither replayed
        // from the resume buffer nor listed CONTINUOUS in the RESUMED the caller then drives. rebind is
        // serialized with retention teardown; null means it was torn down concurrently (start fresh).
        // Claims travel with the roles, and for the same reason: a token presented at RESUME may
        // carry a different desk than the one the detached subscriptions were scoped by, and
        // `resume()` replays them right after this (#197).
        final String previousAddress = session.rebindAndReauthorize(socket, principal.roles(),
                principal.claims(), negotiatedMinor);
        if (previousAddress == null) {
            return null;
        }
        LOG.info("SWP session resumed: session={}", session.sessionId());
        return new Resumed(session, previousAddress);
    }

    /** Socket closed: detach and schedule teardown after the retention window, unless rebound first. */
    // The retention task self-cancels via the bind-generation check, so the future is not retained.
    @SuppressWarnings("FutureReturnValueIgnored")
    void detach(final ResumableSession session, final Session closing) {
        // A FAILED WRITE CLOSES THE SOCKET ON THE WRITING THREAD. Tomcat's blocking send calls
        // `doClose` on a timeout, an interrupt or an I/O error, and `doClose` runs `@OnClose` inline —
        // so this can be reached holding the session's `sendLock` (every session write is under it),
        // and `session.detach` takes `lifecycleLock`, which `sendIfMinorAtLeast` and the
        // re-authorization sweeps take BEFORE `sendLock`. Detaching here would close that cycle (#245).
        // So a close raised by a write is handed to the retention thread. Deferring is safe: `detach`
        // is identity-checked, a resume that gets there first already treats the old socket as
        // possibly still attached (`rebindAndReauthorize`), and a closed socket is never written to.
        if (session.writingOnCurrentThread()) {
            try {
                retention.execute(() -> detach(session, closing));
            } catch (final RejectedExecutionException shuttingDown) {
                // Only at shutdown: `shutdown()` stops this executor and then ends every session,
                // which interrupts a write in flight. The session is being ended anyway.
                LOG.debug("SWP detach not deferred, shutting down: session={}", session.sessionId());
            }
            return;
        }
        if (!session.detach(closing)) {
            return; // a reconnect already rebound a newer socket; this is a stale close
        }
        if (!byToken.containsKey(session.resumeToken())) {
            return; // already ended (e.g. a graceful BYE)
        }
        final long scheduledGen = session.bindGen();
        retention.schedule(() -> {
            // teardownIfStale atomically rechecks (under the session's lifecycle lock) that no
            // reconnect rebound it before closing, so a resume that races the timer always wins.
            if (session.teardownIfStale(scheduledGen)) {
                removeFromRegistry(session);
                LOG.info("SWP session retired (no resume): session={}", session.sessionId());
            }
        }, retentionMs, TimeUnit.MILLISECONDS);
    }

    /** Removes a session from the registry (its resources are released by the caller via endIfCurrent). */
    void unregister(final ResumableSession session) {
        removeFromRegistry(session);
    }

    /** The single terminal removal path: drops the session and notifies close-listeners (e.g. fan-out
     *  mailbox release). Both graceful unregister and retention teardown route through here so a mailbox
     *  is never leaked by a removal that skipped the listeners. */
    private void removeFromRegistry(final ResumableSession session) {
        byToken.remove(session.resumeToken());
        for (final Consumer<String> listener : sessionClosedListeners) {
            listener.accept(session.sessionId());
        }
    }

    /**
     * Tell every session holding a subscription on {@code scope} that its data state changed
     * (ADR-0035 §4).
     *
     * <p>No state is CARRIED, for the same reason {@link #publishTableStatus} carries none: these
     * tasks run on a pool, so two changes can be delivered out of order, and reading at send time
     * makes the order irrelevant because every frame then carries the fact that is true when it goes
     * out.
     */
    void publishSubState(final TableScope scope) {
        byToken.values().forEach(session -> {
            if (!session.attached()) {
                return;
            }
            broadcastPool.execute(() -> {
                try {
                    session.sendCurrentSubState(scope);
                } catch (final RuntimeException e) {
                    LOG.warn("sub state to session {} failed", session.sessionId(), e);
                }
            });
        });
    }

    /**
     * Re-assert every live subscription's data state, after an activation (ADR-0035 slice 5c-ii).
     *
     * <p>A subscription's {@code incomplete} can move with no materialisation moving, because the
     * MAPPING moved — and nothing wakes for that. The per-sub suppression makes this silent wherever
     * nothing actually changed, which is what makes a blanket re-assert cheaper to reason about than
     * a list of the cases that need one.
     *
     * <p>On the POOL, like every other per-session push: running it inline would hold the metadata
     * activation thread across every session's send lock.
     */
    void publishAllSubStates() {
        byToken.values().forEach(session -> {
            if (!session.attached()) {
                return;
            }
            broadcastPool.execute(() -> {
                try {
                    session.resendSubStates();
                } catch (final RuntimeException e) {
                    LOG.warn("sub state re-assert to session {} failed", session.sessionId(), e);
                }
            });
        });
    }

    /** The currently-registered sessions (the notification fan-out resolves audiences over these). */
    Collection<ResumableSession> liveSessions() {
        return byToken.values();
    }

    // ── Observability gauges (doc 10 §UI server; sampled read-only by SwpServerMetrics on scrape) ──

    /** Active sessions, including detached-but-retained ones inside the resume window (SLO C1). */
    int activeSessionCount() {
        return byToken.size();
    }

    /** Active subscriptions summed across all sessions (SLO C3). */
    long activeSubscriptionCount() {
        long total = 0;
        for (final ResumableSession session : byToken.values()) {
            total += session.subscriptionCount();
        }
        return total;
    }

    /** Total windowed rows across all subscriptions (SLO C3). */
    long windowedRowCount() {
        long total = 0;
        for (final ResumableSession session : byToken.values()) {
            total += session.windowedRowCount();
        }
        return total;
    }

    /** Register a listener invoked with a session id when that session is unregistered. */
    void addSessionClosedListener(final Consumer<String> listener) {
        sessionClosedListeners.add(listener);
    }

    /**
     * Push a table's source health to every live subscription on it, across sessions (doc 08).
     *
     * <p>Not {@link #broadcast}, which sends ONE frame on sub 0 to every session: source health is
     * addressed to the subscriptions that are actually reading that table, so a panel showing an
     * unrelated table is told nothing. A session with no subscription on it does no work at all.
     *
     * <p>Off the caller's thread for the reason broadcast is: this runs on the bus delivery path, and
     * a session's write is synchronous and can block under a slow client's backpressure — which must
     * not stall the feed or the other sessions.
     */
    void publishTableStatus(final String tableId) {
        byToken.values().forEach(session -> {
            if (!session.attached()) {
                return;
            }
            broadcastPool.execute(() -> {
                try {
                    // No status is CARRIED here: the session reads the current one when it sends.
                    // These tasks run on a pool, so two transitions can be delivered out of order —
                    // and a client left believing the older one has no way to find out. Reading at
                    // send time makes the order irrelevant, because every send carries the fact that
                    // is true when it happens.
                    session.sendCurrentTableStatus(tableId);
                } catch (final RuntimeException e) {
                    LOG.warn("table status to session {} failed", session.sessionId(), e);
                }
            });
        });
    }

    /**
     * Best-effort live push of a session-scoped control frame to every attached session (METADATA_UPDATE
     * fan-out, doc 08). It is an optimization, not a guarantee: detached sessions are skipped (control
     * pushes are not replayed on resume — doc 08 §resume), and a frame lost to a reconnect race is fine
     * — the correctness guarantee is that a (re)connecting client re-fetches metadata. Each session's
     * send runs on its own task off the caller's thread: the write is synchronous and can block under a
     * slow/subscribed client's backpressure, and that must not stall the publisher or other sessions.
     */
    void broadcast(final MsgType type, final Message payload) {
        byToken.values().forEach(session -> {
            if (!session.attached()) {
                return;
            }
            broadcastPool.execute(() -> {
                try {
                    session.send(0, type, payload);
                } catch (final RuntimeException e) {
                    LOG.warn("broadcast to session {} failed", session.sessionId(), e);
                }
            });
        });
    }

    /**
     * An ACTIVATION landed: across every session, re-authorize every live subscription and drop what it
     * may no longer read (doc 09, #233). Called on BOTH edges that can change the answer — the republished
     * scope contract and the re-indexed RBAC policy — because nothing orders those two metadata listeners,
     * and the sweep is idempotent (it drops what is forbidden NOW, and reports only what it removed).
     *
     * <p>Dispatched per session off the activation thread, exactly as {@link #invalidateTableSchema} is and
     * for the same reason: a slow socket write must not block metadata activation. Detached sessions are
     * skipped by the session itself — their re-authorization happens at RESUME, before any replay.
     */
    void reauthorizeAll() {
        for (final ResumableSession session : byToken.values()) {
            broadcastPool.execute(() -> {
                try {
                    session.reauthorizeNow();
                } catch (final RuntimeException e) {
                    LOG.warn("re-authorization of session {} failed", session.sessionId(), e);
                }
            });
        }
    }

    /**
     * A virtual table republished with a new output schema (#45): across every session, fence + STALE-reject
     * the subscriptions on {@code tableRef} whose captured schema differs from {@code newSchema}, so their
     * clients re-subscribe. Dispatched per session off the reconcile thread (a slow socket write must not
     * block metadata activation); each session's schema compare makes it race-safe with a concurrent
     * re-subscribe. Detached sessions queue the reject for their next resume.
     *
     * <p>The per-session tasks are independent, so back-to-back schema changes (A→B, then B→C) can run out of
     * order for one session; a late B task would then STALE-reject a sub that already re-subscribed to C.
     * This is self-correcting — the client re-subscribes and converges on the current (C) schema; the only
     * cost is one extra re-subscribe blip — so per-session ordering is not enforced here.
     *
     * @param tableRef  the virtual table that was republished
     * @param newSchema its new output schema, {@code column → type}; subscriptions captured under any other
     *                  schema are invalidated
     */
    public void invalidateTableSchema(final String tableRef, final Map<String, FieldType> newSchema) {
        for (final ResumableSession session : byToken.values()) {
            broadcastPool.execute(() -> {
                try {
                    session.invalidateSchemaChangedSubscriptions(tableRef, newSchema);
                } catch (final RuntimeException e) {
                    LOG.warn("schema-change invalidation for session {} failed", session.sessionId(), e);
                }
            });
        }
    }
}
