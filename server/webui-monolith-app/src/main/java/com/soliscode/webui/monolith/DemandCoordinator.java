/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.TableScope;

/**
 * The single writer of this UI server's demand (ADR-0035 slice 3).
 *
 * <p><strong>Why a coordinator rather than two publishers.</strong> {@code DemandPublisher.demand} is
 * a FULL-SET replace per UI server. Two independent writers — the metadata-derived set and the live
 * subscription set — would therefore clobber each other last-writer-wins, and the symptom would be a
 * source that stops being fed whenever the other writer happened to publish most recently. So both
 * become CONTRIBUTORS and exactly one thing publishes.
 *
 * <p><strong>The union is deliberately asymmetric, and that is the whole design.</strong>
 *
 * <ul>
 *   <li><b>Unparameterised tables keep metadata-derived demand.</b> Today's set is the served sources
 *       UNION every virtual table's physical-source closure, and that closure exists precisely because
 *       a virtual table reads physical tables through TAPS, with no client subscription on them.
 *       Deriving demand from open subscriptions alone would stop every virtual table's input being
 *       produced — the history tables would stop accruing whenever no panel was open.</li>
 *   <li><b>Parameterised tables are demanded only by open subscriptions</b>, because only a
 *       subscription knows which directory anyone is looking at. Metadata cannot supply a scope, and
 *       an unscoped demand for a parameterised table is a fabrication the adapter refuses anyway.</li>
 * </ul>
 *
 * <p>Until a table declares params the union is byte-identical to what was published before, which is
 * what makes this safe to land ahead of the first parameterised table rather than with it.
 *
 * <p><strong>Publishing is coalesced on one thread.</strong> Demand listeners run inline and the
 * adapter's fan-out is per source, so publishing on every subscribe and unsubscribe would run a full
 * reconcile on the SWP session thread — and a scoped view re-subscribes on every param change. A short
 * linger collapses a burst into one publish. Single-threaded because a full-set replace must never be
 * reordered: an older set arriving last would retract demand that is still held.
 */
final class DemandCoordinator implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(DemandCoordinator.class);

    /**
     * How long a change waits for company before being published.
     *
     * <p>Long enough that a navigation's unsubscribe+subscribe is one publish rather than two, short
     * enough to stay imperceptible: the adapter still has to be told, and a source cannot start
     * loading until it is.
     */
    private static final Duration LINGER = Duration.ofMillis(150);

    private final DemandPublisher publisher;
    /** Told what this server demands, so the UI-side stores can fence and evict (#242). */
    private final Consumer<Set<TableScope>> onDemandChanged;
    /** The last set successfully handed over, so a widening phase can union against it. */
    private Set<TableScope> handedOver = Set.of();
    private final ScheduledExecutorService scheduler;
    /**
     * Each session's scope contributions, by session id — removed when a session ends.
     *
     * <p>Written ONLY by {@link #drainPendingSessions} and read only under this object's monitor, so a
     * plain map states that single-writer rule structurally — a concurrent one would suggest it is safe
     * to touch from elsewhere, which is exactly what the queue exists to stop.
     * Note {@code sessionScopes} itself is NOT on this monitor and does not touch this map: it enqueues,
     * and the publishing thread applies.
     */
    private final Map<String, Set<TableScope>> bySession = new LinkedHashMap<>();
    /**
     * The metadata contribution, as ONE value: the table ids the ACTIVE METADATA says to demand and what
     * goes with them, replaced wholesale on each activation.
     *
     * <p>Four separate volatile fields were not a snapshot: `publish()` serialises writers, but a
     * scheduled SUBSCRIPTION publish reads them on its own thread and could see a new `fixedScopes`
     * with the old translator, or a new `fromMetadata` with the old `parameterised` — and a demand
     * publish is a full-set REPLACE, so a torn read is not a stale set, it is a wrong one that
     * stands until something else changes.
     *
     * <p>Structural rather than checked, for the same reason the subscribe-side lookup is: a torn
     * read is an interleaving on another thread, which no test here can place. One reference read
     * is not a convention that a later edit could quietly reverse — there is nothing to reverse.
     *
     * @param tables      the tables to demand, by id
     * @param parameterised those of them that must never be demanded UNSCOPED
     * @param fixedScopes physical scopes metadata can name outright — every param pinned to a literal
     * @param translate   a held scope as the PHYSICAL scopes it implies
     */
    private record Contribution(Set<String> tables, Set<String> parameterised,
            Set<TableScope> fixedScopes, Function<TableScope, Set<TableScope>> translate) {
    }

    /** One session's scopes, waiting to be applied by the publishing thread. Empty set = forget it. */
    private record SessionUpdate(String sessionId, Set<TableScope> held) { }

    private volatile Contribution contribution =
            new Contribution(Set.of(), Set.of(), Set.of(), scope -> Set.of(scope));

    /**
     * Session scope changes HANDED OVER to the publishing thread, which is the single writer of
     * {@link #bySession}. See {@link #sessionScopes}: this exists so that path never takes this
     * object's monitor.
     */
    private final Queue<SessionUpdate> pendingSessions = new ConcurrentLinkedQueue<>();

    private final AtomicBoolean dirty = new AtomicBoolean();
    /**
     * Set when a publish failed, so the next one runs even if nothing new moved.
     *
     * <p>Without it the "nothing moved" short-circuit swallows the retry the failure path relies on:
     * last successful demand {@code {A}}, a session moves to {@code {B}}, the publish of {@code {B}}
     * throws so {@code handedOver} stays {@code {A}}, and a later identical refresh then drains as
     * "nothing moved" and returns — leaving the host on {@code {A}} indefinitely while {@code {B}} is
     * what is wanted. The pre-short-circuit code could not have this, because every change published.
     * Found by review round 9.
     */
    private boolean republishNeeded;
    /** The last scheduled publish: null until the first {@code schedule()}. */
    private volatile @Nullable ScheduledFuture<?> pending;
    private volatile boolean closed;

    /**
     * THERE IS NO CONSTRUCTOR WITHOUT {@code uiStoreDemand}, deliberately.
     *
     * <p>Two existed — one defaulting it to a no-op, one pairing that default with an injectable
     * scheduler — and review round 8 found that reverting the production wiring to the no-op form left
     * the whole module's suite green with #242 fully restored, because every test supplied its own
     * consumer or took the default. Round 9 found the follow-up fix still did not pin it, since the
     * test built the handover directly rather than observing what {@code start()} builds.
     *
     * <p>Removing the defaults makes that particular regression a COMPILE error rather than something a
     * test has to notice. It does not make the wiring impossible to get wrong: passing an explicit
     * {@code scopes -> { }} here would still compile, and nothing but a boot-level assertion would
     * catch it. A test that wants no handover now says so at the call site, which is also the honest
     * record of which tests cannot observe a fence.
     *
     * @param uiStoreDemand told what this server demands, so the UI-side stores can fence and evict
     *                      (#242). Called twice per SUCCESSFUL publish — widened, then exact — and ONCE
     *                      when the publish fails, which leaves the stores widened on purpose (see
     *                      {@link #publish(boolean)}). So it must be idempotent and must not assume it
     *                      sees a pair.
     */
    DemandCoordinator(final DemandPublisher demandPublisher,
            final Consumer<Set<TableScope>> uiStoreDemand) {
        this(demandPublisher, uiStoreDemand, Executors.newSingleThreadScheduledExecutor(runnable -> {
            final Thread thread = new Thread(runnable, "demand-coordinator");
            thread.setDaemon(true);
            return thread;
        }));
    }

    /** Test seam: an injectable scheduler, so a test can publish deterministically. */
    DemandCoordinator(final DemandPublisher demandPublisher,
            final Consumer<Set<TableScope>> uiStoreDemand, final ScheduledExecutorService executor) {
        this.publisher = demandPublisher;
        this.onDemandChanged = uiStoreDemand;
        this.scheduler = executor;
    }

    /**
     * The metadata contribution: the tables to demand, and which of them are parameterised.
     *
     * <p><strong>Published INLINE, not lingered.</strong> A metadata activation is rare and is never a
     * burst, so it has nothing to coalesce with — and the startup ordering depends on it: the demand
     * router is created AFTER the first contribution precisely so it seeds from demand already on the
     * bus and opens its subscriptions at once, rather than waiting out a poll interval. Deferring this
     * by even a linger breaks that, and the symptom is not an error: it is a table that is simply
     * empty for the first second, which reads as a slow source rather than a missed write.
     *
     * <p>The linger exists for SUBSCRIPTION churn — a scoped view re-subscribes on every param
     * change — which is the only contributor that actually arrives in bursts.
     */
    void metadataDemand(final Set<String> tableIds, final Set<String> withParams) {
        metadataDemand(tableIds, withParams, Set.of(), scope -> Set.of(scope));
    }

    /**
     * @param fixed      physical scopes that resolve entirely to LITERALS — metadata can name these,
     *                   and must, because nothing else will: a virtual table whose inputs are all
     *                   pinned declares no params, so no subscription ever carries a scope for it
     * @param translator a session's held scope, as the PHYSICAL scopes it implies. Identity for a
     *                   physical table; for a virtual one it is the composed mapping, so a virtual
     *                   table's id never reaches a published demand set at all
     */
    synchronized void metadataDemand(final Set<String> tableIds, final Set<String> withParams,
            final Set<TableScope> fixed, final Function<TableScope, Set<TableScope>> translator) {
        // SYNCHRONIZED, which is now the whole guard. This method does not go through
        // `schedule()` — it publishes inline, by design, see above — and the swap changes what
        // `currentDemand()` returns, so without the monitor a publish already inside
        // `publisher.demandScopes` would narrow the stores to a set computed from the OLD
        // contribution. Free: the `publish()` below takes the same monitor one line later.
        this.contribution = new Contribution(Set.copyOf(tableIds), Set.copyOf(withParams),
                Set.copyOf(fixed), translator);
        publish(true);
    }

    /**
     * A session's current scopes.
     *
     * <p>An empty set REMOVES the contribution rather than storing one, which makes a session's end
     * and a session releasing its last scope the same event — and they should be, because they demand
     * the same thing of a source: nothing. It also means the map cannot grow one empty entry per
     * session that ever existed. A session's teardown clears its scopes and fires this, so no separate
     * end-of-session wiring is needed and there is no path that forgets it.
     */
    void sessionScopes(final String sessionId, final Set<TableScope> held) {
        // DELIBERATELY NOT SYNCHRONIZED, and this is load-bearing rather than an optimisation.
        //
        // This is reached from SUBSCRIBE and also from `ResumableSession.dropSubLocked`, which runs
        // under `subsLock` — and on the resume path under `sendLock` as well. Taking this object's
        // monitor here therefore closes a cycle, which round 7 of this MR's review found as a live
        // deadlock after round 6 made this method `synchronized`:
        //
        //   sendLock -> coordinator      a session thread dropping a sub while holding its locks
        //   coordinator -> SubState      `publish()` evicts rows, which notifies a view, which takes
        //                                the conflation lock for that subscription
        //   SubState -> sendLock         a flushing thread holds the conflation lock and sends
        //
        // #245 has since removed that third edge (the conflation state lock is now a leaf; a flush
        // sends holding only the scheduler's flush lock), so THIS cycle is closed twice. That does
        // not make this method free to synchronize: `DemandCoordinator → SourceRuntime → subsLock` (a
        // refresh completing inline) still closes a cycle against a session calling here under
        // `subsLock`. This records the cycle !446 closed, not the whole order, which is written as edges
        // in session-manager.md §Lock order and checked in `SessionLockOrder`.
        //
        // An earlier revision claimed `ResumableSession` always runs `onScopesChanged` outside its
        // locks. That was a citation of the comment on the SUBSCRIBE path generalised to every path,
        // and it is false for drop, unsubscribe, resume and the re-authorization sweep.
        //
        // So the change is HANDED OVER instead of applied: the publishing thread is the single writer
        // of `bySession` and drains this queue before it computes anything. The invariant that makes
        // that safe is stronger than the one two earlier revisions chased — a store's fence always
        // is NEVER NARROWER than the demand last published to the host, because both come from the same
        // drained snapshot. It EQUALS it after a successful publish and is deliberately wider after a
        // failed one, where the host was not told either — and "never narrower" is the half that
        // matters, since narrower drops rows nothing will resend. A change handed over mid-publish is picked up by
        // whichever drain runs after it — `publish()` drains, then `currentDemand()` drains again — and
        // one landing after both waits for the next publish, which its own `schedule()` has queued.
        // Either way the host and the stores receive the SAME set, because both are handed the result
        // of one computation: no row is admitted that the host is not streaming, and no row is held for
        // a scope the host has been told to stop.
        //
        // ONE KNOWN BOUNDARY, pre-existing and not closed here: `SessionManager` evaluates
        // `session.heldScopes()` when the listener fires, and the SUBSCRIBE path fires it OUTSIDE
        // `subsLock` while the drop path fires it inside. Two threads can therefore enqueue snapshots
        // out of order for one session, leaving a released scope demanded until that session's next
        // change. The host keeps streaming it, so the rows are live rather than stale — but they are
        // retained, which is the edge of the sentence above rather than an exception to it.
        //
        // An empty set still means "forget this session", which is applied at the drain.
        pendingSessions.add(new SessionUpdate(sessionId, Set.copyOf(held)));
        schedule();
    }

    /**
     * Apply the handed-over session changes. Callers hold this object's monitor.
     *
     * @return whether any of them actually moved what is demanded — the "changed" test the pre-queue
     *     version did at the call site. Without it every scope event publishes, and every publish
     *     re-scans every parameterised source store twice (once per handover phase, each a full row
     *     scan with the membership predicate) on the one thread that can ever publish. A scoped view
     *     re-subscribes on every param change, so that is not a rare path.
     */
    private boolean drainPendingSessions() {
        boolean changed = false;
        for (SessionUpdate update = pendingSessions.poll(); update != null;
                update = pendingSessions.poll()) {
            if (update.held().isEmpty()) {
                changed |= bySession.remove(update.sessionId()) != null;
            } else {
                changed |= !update.held().equals(bySession.put(update.sessionId(), update.held()));
            }
        }
        return changed;
    }

    /**
     * The set that would be published right now.
     *
     * <p>Exposed for tests because the publish is asynchronous, and asserting on what a fake publisher
     * eventually received tests the scheduler as much as the union.
     */

    synchronized Set<TableScope> currentDemand() {
        // Drains first, so this really is "what would be published right now" — a handed-over session
        // change is otherwise invisible here until the next publish. A no-op when `publish()` just
        // drained; it earns its place for a direct caller, which today means the tests.
        drainPendingSessions();
        // ONE read of the contribution, so every part of this set comes from the same activation.
        final Contribution current = contribution;
        final List<Set<TableScope>> sessions = List.copyOf(bySession.values());
        final Set<TableScope> demand = new LinkedHashSet<>(current.fixedScopes());
        for (final String tableId : current.tables()) {
            // A parameterised table is never demanded unscoped: "all files" is a scope nobody asked
            // for, and the adapter refuses it. Its demand comes from subscriptions or not at all.
            if (!current.parameterised().contains(tableId)) {
                demand.add(TableScope.unscoped(tableId));
            }
        }
        for (final Set<TableScope> held : sessions) {
            // TRANSLATED here, not where it is held. A session holds the scope it subscribed with —
            // the membership predicate and the per-session cap both need that one — but a virtual
            // table's id means nothing to an adapter, so what is PUBLISHED is the physical scopes it
            // implies. Doing it here also means a virtual id can never leak into a demand set.
            held.forEach(scope -> demand.addAll(current.translate().apply(scope)));
        }
        return demand;
    }

    private void schedule() {
        if (closed || !dirty.compareAndSet(false, true)) {
            return;   // a publish is already pending; it will read the freshest state when it runs
        }
        try {
            pending = scheduler.schedule(() -> publish(false), LINGER.toMillis(),
                    TimeUnit.MILLISECONDS);
        } catch (final RuntimeException e) {
            dirty.set(false);
            if (!closed) {
                throw e;
            }
        }
    }

    /**
     * Compute AND publish under one lock, so a full-set replace can never be overtaken by a stale one.
     *
     * <p>Two publishers exist — the inline metadata path and the lingered scheduled one — and without
     * this they interleave: the scheduled task computes the old set, the inline metadata publish lands
     * the new one, and the scheduled task then writes its stale set LAST. Demand is a full-set replace
     * per UI server, so the loser is not a delayed update, it is a retraction of demand that is still
     * held — and the symptom is a source that stops being fed for no visible reason.
     *
     * <p>Computing inside the lock is what makes the last writer also the freshest: whichever thread
     * acquires last reads current state and publishes it, whatever order they arrived in.
     */
    private synchronized void publish(final boolean force) {
        dirty.set(false);
        if (closed) {
            return;
        }
        final boolean moved = drainPendingSessions();
        if (!force && !moved && !republishNeeded) {
            // Nothing a session handed over actually changed the set, so the stores and the host are
            // already in step and re-publishing would only re-scan every fenced store. `force` is for
            // `metadataDemand`, whose change is in the contribution rather than the queue.
            return;
        }
        final Set<TableScope> demand = currentDemand();
        // TWO-PHASE HANDOVER to the UI-side store (#242), and the order is the design rather than a
        // detail. The store fences incoming rows by what is demanded and evicts what is not, so:
        //
        //   WIDEN FIRST. If the host were told before the fence admitted a newly demanded scope, it
        //   could begin streaming into a store that rejects it — rows a client is waiting for, dropped,
        //   with nothing to re-send them. Widening before the publish makes that impossible.
        //
        //   NARROW ONLY ON SUCCESS, and after. `publisher.demandScopes` is contained below precisely
        //   because it can fail; narrowing regardless would leave the fence tighter than what the host
        //   still believes it should stream. Inside the try, after the call returns, is the only place
        //   that is true.
        //
        // Union-then-replace, rather than one call: it is the project's latch rule — arm a guard before
        // the state it protects, release it last (#229/#231/#232) — and the widening phase evicts
        // nothing by construction, because a set that only grows makes nothing newly undemanded.
        // ONE set for both the host and the stores: the PUBLISHED (translated) demand, which is
        // exactly what a source table's store needs — and only source stores are fenced (see
        // `MarketDataBackend.tellStores`). So there is no second form to keep in step, and — with
        // the only writers of what is demanded being `metadataDemand` (on this monitor) and
        // `drainPendingSessions` (called only from under it) — so nothing can change the set between
        // computing it and handing it over. `sessionScopes` itself takes no monitor; it enqueues.
        final Set<TableScope> widened = new LinkedHashSet<>(handedOver);
        widened.addAll(demand);
        onDemandChanged.accept(widened);
        try {
            publisher.demandScopes(demand);
            // EXACT, unconditionally. Nothing can have changed what is demanded since `demand` was
            // computed, and the reason is NOT that both mutators hold this monitor — `sessionScopes`
            // deliberately does not, which is round 7's fix. It is that the only WRITERS of the state
            // `currentDemand()` reads are `metadataDemand` (on this monitor) and
            // `drainPendingSessions` (called only from under it); `sessionScopes` enqueues and writes
            // nothing. A revision counter stood here for two rounds and was the wrong shape — see
            // `sessionScopes` for why detecting the disagreement is already too late. (Third time this
            // particular stale claim has been corrected: it had three copies and I swept twice.)
            handedOver = Set.copyOf(demand);
            republishNeeded = false;
            onDemandChanged.accept(demand);
            LOG.debug("declared demand for {} scope(s)", demand.size());
        } catch (final RuntimeException e) {
            // Contained: a failed publish must not kill the only thread that can ever publish again.
            // The next publish re-publishes the whole set, so a transient failure self-heals — and
            // `republishNeeded` is what makes "the next publish" happen even when the next change
            // turns out to move nothing.
            republishNeeded = true;
            LOG.warn("failed to publish demand ({} scopes): {}", demand.size(), e.getMessage());
        }
    }

    @Override
    public void close() {
        // Anything a session hands over from here on is never drained: `schedule()` returns early once
        // closed. Bounded by the number of sessions ending during shutdown, and the demand set is about
        // to stop mattering, so it is left rather than drained into a map nobody will read.
        closed = true;
        final ScheduledFuture<?> inFlight = pending;
        if (inFlight != null) {
            inFlight.cancel(false);
        }
        scheduler.shutdownNow();
    }
}
