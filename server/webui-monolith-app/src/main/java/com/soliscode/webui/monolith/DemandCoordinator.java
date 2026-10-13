package com.soliscode.webui.monolith;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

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

    private static final Logger log = LoggerFactory.getLogger(DemandCoordinator.class);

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
    /** Per-session scope contributions, by session id — removed when a session ends. */
    private final Map<String, Set<TableScope>> bySession = new ConcurrentHashMap<>();
    /** Table ids the ACTIVE METADATA says to demand; replaced wholesale on each activation. */
    /**
     * The metadata contribution, as ONE value.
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

    private volatile Contribution contribution =
            new Contribution(Set.of(), Set.of(), Set.of(), scope -> Set.of(scope));
    /** Which of those tables declare params, and so must NOT be demanded unscoped. */

    private final AtomicBoolean dirty = new AtomicBoolean();
    private volatile ScheduledFuture<?> pending;
    private volatile boolean closed;

    DemandCoordinator(final DemandPublisher demandPublisher) {
        this(demandPublisher, scopes -> { });
    }

    /**
     * @param uiStoreDemand told what this server demands, so the UI-side stores can fence and evict
     *                      (#242). Called TWICE per publish — see {@link #publish()}. A no-op default
     *                      keeps every existing caller and test unchanged.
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
    DemandCoordinator(final DemandPublisher demandPublisher, final ScheduledExecutorService executor) {
        this(demandPublisher, scopes -> { }, executor);
    }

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
    void metadataDemand(final Set<String> tableIds, final Set<String> withParams,
            final Set<TableScope> fixed, final Function<TableScope, Set<TableScope>> translator) {
        this.contribution = new Contribution(Set.copyOf(tableIds), Set.copyOf(withParams),
                Set.copyOf(fixed), translator);
        publish();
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
        final boolean changed = held.isEmpty()
                ? bySession.remove(sessionId) != null
                : !Set.copyOf(held).equals(bySession.put(sessionId, Set.copyOf(held)));
        if (changed) {
            schedule();
        }
    }

    /**
     * The set that would be published right now.
     *
     * <p>Exposed for tests because the publish is asynchronous, and asserting on what a fake publisher
     * eventually received tests the scheduler as much as the union.
     */
    /**
     * What the UI-SIDE stores need, which is NOT what is published (#242).
     *
     * <p>{@link #currentDemand()} TRANSLATES a virtual table's scope into the physical scopes it
     * implies, because "a virtual table's id means nothing to an adapter". The UI-side stores are the
     * other way round: a scoped virtual table's own {@code MaterializedTable} is keyed by ITS id and
     * holds rows carrying ITS param columns, so the translated set names nothing it recognises.
     *
     * <p>Handing it the published set was a Blocker on this MR's review, and a worse bug than the one
     * being fixed: for {@code big(folder -> files.dir)} nothing in the published set has
     * {@code tableId == "big"}, so the store would be told NOTHING is demanded — evicting every row in
     * the virtual output table and fencing every future write to it. It passed the full reactor only
     * because no bundled app declares a scoped virtual table, which is #189.
     *
     * <p>So this is the UNION of both forms. Each is needed and neither suffices:
     *
     * <ul>
     *   <li>UNTRANSLATED, so a scoped virtual table's store sees its own scopes;</li>
     *   <li>TRANSLATED, so a source table's store sees the demand a virtual subscription generates for
     *       it — a client subscribing only to {@code big} still causes {@code files} rows to flow.</li>
     * </ul>
     *
     * <p>Every entry is keyed by its own table id, so the per-table filter on the other end picks the
     * right ones and the two forms cannot be confused for each other.
     */
    Set<TableScope> currentStoreDemand() {
        return forms().forStores();
    }

    Set<TableScope> currentDemand() {
        return forms().published();
    }

    /** The two demand forms, from ONE snapshot. See {@link #forms()}. */
    private record DemandForms(Set<TableScope> published, Set<TableScope> forStores) { }

    /**
     * Build BOTH demand forms from one read of the contribution and ONE traversal of the sessions.
     *
     * <p>They used to be two live reads — {@code currentStoreDemand()} called {@code currentDemand()}
     * and then walked {@code bySession} again — and that disagreement was NOT benign, which is a
     * Blocker this MR's review found in the fix for this MR's own defect. {@code bySession} is mutated
     * off this monitor, so a session that RE-SUBSCRIBED between the two reads produced a published set
     * computed without it and a store set computed with it: the host is told the narrowed demand and
     * stops streaming, while the stores are left WIDENED and never evict. The re-subscribe is then
     * seeded from the rows the release should have removed — #242's exact defect, reintroduced through
     * its own fix, and self-healing does not help because a later publish cannot un-deliver a seed.
     *
     * <p>One snapshot makes the disagreement unreachable rather than unlikely. The inner sets are
     * already immutable (stored with {@code Set.copyOf}), so copying the values list is a real
     * snapshot and not a view.
     */
    private DemandForms forms() {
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
        // The STORE form adds each session's scopes UNTRANSLATED, on top of the published set. Both
        // arms are needed and neither suffices alone: untranslated so a scoped virtual table's own
        // store sees the scopes held against ITS id, translated so a source table's store sees the
        // demand a virtual subscription generates for it. Every entry is keyed by its own table id, so
        // the per-table filter on the other end cannot confuse the two forms.
        final Set<TableScope> forStores = new LinkedHashSet<>(demand);
        for (final Set<TableScope> held : sessions) {
            forStores.addAll(held);
        }
        return new DemandForms(demand, forStores);
    }

    private void schedule() {
        if (closed || !dirty.compareAndSet(false, true)) {
            return;   // a publish is already pending; it will read the freshest state when it runs
        }
        try {
            pending = scheduler.schedule(this::publish, LINGER.toMillis(), TimeUnit.MILLISECONDS);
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
    private synchronized void publish() {
        dirty.set(false);
        if (closed) {
            return;
        }
        // ONE snapshot for both forms: see `forms()`. Computing them separately let a re-subscribe
        // land between the two reads, narrowing the host while leaving the stores widened.
        final DemandForms forms = forms();
        final Set<TableScope> demand = forms.published();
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
        // The STORE form, not `demand`: see `currentStoreDemand()`. Handing over the published set
        // would tell a scoped virtual table's store that nothing is demanded.
        final Set<TableScope> forStores = forms.forStores();
        final Set<TableScope> widened = new LinkedHashSet<>(handedOver);
        widened.addAll(forStores);
        onDemandChanged.accept(widened);
        try {
            publisher.demandScopes(demand);
            handedOver = Set.copyOf(forStores);
            onDemandChanged.accept(forStores);
            log.debug("declared demand for {} scope(s)", demand.size());
        } catch (final RuntimeException e) {
            // Contained: a failed publish must not kill the only thread that can ever publish again.
            // The next change re-publishes the whole set, so a transient failure self-heals.
            log.warn("failed to publish demand ({} scopes): {}", demand.size(), e.getMessage());
        }
    }

    @Override
    public void close() {
        closed = true;
        final ScheduledFuture<?> inFlight = pending;
        if (inFlight != null) {
            inFlight.cancel(false);
        }
        scheduler.shutdownNow();
    }
}
