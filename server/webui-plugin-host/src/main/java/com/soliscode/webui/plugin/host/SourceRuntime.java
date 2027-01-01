/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.lang.System.Logger.Level;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Config;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.Plugin;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.SubscriptionRequest;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.plugin.host.call.PluginCall;
import com.soliscode.webui.plugin.host.ingest.LastValueCache;
import com.soliscode.webui.plugin.host.ingest.SnapshotDiff;
import com.soliscode.webui.plugin.host.ingest.SourceIngestBridge;
import com.soliscode.webui.plugin.host.ingest.SourceThrottle;
import com.soliscode.webui.plugin.host.ingest.ThrottleConfig;
import com.soliscode.webui.plugin.host.ingest.ThrottlingListener;
import com.soliscode.webui.plugin.host.supervise.InstanceListener;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.SnapshotServer;
import com.soliscode.webui.transport.spi.TableScope;
import com.soliscode.webui.transport.spi.Transport;

/**
 * The host-side ingest wiring for one source: it owns, per table the source serves, a
 * {@link LastValueCache} fed by a {@link SourceIngestBridge} and a registered snapshot provider, and it
 * opens/closes the plugin's {@code subscribe} streams to match bus demand (plugin-host.md §Source
 * instantiation, §Snapshot service). Subscriptions open lazily — never at start — and only for demanded
 * tables this source actually serves.
 *
 * <p>The cache, publisher, and snapshot registration outlive the plugin instance: they are created once
 * (publisher at {@link #create}, provider at {@link #start()}) and survive restarts, so snapshots keep
 * serving from the last-value cache while a crashed source is restarting. A subscription, by contrast,
 * is bound to a single instance via a per-activation {@link SourceIngestBridge}. This runtime is the
 * supervisor's {@link InstanceListener}: on each restart it re-opens the demanded subscriptions on the
 * fresh instance ({@link #onActivate}) and {@link SourceIngestBridge#detach() fences} the dead
 * instance's bridges ({@link #onDeactivate}) so an abandoned/hung instance that keeps ticking cannot
 * publish stale records over its replacement.
 *
 * <p>All subscription state — the demanded set, the active instance, and the open streams — is guarded
 * by {@link #monitor}, so demand changes (from the UI-server tier, off any thread) and instance activations
 * (under the supervisor's monitor) reconcile against one consistent view. {@link #reconcile} is the one
 * place that touches the plugin's {@code subscribe}/{@code close}; those plugin-SPI calls are contained
 * ({@code Throwable}) so a faulty plugin can never wedge demand handling or the supervisor's transition.
 *
 * <p><strong>One read of the active instance is deliberately outside that guard</strong> (ADR-0035
 * slice 8). {@link #currentPlugin()} reads {@code active} without the monitor, because the one caller
 * — the SUBSCRIBE-path scope refusal — cannot take it: {@link #reconcileDemand} holds this monitor
 * across the plugin's {@code subscribe}, so an accessor that synchronized would block a client's
 * SUBSCRIBE behind a slow plugin with no deadline able to fire. {@code active} is therefore
 * {@code volatile}, and the caller may observe null (never started, or already deactivated) or an
 * instance whose {@code stop()} has been scheduled — which is why {@code refuseScope} is documented on
 * the SPI as callable concurrently with {@code stop()}. Every OTHER use of the instance, including
 * {@link #activePlugin()}, still takes the monitor and still means what it did.
 */
public final class SourceRuntime implements InstanceListener, DemandTarget, AutoCloseable {

    private static final System.Logger LOG = System.getLogger(SourceRuntime.class.getName());

    /**
     * The scheduler of a runtime built without one: every task is refused with an
     * {@link IllegalStateException}, which each use site contains and logs as a scheduler that would
     * not take the task.
     */
    private static final Scheduler NO_SCHEDULER = new Scheduler() {
        @Override
        public void execute(final Runnable task) {
            throw refused();
        }

        @Override
        public ScheduledHandle schedule(final Runnable task, final Duration delay) {
            throw refused();
        }

        @Override
        public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
                final Duration period) {
            throw refused();
        }

        private IllegalStateException refused() {
            return new IllegalStateException("this source runtime was built without a scheduler");
        }
    };

    /**
     * The runtime monitor the class javadoc describes. Its own object and not {@code this}, so that no holder
     * of a runtime can take it; package-private for the one test that must hold it.
     */
    final Object monitor = new Object();
    private final String sourceId;
    private final boolean subscribeCapable;
    // Whether the plugin CLASS overrides scopeReleased, decided once at start (ADR-0035 slice 9).
    // Here rather than on SourceController, unlike slice 8's refuseScope flag, because the consumer is
    // the release branch in `reconcile` and a runtime holds no reference to a controller. Same reason
    // `subscribeCapable` is here: a descriptor-derived fact the runtime is the one to act on.
    private volatile boolean signalsRelease;
    private final Map<String, Table> tables;
    /** Per-source inbound throttle (token bucket + coalescing), or null when no policy is configured. */
    private final @Nullable SourceThrottle throttle;
    /**
     * Scheduler for throttle drain ticks and pull-table reads. A runtime built without one (the
     * test-only {@link #create(Transport, SourceDefinition, boolean)}) holds {@link #NO_SCHEDULER},
     * which refuses every task: each use site already contains a scheduler that will not take one.
     */
    private final Scheduler scheduler;

    /** Demanded SCOPES this source serves (already intersected with {@link #tables}). */
    private final Set<TableScope> demanded = new HashSet<>();
    /**
     * Open streams on the active instance, keyed by SCOPE (ADR-0035 §3).
     *
     * <p>Keyed by scope rather than table because a table can be demanded at two scopes at once — two
     * viewers on two directories — and each is its own subscription with its own params. A per-table
     * map could hold only one of them, so the second viewer would silently get the first one's data.
     */
    private final Map<TableScope, OpenStream> open = new LinkedHashMap<>();
    /**
     * Scopes whose rows are in the shared cache — what eviction must follow.
     *
     * <p>Deliberately NOT {@link #open}. A deactivate clears the open map without any demand having
     * changed, so a demand drop arriving while the source is down would find nothing to release and
     * the rows would stay in the cache through the whole restart — served to anyone who snapshots the
     * table meanwhile. Rows are held because something DEMANDED them, so the release follows demand.
     */
    private final Set<TableScope> materialised = new HashSet<>();
    /**
     * What each materialised scope is showing (ADR-0035 §4) — read by the UI tier AT SEND TIME.
     *
     * <p>Concurrent and outside the runtime monitor on purpose: a reader asking "is this scope
     * whole" is on a session's send path and must not queue behind a reconcile holding the
     * monitor across a plugin call. The map is the state's only home; the sink below carries the
     * address of a change and never the value.
     */
    private final Map<TableScope, Owned> scopeStates = new ConcurrentHashMap<>();
    /** Told when a scope's state changes, so the tier that renders it can come and read the current one. */
    private volatile ScopeStateSink scopeStateSink = scope -> { };
    // VOLATILE for the lock-free {@link #currentPlugin()} read only; every write is still under this
    // monitor and every other read still takes it. See the class javadoc for why the exception exists.
    private volatile @Nullable Plugin active;
    private boolean started;
    private boolean closed;
    // The active singleton tenure's lease epoch (issue #44), captured from the held SourceLease at
    // activation and stamped on every published record; 0 for a non-singleton source (unfenced). Constant
    // for the runtime's serving life — activation is one-shot, a new tenure is a new runtime/process.
    private long leaseEpoch;

    private SourceRuntime(final String source, final boolean canSubscribe, final Map<String, Table> served,
            final @Nullable SourceThrottle sourceThrottle, final @Nullable Scheduler drainScheduler) {
        this.sourceId = source;
        this.subscribeCapable = canSubscribe;
        this.tables = served;
        this.throttle = sourceThrottle;
        this.scheduler = drainScheduler != null ? drainScheduler : NO_SCHEDULER;
    }

    /**
     * Build the ingest wiring for {@code definition}'s tables over {@code transport}: a cache + record
     * publisher per table, ready for {@link #start()} to register snapshot providers. Snapshot
     * registration is deferred to {@code start} (so a source whose id is rejected as a duplicate never
     * clobbers the live source's provider for a shared table); a partial failure here closes any
     * publishers already created.
     */
    static SourceRuntime create(final Transport transport, final SourceDefinition definition,
            final boolean subscribeCapable) {
        return create(transport, definition, subscribeCapable, Clock.systemUTC(), null);
    }

    /**
     * As {@link #create(Transport, SourceDefinition, boolean)} but with the {@code clock} and
     * {@code scheduler} the inbound throttle needs (the token bucket reads the clock; coalescing drains on
     * the scheduler). A scheduler is required when {@code definition.throttle().enabled()}; the no-clock
     * overload is for tests of unthrottled sources.
     *
     * @param scheduler the source's scheduler, or null for an unthrottled source; a runtime given null
     *                  refuses the work it would schedule (a pull table's reads), contained and logged
     */
    static SourceRuntime create(final Transport transport, final SourceDefinition definition,
            final boolean subscribeCapable, final Clock clock, final @Nullable Scheduler scheduler) {
        Objects.requireNonNull(transport, "transport");
        Objects.requireNonNull(clock, "clock");
        final ThrottleConfig throttleConfig = definition.throttle();
        if (throttleConfig.enabled() && scheduler == null) {
            throw new IllegalArgumentException("a throttled source needs a scheduler: " + definition.sourceId());
        }
        final @Nullable SourceThrottle throttle =
                throttleConfig.enabled() ? new SourceThrottle(throttleConfig, clock) : null;
        final Map<String, Table> served = new LinkedHashMap<>();
        try {
            for (final TableSpec spec : definition.tables()) {
                served.put(spec.tableId(),
                        new Table(spec, new LastValueCache(), transport.recordPublisher(spec.tableId()), transport));
            }
        } catch (final RuntimeException e) {
            for (final Table table : served.values()) {
                table.closePublisher();
            }
            throw e;
        }
        return new SourceRuntime(definition.sourceId(), subscribeCapable, served, throttle, scheduler);
    }

    /** Where a scope-state change is announced (the host wires this to the tier that renders it). */
    void scopeStateSink(final ScopeStateSink sink) {
        this.scopeStateSink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Whether this source's plugin overrides {@code scopeReleased}, so a release is worth signalling.
     *
     * <p>A descriptor is a claim and the override is the capability — the same rule slice 8 applied to
     * {@code refuseScope}. It matters for the same reason: the default does nothing, which above this
     * class is indistinguishable from never having been called, so without it every release of every
     * pull scope would pay a scheduled task to reach a method that returns immediately.
     */
    void signalsRelease(final boolean overrides) {
        this.signalsRelease = overrides;
    }

    /**
     * What {@code scope} is currently showing, or empty when this source does not materialise it.
     *
     * <p>Empty and {@link ScopeState#UNREAD} are different answers: empty means "not mine / never
     * materialised", UNREAD means "mine, and nothing has looked yet". Both say nothing to a client;
     * they differ to anyone asking whether this runtime holds the scope at all.
     */
    Optional<ScopeState> scopeState(final TableScope scope) {
        return Optional.ofNullable(scopeStates.get(scope)).map(Owned::state);
    }

    /**
     * A scope's state and the materialisation ENTITLED to change it.
     *
     * <p>The owner is the half that took a review round to find. A released scope's entry is gone, so
     * a late answer for it writes nothing — but a scope released and then re-opened has an entry
     * again, and "an entry exists" does not mean "this materialisation still owns it". Without the
     * owner, a snapshot that had been blocked across the release could land afterwards and overwrite
     * the fresh materialisation's answer with one about rows nobody holds any more.
     */
    private record Owned(Materialisation owner, ScopeState state) { }

    /**
     * Ask for a manual re-read of {@code scope}; empty when this source does not materialise it.
     *
     * <p>Empty is the NOT_REFRESHABLE answer one tier up: a push table has nothing to re-materialise,
     * and neither has a scope nobody holds. The materialisation decides the rest — it owns the queue,
     * because the queue is per SCOPE and so is the work.
     */
    Optional<CompletionStage<RefreshOutcome>> refresh(final TableScope scope) {
        final Materialisation driver = driverFor(scope);
        return driver == null ? Optional.empty() : Optional.of(driver.requestRead());
    }

    /**
     * The SOURCE says what we hold for {@code scope} is stale (ADR-0035 slice 9).
     *
     * <p>False when this source does not materialise that scope — a push table, a table it does not
     * serve, a scope nobody holds, or params that do not compare equal to the ones it was given. All
     * four are ordinary rather than faults, and the caller logs them; distinguishing them here would be
     * inventing severity for a race.
     *
     * <p>Takes no monitor, like {@link #refresh}: a plugin calls this from its own thread, and the one
     * lock it must not wait on is the one {@code reconcile} holds across plugin calls.
     */
    boolean invalidate(final TableScope scope, final Duration floor) {
        final Materialisation driver = driverFor(scope);
        // A FENCED materialisation is a scope that is going away, so `invalidated` declines it — and
        // that must read as "not ours" here rather than as acceptance, or an invalidation arriving
        // during a restart is counted as served and, worse, skips the DEBUG line that is the only way
        // to tell a correct race from a feature that never worked.
        return driver != null && driver.invalidated(floor.toNanos());
    }

    /**
     * A successful command says every scope this source holds for {@code tableId} is stale (#316,
     * command-router.md §Refresh on success). Each held scope goes through the same debounced
     * {@link Materialisation#invalidated} as {@link #invalidate}.
     *
     * <p>Takes no monitor, like {@link #invalidate}: it runs on whatever thread answered the command,
     * which can be one the host is draining while reconcile holds this monitor across a plugin call.
     * It walks {@link #scopeStates}, which is concurrent for exactly this kind of reader, so a scope
     * opened or released mid-walk is either seen or not — and one opened a moment later reads fresh.
     *
     * @return how many held scopes accepted the re-read (none for a push table or one not served)
     */
    int invalidateTable(final String tableId, final Duration floor) {
        if (!isPull(tableId)) {
            return 0;
        }
        int accepted = 0;
        for (final Map.Entry<TableScope, Owned> held : scopeStates.entrySet()) {
            if (held.getKey().tableId().equals(tableId) && held.getValue().owner().invalidated(floor.toNanos())) {
                accepted++;
            }
        }
        return accepted;
    }

    /** False when {@code scope} was read manually inside {@code floor} — or is not ours at all. */
    boolean allowManualRefresh(final TableScope scope, final Duration floor) {
        final Materialisation driver = driverFor(scope);
        return driver != null && driver.allowManualRead(floor.toNanos());
    }

    /** The live materialisation for {@code scope}, or null — the owner recorded with its state. */
    private @Nullable Materialisation driverFor(final TableScope scope) {
        final Owned owned = scopeStates.get(scope);
        return owned == null ? null : owned.owner();
    }

    /** True when {@code tableId} is one this source MATERIALISES (a pull table, ADR-0035 §4). */
    boolean isPull(final String tableId) {
        final Table table = tables.get(tableId);
        return table != null && table.spec.feed().isPull();
    }

    /** True when this source serves {@code tableId} (the host routes a scope-state read by table). */
    boolean serves(final String tableId) {
        return tables.containsKey(tableId);
    }

    /** Start unfenced (epoch 0) — a non-singleton source or a test fixture. */
    void start() {
        start(0L);
    }

    /**
     * Register the snapshot provider for each served table. Called once, after the source id is claimed,
     * with the tenure's lease epoch ({@code 0} for a non-singleton source) — stamped on every record so a
     * subscriber fences a superseded holder after a failover (issue #44).
     */
    void start(final long tenureLeaseEpoch) {
        synchronized (monitor) {
            if (closed) {
                throw new IllegalStateException("source runtime already closed: " + sourceId);
            }
            if (started) {
                throw new IllegalStateException("source runtime already started: " + sourceId);
            }
            this.leaseEpoch = tenureLeaseEpoch;
            started = true;
            for (final Table table : tables.values()) {
                table.registerSnapshotProvider(tenureLeaseEpoch);
            }
        }
    }

    /**
     * Deregister the snapshot providers only (issue #44 slice 3) — a narrow step-down op that stops this
     * host from serving snapshots the instant it loses the lease, WITHOUT tearing down subscriptions or the
     * publisher (those follow when the supervisor stops the instance). A cross-process requester whose
     * expected epoch has moved on then gets no reply from this superseded holder and re-routes to the new
     * owner. Idempotent; called only on the lease-loss path (never on a same-tenure restart/deactivate).
     */
    void deregisterSnapshotProviders() {
        synchronized (monitor) {
            for (final Table table : tables.values()) {
                table.deregisterSnapshotProvider();
            }
        }
    }

    /**
     * Declare the set of demanded tables (full-set, idempotent — matching the bus demand contract) and
     * reconcile subscriptions: open streams for newly-demanded served tables on the active instance,
     * close those no longer demanded. Tables this source does not serve are ignored. The explicit seam
     * behind {@link SourceHandle#demand}; the bus-driven path is {@link #reconcileDemand}.
     *
     * @param tableIds every table id demanded right now, each taken unscoped; a parameterised table is
     *                 skipped with a warning, since a scope cannot be invented for it. A no-op once closed.
     */
    public void demand(final Set<String> tableIds) {
        synchronized (monitor) {
            if (closed) {
                return;
            }
            final Set<TableScope> scopes = new LinkedHashSet<>();
            for (final String tableId : tableIds) {
                scopes.add(TableScope.unscoped(tableId));
            }
            applyDemanded(scopes);
            reconcile();
        }
    }

    /**
     * The scoped form of {@link #demand(Set)} — the full-set replace a scoped caller declares.
     *
     * @param scopes every scope demanded right now; those on tables this source does not serve are ignored.
     *               A no-op once closed.
     */
    public void demandScopes(final Set<TableScope> scopes) {
        synchronized (monitor) {
            if (closed) {
                return;
            }
            applyDemanded(scopes);
            reconcile();
        }
    }

    /**
     * Reconcile to current bus demand, read from {@code currentDemand} <em>inside this lock</em>. Reading
     * under the lock (rather than a value captured by the caller) is what makes concurrent reconciles
     * converge: when several router tasks and a new-source catch-up race, whichever acquires the lock
     * last reads the freshest demand, so the source never settles on a stale union regardless of how the
     * scheduler ordered the tasks (plugin-host.md §Source instantiation; demand is full-set/idempotent).
     */
    @Override
    public void reconcileDemand(final Supplier<Set<TableScope>> currentDemand) {
        synchronized (monitor) {
            if (closed) {
                return;
            }
            applyDemanded(currentDemand.get());
            reconcile();
        }
    }

    /**
     * Replace the demanded set with the served, <em>serveable</em> subset of {@code scopes}. Caller
     * holds the lock.
     *
     * <p>The filter is here and only here because every path arrives through it — the explicit
     * {@link #demand} seam and the bus-driven {@link #reconcileDemand} alike. Guarding one caller
     * would leave the other open, and the other is the one production uses.
     */
    private void applyDemanded(final Set<TableScope> scopes) {
        demanded.clear();
        for (final TableScope scope : scopes) {
            final Table table = tables.get(scope.tableId());
            if (table == null) {
                continue;
            }
            // An unscoped demand for a PARAMETERISED table is a fabrication, not a broad request:
            // the source would be asked to serve "all files" when nobody asked for that, and §1's
            // whole point is that a source handed no directory has nothing to enumerate. A caller
            // that cannot name a scope does not get one invented — the same rule the Kafka path
            // follows, applied to whoever declared this demand.
            if (scope.isUnscoped() && !table.spec.params().isEmpty()) {
                LOG.log(Level.WARNING, () -> "source " + sourceId + " was handed unscoped demand for '"
                        + scope.tableId() + "', which declares params "
                        + table.spec.params().stream().map(TableSpec.Param::id).toList()
                        + " — a scope cannot be invented, so it is not demanded");
                continue;
            }
            demanded.add(scope);
        }
    }

    @Override
    public void onActivate(final Plugin instance) {
        synchronized (monitor) {
            if (closed) {
                return;
            }
            // A fresh instance: any stream still mapped belongs to the prior (now-stopped) instance, so fence
            // and drop it (onDeactivate already did in the normal path) and re-open against the new one.
            fenceAndDrop();
            active = instance;
            reconcile();
        }
    }

    @Override
    public void onDeactivate() {
        synchronized (monitor) {
            // The instance is being stopped; fence its bridges so a hung instance that keeps ticking is
            // dropped, and forget the handles (its stop() closes the streams — closing here would be a
            // plugin-SPI call under the supervisor monitor). Fencing is the correctness guard, not the close.
            fenceAndDrop();
            active = null;
        }
    }

    /**
     * The currently-active plugin instance, if one is running (used by the command bridge to dispatch).
     *
     * @return the active instance, or empty while restarting, stopped or not yet activated
     */
    public Optional<Plugin> activePlugin() {
        synchronized (monitor) {
            return Optional.ofNullable(active);
        }
    }

    /**
     * The active instance read WITHOUT this monitor, for the SUBSCRIBE-path scope refusal alone.
     *
     * <p>Not a convenience: {@link #activePlugin()} cannot serve that caller, because this monitor is
     * held across the plugin's {@code subscribe} in {@link #reconcile}, so a client's SUBSCRIBE would
     * block on a slow plugin with nothing able to time it out. The value may be stale by the time it
     * is used — the instance may be mid-stop — which the SPI's {@code refuseScope} contract allows.
     */
    Optional<Plugin> currentPlugin() {
        return Optional.ofNullable(active);
    }

    /**
     * Adopt a hot-patched config on the live instance (ADR-0021 / O7), under this lock so it is coordinated
     * with instance swaps (a concurrent restart never sees a half-applied config). A no-op while the source
     * is restarting (no active instance) — that restart re-inits from the patched context config instead. A
     * plugin exception propagates to the host, which contains it to this source and reports the failure.
     *
     * @param newConfig the patched config, passed to the live instance's {@code reconfigure}
     */
    public void reconfigure(final Config newConfig) {
        synchronized (monitor) {
            if (closed || active == null) {
                return;
            }
            final Plugin reconfiguring = active;
            PluginCall.run(reconfiguring, () -> reconfiguring.reconfigure(newConfig));
        }
    }

    /** Close open subscriptions and deregister snapshot providers. Idempotent. */
    @Override
    public void close() {
        synchronized (monitor) {
            if (closed) {
                return;
            }
            closed = true;
            demanded.clear();
            // onDeactivate (via the supervisor's stop()) normally fenced and dropped the streams already, so
            // open is empty here; close anything left defensively — on the stopSource path the instance may
            // still be alive, in which case these are real demand-drop closes.
            for (final OpenStream stream : new ArrayList<>(open.values())) {
                stream.fence();
                stream.close();
            }
            open.clear();
            // A closed runtime holds nothing, so it must SAY nothing: leaving the scope states behind
            // would answer a reader after the rows are gone, and would let an answer still inside a
            // plugin write one afterwards — the entry's absence is what refuses it (see `record`).
            // Closed and released are the same fact from a reader's side, so they leave the same trace.
            scopeStates.clear();
            materialised.clear();
            active = null;
            for (final Table table : tables.values()) {
                table.deregisterSnapshotProvider();
                table.closePublisher();
            }
        }
    }

    /** Bring {@link #open} in line with {@link #demanded} on the {@link #active} instance. Caller holds the lock. */
    private void reconcile() {
        // Close subscriptions no longer demanded (a real demand-drop on the live instance) — fence first
        // so a slow close can't let a straggler publish after the drop.
        open.entrySet().removeIf(entry -> {
            if (demanded.contains(entry.getKey())) {
                return false;
            }
            // FENCE, then EVICT, then CLOSE — the order is the observable contract.
            //
            // Fencing first stops the bridge before its rows are removed, so an emit cannot re-land a
            // row behind the eviction. Closing LAST means the plugin's close callback — the only
            // release signal anything outside this class can see — fires after the rows are already
            // gone. With close first, an observer could be told the scope was released and still read
            // its rows, which is a race a test will find occasionally and a user will find once.
            // FENCE, then EVICT, then CLOSE — the order is the observable contract, and closing
            // before evicting is a race a test finds occasionally and a user finds once: the plugin's
            // close callback is the only release signal anything outside this class can see, so it
            // must fire after the rows are already gone.
            entry.getValue().fence();
            evictScope(entry.getKey());
            materialised.remove(entry.getKey());
            scopeStates.remove(entry.getKey());
            entry.getValue().close();
            // ...and TELL the source, if it asked to be told (ADR-0035 slice 9). This branch and no
            // other: the `materialised` sweep below runs when the instance is already down, the
            // rollback in `openMaterialisation` releases something never opened, and `close()` is
            // followed by the source's own scheduler closing, which ends every task a plugin runs.
            signalRelease(entry.getKey());
            return true;
        });
        // ...and the scopes with no open entry AT ALL. A deactivate clears `open` on its own, so a
        // demand drop arriving while the source is down would otherwise release nothing and the rows
        // would sit in the shared cache for the whole restart — served to anyone who snapshots the
        // table meanwhile. Rows are held because something DEMANDED them, so the release follows
        // demand rather than the stream that happened to fill them.
        materialised.removeIf(scope -> {
            if (demanded.contains(scope) || open.containsKey(scope)) {
                return false;
            }
            evictScope(scope);
            scopeStates.remove(scope);
            return true;
        });
        // A configured instance need not be a data source at all since ADR-0029 §8 (an action-only
        // plugin is configured the same way, to get a lifecycle and an id), so narrow before
        // subscribing rather than assuming. `subscribeCapable` is the descriptor's claim; this is the
        // type's — and a plugin that claimed SUBSCRIBE without implementing the interface would
        // otherwise reach `subscribe` and fail per-table, at open time.
        if (!(active instanceof final DataSourcePlugin dataSource)) {
            return;
        }
        // Open subscriptions for demanded-but-not-yet-open served tables on the active instance.
        for (final TableScope scope : demanded) {
            if (open.containsKey(scope)) {
                continue;
            }
            final String tableId = scope.tableId();
            final Table table = Objects.requireNonNull(tables.get(tableId),
                    "demanded holds only served tables: applyDemanded, the only path that adds to it, skips the rest");
            // A PULL table is driven rather than subscribed (ADR-0035 §4): the framework materialises
            // it and diffs, so the plugin holds no timer, no prior state and no diff of its own.
            if (table.spec.feed().isPull()) {
                openMaterialisation(scope, table, dataSource);
                continue;
            }
            if (!subscribeCapable) {
                continue;   // the descriptor does not claim SUBSCRIBE; a push table cannot be opened
            }
            openSubscription(scope, table, dataSource);
        }
    }

    /**
     * Open a PUSH table's scope on the active instance: a bridge (behind the throttle, when one is
     * configured) handed to the plugin's scoped {@code subscribe}. A failed open fences what it built and
     * leaves the scope unopened, to be retried on the next reconcile. Caller holds the lock.
     */
    private void openSubscription(final TableScope scope, final Table table, final DataSourcePlugin dataSource) {
        final String tableId = scope.tableId();
        final SourceIngestBridge bridge = table.newBridge(leaseEpoch, byColumn(table.spec, scope.params()));
        // When throttling, the plugin feeds a throttle stage that forwards to the bridge; otherwise it
        // feeds the bridge directly. The drain must run before subscribe so updates arriving during
        // subscribe are handled; a failed open closes it (cancels the drain) below.
        final @Nullable ThrottlingListener throttleListener =
                throttle == null ? null : throttle.newListener(bridge);
        if (throttleListener != null) {
            throttleListener.start(scheduler);
        }
        final SubscriptionListener listener = onHostLoader(
                throttleListener != null ? throttleListener : bridge);
        try {
            // The SCOPED overload (ADR-0035 §2). For an unscoped table this carries empty params
            // and the SPI default delegates to the old signature, so a plugin nobody rebuilt sees
            // exactly what it saw before; for a scoped one this is the only call that tells the
            // source which data to load, and until it existed no plugin ever received params.
            final Subscription subscription = PluginCall.call(dataSource,
                    () -> dataSource.subscribe(table.spec,
                            new SubscriptionRequest(scope.params(), Optional.empty(),
                                    SubscriptionRequest.UNBOUNDED), listener));
            if (subscription == null) {
                // A misbehaving plugin: treat as a failed open rather than storing a null we'd later
                // NPE on. Fence the bridge in case the plugin captured it before returning null, so an
                // orphaned listener can't publish; the table stays unopened until the next reconcile.
                fenceOpen(bridge, throttleListener);
                LOG.log(Level.WARNING,
                        () -> "source " + sourceId + " subscribe returned null for table " + tableId);
                return;
            }
            open.put(scope, new OpenStream(bridge, throttleListener, subscription));
            materialised.add(scope);
        } catch (final Throwable t) {
            // Contain the plugin SPI call (Error included, per the SPI containment pattern). Fence the
            // bridge first: subscribe may have captured it as the listener before throwing, and it was
            // never stored in `open`, so this is the only chance to stop an orphan from publishing. The
            // table stays unopened and is re-tried on the next reconcile (a demand change or, more
            // usually, the supervisor restart that follows the unhealthy instance); other tables open.
            fenceOpen(bridge, throttleListener);
            LOG.log(Level.WARNING,
                    () -> "source " + sourceId + " failed to subscribe table " + tableId, t);
        }
    }

    /**
     * Drive a PULL table's scope: materialise it now, then on its declared cadence (ADR-0035 §4).
     *
     * <p>The plugin holds nothing — no subscription, no listener, no timer, no prior state. The
     * framework asks for a whole scope, diffs it against what it already holds, and emits ordinary
     * record/delete traffic through the same bridge a pushing source uses, so a client cannot tell
     * the two apart. That placement IS the decision: a source polling internally would re-implement
     * polling, backoff and diffing, and get them subtly different.
     *
     * <p>Registered in {@code open} like a subscription, because a released scope must fence, evict
     * and close on exactly the same path — the pull driver is a different way of filling a scope, not
     * a different lifecycle.
     */
    private void openMaterialisation(final TableScope scope, final Table table,
            final DataSourcePlugin dataSource) {
        final SourceIngestBridge bridge = table.newBridge(leaseEpoch, byColumn(table.spec, scope.params()));
        final Materialisation driver = new Materialisation(scope, table, dataSource, bridge);
        final Duration cadence = table.spec.feed().refresh();
        // Registered BEFORE the first refresh can run, because the entry is what says this scope is
        // ours (see `record`): the scheduler can fire `materialise` on another thread the moment it
        // is handed the task, and a first answer that arrived before this would be dropped as
        // belonging to a scope nobody holds. Empty and UNREAD are different answers to a reader —
        // empty means "not mine", UNREAD means "mine, and nothing has looked yet".
        //
        // SEEDED UNREAD, not COMPLETE (slice 5c-i). The paragraph below already refuses to assert
        // wholeness on no authority when re-opening; seeding COMPLETE on a FIRST open made exactly
        // that assertion, and it was invisible only because `{incomplete:false}` is suppressed
        // against the client's default. It stops being invisible twice over: a reader ABOVE this
        // scope aggregates it, and a first read that finds the scope whole is COMPLETE -> COMPLETE,
        // which is not a transition, so `record` wakes nobody and a client still holding a
        // truncation from before a release keeps holding it. From UNREAD that read IS a transition.
        //
        // KEEPS what is already known. A scope can be re-opened while it is still materialised — a
        // deactivate clears `open` without releasing anything, because eviction follows demand — and
        // its rows are still in the cache, so a claim that they are a truncated prefix is still true.
        // Seeding over it would tell every client the rows are whole on no authority at all.
        final AtomicBoolean created = new AtomicBoolean();
        scopeStates.compute(scope, (key, owned) -> {
            created.set(owned == null);
            return new Owned(driver, owned == null ? ScopeState.UNREAD : owned.state());
        });
        try {
            // On the SCHEDULER, never inline: `snapshot` is plugin code that reads a filesystem or a
            // socket, and this runs under the runtime monitor — holding it across a slow source would
            // stall every demand change for every table this source serves.
            final ScheduledHandle handle = cadence.isZero()
                    ? scheduler.schedule(driver::materialise, Duration.ZERO)
                    : scheduler.scheduleAtFixedRate(driver::materialise, Duration.ZERO, cadence);
            // The close callback cancels the handle AND answers anyone waiting on a read for this
            // scope. Every path that ends a materialisation goes through it — a demand release, a
            // deactivate before a restart, and the runtime's own close — so a waiter cannot be left
            // holding a pending button for a scope that no longer exists.
            open.put(scope, new OpenStream(bridge, null, () -> {
                handle.cancel();
                // FENCE first, then cancel the trailing handle. The other order leaves a window:
                // `cancelWaiters` is what sets `fenced`, so a concurrent `invalidated()` acquiring
                // readLock between the two calls still sees an unfenced scope and schedules a NEW
                // trailing read that nobody will cancel — exactly the task-outliving-its-scope this
                // cancel exists to prevent. Benign either way (the fenced check in `trailingRead`
                // swallows it), and free to get right.
                driver.cancelWaiters();
                driver.cancelTrailing();
            }, true));
            materialised.add(scope);
        } catch (final Throwable t) {
            // Undo only what this call created. A scope that was already materialised keeps its
            // state: the rows are still in the cache (eviction follows DEMAND, not this), so
            // deleting the only claim about them because a restart failed to schedule would leave
            // every client believing a truncated table is whole.
            if (created.get()) {
                scopeStates.remove(scope);
            }
            fenceOpen(bridge, null);
            LOG.log(Level.WARNING, () -> "source " + sourceId + " failed to start materialisation for "
                    + ScopeText.forLog(scope), t);
        }
    }

    /**
     * Tell the plugin a scope it was serving is no longer open (ADR-0035 slice 9).
     *
     * <p><strong>Scheduled, never inline.</strong> The caller holds this runtime's monitor, which is
     * exactly where {@code openMaterialisation} refuses to call plugin code — and the price of that is
     * a race the host cannot close: the supervisor can deactivate in the gap, so this can land during
     * or after the plugin's {@code stop()}. What it CAN do is carry the instance the scope was opened
     * on and check it is still the live one, so a REPLACED instance is never told about its
     * predecessor's scopes. The rest is the SPI's contract, where it says to be idempotent.
     *
     * <p>Contained, because a throw out of {@code removeIf}'s predicate would abort the reconcile
     * mid-iteration and leave demand unreconciled — the lesson {@code dispatchRead} already learned
     * about a scheduler that will not take a task.
     */
    private void signalRelease(final TableScope scope) {
        if (!signalsRelease) {
            return;
        }
        final Table table = tables.get(scope.tableId());
        if (table == null || !table.spec.feed().isPull()) {
            // PULL ONLY, and this guard is the rule rather than an optimisation. `open` holds both
            // kinds of entry, so without it a PUSH release calls the plugin's own Subscription.close()
            // AND this — telling a source twice about one release, which the SPI javadoc, plugin-spi.md
            // and the ADR all say does not happen. The close of the Subscription a push plugin returned
            // IS its release signal; this exists because the pull path has no such object.
            return;
        }
        final Plugin opened = active;
        if (!(opened instanceof final DataSourcePlugin dataSource)) {
            return;
        }
        try {
            scheduler.execute(() -> {
                // Identity, not equals: the question is whether THIS instance is still the active one, and
                // a plugin's own equals (which it may define) has no say in that.
                @SuppressWarnings("ReferenceEquality")
                final boolean replaced = currentPlugin().orElse(null) != opened;
                if (replaced) {
                    return;   // the instance was replaced; its successor never opened this scope
                }
                try {
                    PluginCall.run(dataSource, () -> dataSource.scopeReleased(table.spec, scope.params()));
                } catch (final Throwable t) {
                    LOG.log(Level.WARNING, () -> "source " + sourceId
                            + " scopeReleased threw for " + ScopeText.forLog(scope) + "; contained", t);
                }
            });
        } catch (final Throwable t) {
            LOG.log(Level.WARNING, () -> "source " + sourceId
                    + " could not schedule a release signal for " + ScopeText.forLog(scope), t);
        }
    }

    /**
     * One pull table scope, re-materialised on demand.
     *
     * <p>Its own object rather than a lambda because it carries the GENERATION: two refreshes can
     * overlap when a source is slow — a cadence tick landing on top of a navigation — and the later
     * answer must not lose to the earlier one arriving second. The generation is checked when the
     * result is APPLIED, not when it is requested, which is the only point at which the race is
     * decidable.
     */
    private final class Materialisation {

        private final TableScope scope;
        private final Table table;
        private final DataSourcePlugin plugin;
        private final SourceIngestBridge bridge;
        private final FieldMap byColumnScope;
        private final AtomicLong generation = new AtomicLong();
        /** Guards the per-scope read queue: at most one RUNNING, at most one QUEUED (slice 4d). */
        private final Object readLock = new Object();
        private boolean running;                                  // guarded by readLock
        private boolean fenced;                                   // guarded by readLock
        /** When a MANUAL read of this scope last started (nanoTime), or null. Guarded by readLock. */
        private @Nullable Long lastManualStart;
        /**
         * When an INVALIDATION-driven read of this scope last started (nanoTime), or null.
         *
         * <p>Its own field, and not a second argument to {@link #allowManualRead}, which is what the
         * shape of that method invites. The two floors must be independent in BOTH directions: sharing
         * a stamp would let a source's signal spend the USER's budget, so the next Refresh click comes
         * back {@code RATE_LIMITED} because something the user did not do happened — and would let a
         * click or a cadence tick spend the invalidation floor, making a burst's read count turn on an
         * unrelated timer. Guarded by readLock.
         */
        private @Nullable Long lastInvalidationStart;
        /** A trailing read owed to a burst, or null. Guarded by readLock. */
        private @Nullable ScheduledHandle trailing;
        private @Nullable CompletableFuture<RefreshOutcome> manual;   // the running read's waiter, if any
        private @Nullable CompletableFuture<RefreshOutcome> queued;   // the next read's waiters

        private Materialisation(final TableScope forScope, final Table served,
                final DataSourcePlugin dataSource, final SourceIngestBridge ingestBridge) {
            this.scope = forScope;
            this.table = served;
            this.plugin = dataSource;
            this.bridge = ingestBridge;
            this.byColumnScope = byColumn(served.spec, forScope.params());
        }

        /**
         * The cadence's read. SKIPS while another read is running for this scope.
         *
         * <p>At most one read runs per scope (slice 4d), and a tick is the one caller with nothing to
         * lose by standing down: its purpose is freshness, a read is already fetching it, and the
         * next tick comes anyway. A manual request cannot stand down the same way — someone is
         * waiting on an answer — so that one queues.
         */
        private void materialise() {
            synchronized (readLock) {
                if (running) {
                    return;
                }
                running = true;
            }
            finishRead(runRead());
        }

        /**
         * The source says this scope is stale — read it, debounced (ADR-0035 slice 9).
         *
         * <p>Leading edge plus one trailing read: an invalidation outside the floor reads now, and one
         * inside it schedules a single read for when the floor expires. So a burst inside one window is
         * two reads, and the second observes the LAST event — the one carrying the change. Dropping
         * instead of coalescing would discard exactly that one.
         *
         * <p>Both go through {@link #requestRead}, never {@link #materialise}: that one opens
         * {@code if (running) return;} and would silently drop the trailing read whenever a read is
         * still going at expiry — a slow source, which is the case this whole class carries a
         * generation for, and the case a fast test fixture never reaches.
         *
         * <p>The flag and the handle move under {@code readLock}, the monitor that also sets
         * {@code fenced}: a release landing between "decided to schedule" and "stored the handle" would
         * otherwise leave a task the close callback has already run past.
         */
        private boolean invalidated(final long floorNanos) {
            final long now = System.nanoTime();
            final boolean readNow;
            synchronized (readLock) {
                if (fenced) {
                    return false;   // the scope is gone; requestRead would answer CANCELLED anyway
                }
                // Read into a local, so the null test is one NullAway can carry into the arithmetic.
                final Long last = lastInvalidationStart;
                if (last != null && now - last < floorNanos) {
                    readNow = false;
                    if (trailing == null) {
                        final long delay = floorNanos - (now - last);
                        // Contained for the reason `dispatchRead` already learned: a scheduler that rejects
                        // must not leave the scope latched with a pending flag nothing will ever clear.
                        try {
                            trailing = scheduler.schedule(this::trailingRead, Duration.ofNanos(delay));
                        } catch (final Throwable t) {
                            LOG.log(Level.WARNING, () -> "source " + sourceId
                                    + " could not schedule a trailing read for " + ScopeText.forLog(scope), t);
                        }
                    }
                } else {
                    readNow = true;
                    lastInvalidationStart = now;
                }
            }
            if (readNow) {
                requestRead();
            }
            return true;
        }

        /** The trailing half of a debounced burst: stamp, clear the slot, and ask. */
        private void trailingRead() {
            synchronized (readLock) {
                trailing = null;
                if (fenced) {
                    return;
                }
                lastInvalidationStart = System.nanoTime();
            }
            requestRead();
        }

        /** Cancel a trailing read, if one is owed. Called from the close callback. */
        private void cancelTrailing() {
            final ScheduledHandle owed;
            synchronized (readLock) {
                owed = trailing;
                trailing = null;
            }
            if (owed != null) {
                owed.cancel();
            }
        }

        /**
         * A user asked. Answers when a read that STARTED after this call has been applied.
         *
         * <p>Never joins a RUNNING read: that read may have reached the source before the click, and
         * answering from it is a button that lies about what it did. It joins a QUEUED one, which has
         * not touched the source yet and will therefore start after this call too.
         */
        private CompletionStage<RefreshOutcome> requestRead() {
            final CompletableFuture<RefreshOutcome> waiter;
            synchronized (readLock) {
                if (fenced) {
                    // This materialisation is over — the scope was released, or the instance was
                    // stopped for a restart. Its plugin must not be called again, and the asker gets
                    // the answer that says so rather than a read against a dead instance.
                    return CompletableFuture.completedFuture(RefreshOutcome.CANCELLED);
                }
                if (queued != null) {
                    return queued;          // queued-not-started: it will start after this call too
                }
                if (running) {
                    queued = new CompletableFuture<>();
                    return queued;
                }
                running = true;
                waiter = new CompletableFuture<>();
                manual = waiter;
            }
            // On the source's scheduler, never here: `snapshot` is plugin code that reads a
            // filesystem or a socket, and the caller is a session thread answering a user.
            dispatchRead();
            return waiter;
        }

        /**
         * Hand the pending read to the scheduler, and ANSWER if it will not take it.
         *
         * <p>A scheduler that rejects (a source closing underneath) would otherwise throw out of the
         * caller with the queue already marked running: nobody is answered, and the scope never
         * takes another read. The failure has to leave the queue as it found it.
         */
        private void dispatchRead() {
            try {
                scheduler.execute(() -> finishRead(runRead()));
            } catch (final Throwable t) {
                LOG.log(Level.WARNING,
                        () -> "source " + sourceId + " could not schedule a read for " + ScopeText.forLog(scope), t);
                // Answered, but NOT fenced: a scheduler that would not take this task has not ended
                // the materialisation, and fencing here would kill a scope for one rejected dispatch.
                answerWaiters(RefreshOutcome.CANCELLED, false);
            }
        }

        /** One read, contained: the outcome is what to tell whoever is waiting. */
        private RefreshOutcome runRead() {
            synchronized (readLock) {
                if (fenced) {
                    // Fenced between the dispatch and the run. `finishRead` captures the next waiter
                    // and then hands the task to the scheduler, so a release landing in that gap
                    // would otherwise reach the plugin — a read against an instance the supervisor
                    // has stopped, for a scope nobody holds. The last thing before the plugin call
                    // is where this has to be checked, because it is the last thing that can be.
                    return RefreshOutcome.CANCELLED;
                }
            }
            try {
                return readAndApply(generation.incrementAndGet());
            } catch (final Throwable t) {
                LOG.log(Level.WARNING,
                        () -> "source " + sourceId + " refresh failed for " + ScopeText.forLog(scope), t);
                return RefreshOutcome.SOURCE_FAILED;
            }
        }

        /** Answer this read's waiter, then start the queued one if a user is waiting on it. */
        private void finishRead(final RefreshOutcome outcome) {
            final CompletableFuture<RefreshOutcome> answered;
            final CompletableFuture<RefreshOutcome> next;
            synchronized (readLock) {
                answered = manual;
                manual = queued;
                queued = null;
                next = manual;
                running = next != null;
            }
            if (answered != null) {
                answered.complete(outcome);
            }
            if (next != null) {
                // The queued read starts HERE — after the click that queued it, which is the whole
                // meaning of "refresh now". Dispatched rather than recursed: a held-down button
                // would otherwise walk the stack one frame per press.
                dispatchRead();
            }
        }

        /**
         * May a manual read of this scope start now? Stamps the attempt when it may.
         *
         * <p>Check and stamp in ONE critical section: two sessions asking at the same instant would
         * otherwise both read the old stamp, both pass, and spend two reads inside a window that
         * exists to allow one. And it lives HERE, with the scope's other state, so it is released
         * when the scope is — a floor kept in a map beside the host would retain an entry per scope
         * ever refreshed, which for a parameterised table is per value a user ever navigated to.
         */
        private boolean allowManualRead(final long floorNanos) {
            final long now = System.nanoTime();
            synchronized (readLock) {
                if (fenced) {
                    // A fenced scope has no read to protect, so the floor has nothing to say — and
                    // stamping here would make the NEXT ask inside the window `RATE_LIMITED`, which
                    // names the wrong reason for a scope that is restarting. Passed through to
                    // `requestRead`, which answers CANCELLED: the truthful one.
                    return true;
                }
                if (lastManualStart != null && now - lastManualStart < floorNanos) {
                    return false;
                }
                lastManualStart = now;
                return true;
            }
        }

        /** Tell everyone waiting that their read will never happen (release, restart, close). */
        private void cancelWaiters() {
            // FENCED: this materialisation is finished, and a new ask must not start a read on an
            // instance that is stopping. A deactivate before a restart leaves the scope's ENTRY in
            // place (its rows survive — eviction follows demand), so the entry alone cannot say
            // whether the plugin behind it is still alive.
            answerWaiters(RefreshOutcome.CANCELLED, true);
        }

        /** Answer everyone waiting, clear the queue, and optionally end this materialisation. */
        private void answerWaiters(final RefreshOutcome outcome, final boolean fence) {
            final CompletableFuture<RefreshOutcome> pendingManual;
            final CompletableFuture<RefreshOutcome> pendingQueued;
            synchronized (readLock) {
                fenced = fenced || fence;
                pendingManual = manual;
                pendingQueued = queued;
                manual = null;
                queued = null;
                running = false;
            }
            if (pendingManual != null) {
                pendingManual.complete(outcome);
            }
            if (pendingQueued != null) {
                pendingQueued.complete(outcome);
            }
        }

        /**
         * Record what this scope now holds and WAKE the reader if it moved — never tell it the value
         * (see {@link ScopeStateSink}).
         *
         * <p>One atomic step, for the reason slice 4b learned twice: read-then-write lets two
         * concurrent updates each see the other's value as the previous one, so a transition is lost
         * rather than coalesced and nothing is left to correct it.
         */
        private void record(final boolean truncated) {
            final ScopeState[] before = new ScopeState[1];
            // Two conditions, and both were found by review rather than by thinking.
            //
            // computeIfPresent, not compute: a scope RELEASED while its snapshot was still being read
            // must not be resurrected by the answer that lands afterwards — a scope nobody holds,
            // claiming a truncation, with no further refresh coming to correct it.
            //
            // ...and the OWNER check, because an entry is not proof: release-then-re-open leaves an
            // entry again, owned by a NEW materialisation, and the answer blocked across the release
            // would otherwise overwrite the fresh one with a claim about rows that are gone.
            final Owned after = scopeStates.computeIfPresent(scope, (key, owned) -> {
                if (owned.owner() != this) {
                    return owned;
                }
                before[0] = owned.state();
                return new Owned(this, ScopeState.of(truncated));
            });
            if (after != null && after.owner() == this && !after.state().equals(before[0])) {
                scopeStateSink.changed(scope);
            }
        }

        private RefreshOutcome readAndApply(final long mine) {
            final Map<RecordKey, FieldMap> fresh = new LinkedHashMap<>();
            final boolean truncated;
            // The loader stays installed across the whole block, not just the snapshot() call: the
            // result is the PLUGIN's object, so iterating its rows and closing it runs its code too.
            final Boolean read = PluginCall.call(plugin, () -> readSnapshotInto(fresh));
            if (read == null) {
                return RefreshOutcome.SOURCE_FAILED;
            }
            truncated = read;
            apply(mine, fresh, truncated);
            return RefreshOutcome.APPLIED;
        }

        /** Returns {@code truncated}, or {@code null} when the source failed (already logged). */
        private @Nullable Boolean readSnapshotInto(final Map<RecordKey, FieldMap> fresh) {
            try (SnapshotResult result = plugin.snapshot(table.spec,
                    new SnapshotRequest(scope.params(), Optional.empty(), SubscriptionRequest.UNBOUNDED))) {
                if (result == null) {
                    LOG.log(Level.WARNING,
                            () -> "source " + sourceId + " returned no snapshot for " + ScopeText.forLog(scope));
                    return null;
                }
                final Iterator<Map.Entry<RecordKey, FieldMap>> rows = result.rows();
                while (rows.hasNext()) {
                    final Map.Entry<RecordKey, FieldMap> row = rows.next();
                    fresh.put(row.getKey(), row.getValue());
                }
                return result.truncated();
            } catch (final Throwable t) {
                // Contained, like every plugin-SPI call here: a failed refresh leaves the previous
                // rows in place, which is what §4 means by a refresh that FAILED being the case
                // `STALE` was always for. Emitting deletes because a source threw would turn a
                // transient error into data loss.
                LOG.log(Level.WARNING,
                        () -> "source " + sourceId + " snapshot failed for " + ScopeText.forLog(scope), t);
                return null;
            }
        }

        private void apply(final long mine, final Map<RecordKey, FieldMap> fresh,
                final boolean truncated) {
            // A result from an OLDER generation is discarded. Two refreshes overlap whenever a source
            // is slower than its cadence, and applying the earlier answer last would leave the table
            // showing a state the source has already moved past — with nothing to correct it until
            // the next tick.
            if (mine != generation.get()) {
                LOG.log(Level.DEBUG, () -> "discarding a superseded snapshot for " + ScopeText.forLog(scope));
                return;
            }
            // Only the winning generation's truncation counts. A superseded answer returned above,
            // so `incomplete` describes the rows that are actually held rather than the last reply
            // that happened to arrive.
            record(truncated);
            final SnapshotDiff.Delta delta =
                    SnapshotDiff.between(table.cache.scopedRows(byColumnScope), fresh, truncated);
            for (final Map.Entry<RecordKey, FieldMap> upsert : delta.upserts().entrySet()) {
                bridge.onRecord(upsert.getKey(), upsert.getValue());
            }
            for (final RecordKey key : delta.deletes()) {
                bridge.onDelete(key);
            }
        }
    }

    /**
     * Drop a released scope's rows from its table's shared cache. Caller holds the lock.
     *
     * <p>Scopes of one table are disjoint — §3 requires every param to be a KEY column, so a row
     * belongs to exactly one scope — which is what makes this safe to do without consulting the other
     * open scopes: if this scope is no longer demanded, nothing else holds its rows. An unscoped
     * release evicts nothing, because "the whole table" is not a scope that can be released while the
     * table itself still exists.
     */
    private void evictScope(final TableScope scope) {
        if (scope.isUnscoped()) {
            return;
        }
        final Table table = tables.get(scope.tableId());
        if (table == null) {
            return;
        }
        // The scopes of this table still demanded AFTER the release — `demanded` has already been
        // replaced with the new full set by the time reconcile runs, so this is exactly what remains.
        final List<FieldMap> retained = new ArrayList<>();
        for (final TableScope other : demanded) {
            if (other.tableId().equals(scope.tableId())) {
                retained.add(byColumn(table.spec, other.params()));
            }
        }
        // Serialized on the table's write lock, the same one every bridge emit takes — and the lock
        // inside which a bridge's `detached` check happens. Without it, an emit already holding the
        // lock when the stream was fenced completes AFTER this eviction and re-lands a row for a scope
        // nobody demands: an orphan nothing would ever evict again, because eviction only runs on
        // release and the release has already happened. Taking the lock makes the two orders the only
        // two possible ones, and both are correct — write-then-evict, or detached-so-dropped.
        final int evicted;
        synchronized (table.writeLock) {
            evicted = table.cache.evictScope(byColumn(table.spec, scope.params()), retained);
        }
        if (evicted > 0) {
            LOG.log(Level.DEBUG, () -> "source " + sourceId + " evicted " + evicted
                    + " row(s) for released scope " + ScopeText.forLog(scope));
        }
    }

    /**
     * Re-key a scope from param IDS to row COLUMNS.
     *
     * <p>A value travels by param id — that is what a demand scope names, what `SubscriptionRequest`
     * carries and what a plugin's `supportedParams` declares. A ROW carries it in a column, which
     * metadata lets differ from the id. Everything that examines rows — the attribution guard, the
     * scoped snapshot, the eviction predicate — must therefore ask by column, and this is the one
     * place that knows both names. A param the table does not declare is passed through unchanged
     * rather than dropped: it cannot match a row either way, and silently discarding it would turn a
     * caller's mistake into an unexplained empty result.
     */
    private static FieldMap byColumn(final TableSpec spec, final FieldMap params) {
        if (params.size() == 0 || spec.params().isEmpty()) {
            return params;
        }
        final FieldMap.Builder out = FieldMap.builder();
        for (final String name : params.columns()) {
            String column = name;
            for (final TableSpec.Param param : spec.params()) {
                if (param.id().equals(name)) {
                    column = param.column();
                    break;
                }
            }
            out.put(column, Objects.requireNonNull(params.get(name),
                    "a FieldMap holds no null values, and name is one of its columns"));
        }
        return out.build();
    }

    /**
     * Fence and forget every open stream; close the ones the HOST owns.
     *
     * <p>A subscription is the plugin instance's, and its `stop()` closes it — fencing is all this
     * needs. A pull table's scheduled refresh is not: the plugin holds nothing and cannot cancel a
     * timer it never knew about, so dropping the entry without cancelling leaves it calling
     * `snapshot` on a stopped instance, and every restart adds another.
     */
    private void fenceAndDrop() {
        for (final OpenStream stream : open.values()) {
            stream.fence();
            if (stream.hostOwned) {
                stream.close();
            }
        }
        open.clear();
    }

    /** Fence a never-stored bridge + its throttle stage after a failed/null subscribe (no subscription to close). */
    private static void fenceOpen(final SourceIngestBridge bridge,
            final @Nullable ThrottlingListener throttleListener) {
        bridge.detach();
        if (throttleListener != null) {
            throttleListener.close();
        }
    }

    /** An open subscription, its per-activation bridge, and the optional throttle stage feeding the bridge. */
    private final class OpenStream {

        private final SourceIngestBridge bridge;
        private final @Nullable ThrottlingListener throttleListener;   // null when the source is unthrottled
        private final Subscription subscription;
        /**
         * Whether the handle is the HOST's rather than the plugin instance's.
         *
         * <p>A subscription belongs to the plugin instance, so a stopping instance closes it and this
         * class only has to fence. A pull table's scheduled refresh is ours: the plugin holds nothing
         * and its `stop()` cannot cancel a timer it never knew about — so dropping the entry without
         * cancelling would leave it calling `snapshot` on a stopped instance, forever, once per
         * restart.
         */
        private final boolean hostOwned;

        private OpenStream(final SourceIngestBridge ingestBridge, final @Nullable ThrottlingListener throttleStage,
                final Subscription sub) {
            this(ingestBridge, throttleStage, sub, false);
        }

        private OpenStream(final SourceIngestBridge ingestBridge, final @Nullable ThrottlingListener throttleStage,
                final Subscription sub, final boolean ownedByHost) {
            this.bridge = ingestBridge;
            this.throttleListener = throttleStage;
            this.subscription = sub;
            this.hostOwned = ownedByHost;
        }

        /** Fence the bridge and stop the throttle drain, without closing the subscription (instance owns that). */
        void fence() {
            bridge.detach();
            if (throttleListener != null) {
                throttleListener.close();
            }
        }

        /**
         * Close the plugin's subscription. Fence FIRST — this is the last step of a release.
         *
         * <p>Under the plugin's loader like every other crossing (#221): the {@code Subscription} is the
         * PLUGIN's object, and for the Kafka source this closes the very consumer whose construction was
         * the reported defect. Found by the design gate, which was right that the first implementation
         * wrapped the returned {@code SnapshotResult} and missed the returned {@code Subscription}.
         */
        void close() {
            try (PluginCall.Scope scope = PluginCall.scope(subscription.getClass().getClassLoader())) {
                subscription.close();
            } catch (final Throwable t) {
                LOG.log(Level.WARNING,
                        () -> "source " + sourceId + " failed to close subscription for " + bridge.tableId(), t);
            }
        }
    }

    /**
     * The listener the plugin is handed, restored to the HOST's class loader for each delivery (#221).
     *
     * <p>The INBOUND half of the guarantee, and the half that keeps this change additive. A plugin's
     * poll thread carries the plugin's loader — it inherited it from the wrapped {@code subscribe} that
     * submitted it — so without this every {@code onRecord} and everything behind it (ingest,
     * conflation, transport, view engine, and in the monolith Spring and Jackson) would run under the
     * plugin's loader, where today it runs under the host's. That is a behavioural change on the
     * highest-frequency path in the system, and the design gate was right that shipping it undocumented
     * is worse than the cost of preventing it: two thread-field writes per delivery.
     */
    static SubscriptionListener onHostLoader(final SubscriptionListener delegate) {
        return new SubscriptionListener() {
            @Override
            public void onRecord(final RecordKey key, final FieldMap fields) {
                try (PluginCall.Scope host = PluginCall.hostScope()) {
                    delegate.onRecord(key, fields);
                }
            }

            @Override
            public void onPatch(final RecordKey key, final FieldMap changed) {
                try (PluginCall.Scope host = PluginCall.hostScope()) {
                    delegate.onPatch(key, changed);
                }
            }

            @Override
            public void onDelete(final RecordKey key) {
                try (PluginCall.Scope host = PluginCall.hostScope()) {
                    delegate.onDelete(key);
                }
            }

            @Override
            public void onClear() {
                try (PluginCall.Scope host = PluginCall.hostScope()) {
                    delegate.onClear();
                }
            }
        };
    }

    /** Per-table ingest fixtures: the spec, its last-value cache, the shared bus publisher, and providers. */
    private static final class Table {

        private final TableSpec spec;
        private final LastValueCache cache;
        private final RecordPublisher publisher;
        private final Transport transport;
        // Shared by every per-activation bridge of this table so cache writes are serialized table-wide
        // and a fenced bridge can never write concurrently with the fresh instance's bridge.
        private final Object writeLock = new Object();
        private @Nullable SnapshotServer snapshotServer;   // null while no provider is registered

        private Table(final TableSpec tableSpec, final LastValueCache lastValueCache,
                final RecordPublisher recordPublisher, final Transport bus) {
            this.spec = tableSpec;
            this.cache = lastValueCache;
            this.publisher = recordPublisher;
            this.transport = bus;
        }

        SourceIngestBridge newBridge(final long leaseEpoch, final FieldMap openedFor) {
            return new SourceIngestBridge(spec.tableId(), cache, publisher, writeLock, leaseEpoch,
                    spec.params().stream().map(TableSpec.Param::column).toList(), openedFor);
        }

        void registerSnapshotProvider(final long tenureLeaseEpoch) {
            // The request's scope is honoured, not ignored: all scopes of this table share `cache`,
            // so serving `cache.rows(tableId)` would hand a caller rows from scopes it never asked
            // for. An unscoped request still means the whole table.
            snapshotServer = transport.snapshotServer(spec.tableId(), tenureLeaseEpoch,
                    request -> cache.rows(spec.tableId(), byColumn(spec, request.params())));
        }

        void deregisterSnapshotProvider() {
            if (snapshotServer != null) {
                snapshotServer.close();
                snapshotServer = null;
            }
        }

        void closePublisher() {
            try {
                publisher.close();
            } catch (final Throwable t) {
                LOG.log(Level.WARNING, () -> "failed to close record publisher for table " + spec.tableId(), t);
            }
        }
    }
}
