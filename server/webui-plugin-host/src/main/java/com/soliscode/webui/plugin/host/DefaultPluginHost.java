/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.Plugin;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.SubscriptionRequest;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.MapConfig;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.plugin.host.call.PluginCall;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginDiscovery;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.InstanceListener;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SourceSupervisor;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.plugin.host.supervise.SupervisionState;
import com.soliscode.webui.transport.spi.DemandView;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.SourceLease;
import com.soliscode.webui.transport.spi.TableScope;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;

/**
 * Default {@link PluginHost}: wires discovery + supervision + ingest over a {@link Transport}.
 * {@code loadPlugins} builds the registry; {@code startSource} resolves the plugin, builds its
 * {@link PluginContext} on a <em>source-scoped</em> scheduler, stands up a {@link SourceRuntime} (the
 * per-table caches, ingest bridges, and snapshot providers), and hands a fresh-instance factory
 * (discovered::newInstance) to a {@link SourceSupervisor} that runs and watches it — publishing each
 * table-status transition onto the bus and, via the runtime as its {@link InstanceListener}, re-opening
 * ingest subscriptions on every restart. Subscriptions open lazily on bus demand, never at start: a
 * {@link DemandRouter} on a host-level scheduler polls the transport's {@code DemandView} and fans demand
 * changes out to the sources, and a newly-started source catches up to current demand before its instance
 * activates. {@link SourceHandle#demand} remains for direct/explicit routing.
 *
 * <p>Each source gets its own {@link VirtualThreadScheduler} (plugin tasks + that source's supervision),
 * closed when the source stops — so a misbehaving plugin starves only its own source, never another's
 * (plugin-host.md §Supervision). Thread-safe: sources are tracked atomically, one entry per
 * {@code sourceId}.
 */
public final class DefaultPluginHost implements PluginHost, AutoCloseable {

    /** How often the host re-reads bus demand to (un)open subscriptions (plugin-host.md §Source instantiation). */
    static final Duration DEFAULT_DEMAND_POLL_INTERVAL = Duration.ofSeconds(1);

    private static final System.Logger LOG = System.getLogger(DefaultPluginHost.class.getName());

    /** Per-source reconcile-action deadline: a hung start/patch/stop is abandoned so peers aren't blocked. */
    private static final Duration RECONCILE_ACTION_TIMEOUT = Duration.ofSeconds(30);

    /**
     * How long a SUBSCRIBE may wait for every source it asks about a scope (ADR-0035 slice 8).
     *
     * <p>Its own number, not {@link #RECONCILE_ACTION_TIMEOUT}: 30 seconds is a budget for a rare,
     * host-driven reconcile, and this runs on a client's SUBSCRIBE. One second because the hang it
     * exists for is a {@code toRealPath} on an unresponsive mount, and because the caller holds a
     * per-session lock already held across a synchronous socket write — a ceiling smaller than what
     * that lock already tolerates is the bar this has to clear.
     */
    private static final Duration SCOPE_REFUSAL_TIMEOUT = Duration.ofSeconds(1);

    /** The most of a plugin's refusal reason that may reach a frame (ADR-0035 slice 8). */
    private static final int MAX_REFUSAL_CHARS = 256;

    /**
     * How many scope-refusal asks may be outstanding across the whole host.
     *
     * <p>Not a concurrency tuning knob — a leak bound. The hang the deadline exists for is a
     * filesystem call an interrupt does not unblock, so an abandoned ask outlives its cancel and holds
     * a thread and a descriptor until the mount answers. Without a ceiling, S sessions subscribing
     * against a wedged mount for H seconds leak S×H of each, and bounding CONCURRENCY would not have
     * bounded that. A permit is therefore held for the life of the TASK rather than of the wait.
     *
     * <p>Exhaustion needs no ruling of its own: not asking is one of the ways of getting no answer,
     * and every one of those already serves the subscription.
     */
    private static final int MAX_CONCURRENT_REFUSAL_ASKS = 64;

    /**
     * The floor between two source-signalled reads of ONE scope (ADR-0035 slice 9).
     *
     * <p>Separate from {@link #manualRefreshFloor}, and shorter, because the two answer different
     * questions: that one stops a user hammering a button, and a source reporting a real change should
     * not be made to wait as long as a user is. 250ms is safe at both ends — the client's conflation
     * flush runs at 10Hz healthy and degrades to 5Hz and 2Hz, so four reads a second per scope can
     * never outrun the frame a client actually receives; and a slow source self-limits regardless,
     * since a materialisation runs at most one read with at most one queued.
     */
    private static final Duration INVALIDATION_FLOOR = Duration.ofMillis(250);


    /** Distinguishes co-located host instances (one JVM) as adapter-group members contending for leases. */
    private static final AtomicLong MEMBER_SEQ = new AtomicLong();

    /**
     * Process-unique member-id component (issue #44). The Kafka lease keys the holder by {@code memberId}, so
     * it MUST be unique across adapter processes — a JVM-local sequence alone would make the first host in
     * every process {@code host-1} and let two adapters both believe they hold a singleton's lease. Defaults
     * to a per-process random UUID (always unique, and stable for this process's lifetime — all a lease
     * needs); an operator may pin a human-readable id via {@code -Dwebui.adapter.instance-id=…}, which then
     * must be unique per concurrently-running process (a reused id reintroduces the collision).
     */
    private static final String INSTANCE_ID = resolveInstanceId();

    /** This host's adapter-group member id: {@code host-<process-unique>-<co-located seq>}. */
    private final String memberId = "host-" + INSTANCE_ID + "-" + MEMBER_SEQ.incrementAndGet();

    private final Transport transport;
    private final Clock clock;
    private final Supplier<RestartPolicy> restartPolicyFactory;
    private final SupervisionConfig supervisionConfig;
    private final Duration demandPollInterval;
    private final Map<String, SourceController> sources = new ConcurrentHashMap<>();
    /** Where scope-state changes are announced; replaced by the tier that renders them. */
    private volatile ScopeStateSink scopeStateSink = scope -> { };
    /**
     * The minimum interval between MANUAL reads of one scope (slice 4d).
     *
     * <p>The memory of when each scope was last read lives with the SCOPE (in its materialisation),
     * not here: a map keyed by scope would keep an entry for every value a user ever navigated to,
     * and would have to be checked and stamped in two steps — which two sessions asking at once
     * would both pass.
     */
    private volatile Duration manualRefreshFloor = Duration.ofSeconds(1);
    private final Map<String, RecordPublisher> statusPublishers = new ConcurrentHashMap<>();
    // Serializes reconciles against each other so two rapid metadata activations can't race a source's
    // stop→start (e.g. re-acquiring a singleton lease while the prior close is still releasing it).
    private final ReentrantLock reconcileLock = new ReentrantLock();
    // Per-source reconcile-action deadline (defaults to RECONCILE_ACTION_TIMEOUT); a test seam shortens it.
    private volatile Duration reconcileActionTimeout = RECONCILE_ACTION_TIMEOUT;
    // The SUBSCRIBE-path scope-refusal deadline (defaults to SCOPE_REFUSAL_TIMEOUT); shortened by tests.
    private volatile Duration scopeRefusalTimeout = SCOPE_REFUSAL_TIMEOUT;
    private volatile Duration invalidationFloor = INVALIDATION_FLOOR;
    // Source-signalled reads that were served, for the aggregate nothing else bounds. An AtomicLong a
    // Micrometer binding reads once observability lands, exactly as ThrottleMetrics' are — which is to
    // say no operator can see it yet, and saying so beats implying otherwise.
    private final AtomicLong invalidations = new AtomicLong();
    // Scopes re-read because a command's `refreshes` named their table (#316). Kept apart from
    // `invalidations`, which stays "source-signalled".
    private final AtomicLong commandRefreshes = new AtomicLong();
    // Runs scope-refusal asks OFF the caller's thread so a deadline can fire on them. Shared rather
    // than per-call (unlike runActions', which serves a rare host-driven event): this one is
    // client-reachable, so an executor per SUBSCRIBE would be a per-request cost for what is usually
    // no asks at all. Virtual threads, one per ask, bounded by the permits below.
    private final ExecutorService scopeRefusalExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore refusalPermits = new Semaphore(MAX_CONCURRENT_REFUSAL_ASKS);

    // Plugin-raised notifications (PluginContext.raiseNotification): rate-capped + coalesced, then handed
    // to the sink the deployment sets (the monolith → NotificationService; the bus when distributed). The
    // sink is swappable at runtime; the pipeline (and its trailing-flush thread) is created lazily on the
    // first raise so a host that never runs a notifying source stays side-effect-free.
    private volatile PluginNotifications.Sink notificationSink = notification -> { };
    private final Object notificationLock = new Object();
    private volatile @Nullable PluginNotifications pluginNotifications;

    // Lazily created on the first startSource so construction is side-effect-free (no idle threads for a
    // host that never runs a source); both are closed by close(). Guarded by demandLock.
    private final Object demandLock = new Object();
    private @Nullable VirtualThreadScheduler hostScheduler;
    private @Nullable DemandRouter demandRouter;
    private boolean closed;

    private volatile PluginRegistry registry = PluginRegistry.of(List.of());

    /**
     * A host with an empty registry and the default 1 s demand poll. Construction starts no thread; the
     * demand loop starts with the first source.
     *
     * @param bus           the transport the sources publish to and read demand from; the caller owns it
     * @param wallClock     the clock the restart budgets and inbound throttles read
     * @param policyFactory makes a fresh restart policy for each started source
     * @param config        each supervisor's timing, the {@code health()} poll cadence
     */
    public DefaultPluginHost(final Transport bus, final Clock wallClock,
            final Supplier<RestartPolicy> policyFactory, final SupervisionConfig config) {
        this(bus, wallClock, policyFactory, config, DEFAULT_DEMAND_POLL_INTERVAL);
    }

    /**
     * A host with an empty registry. Construction starts no thread; the demand loop starts with the
     * first source.
     *
     * @param bus           the transport the sources publish to and read demand from; the caller owns it
     * @param wallClock     the clock the restart budgets and inbound throttles read
     * @param policyFactory makes a fresh restart policy for each started source
     * @param config        each supervisor's timing, the {@code health()} poll cadence
     * @param demandPoll    how often the demand loop re-reads bus demand (and a singleton heartbeats)
     * @throws IllegalArgumentException when {@code demandPoll} is zero or negative
     */
    public DefaultPluginHost(final Transport bus, final Clock wallClock,
            final Supplier<RestartPolicy> policyFactory, final SupervisionConfig config,
            final Duration demandPoll) {
        this.transport = Objects.requireNonNull(bus, "bus");
        this.clock = Objects.requireNonNull(wallClock, "wallClock");
        this.restartPolicyFactory = Objects.requireNonNull(policyFactory, "policyFactory");
        this.supervisionConfig = Objects.requireNonNull(config, "config");
        this.demandPollInterval = Objects.requireNonNull(demandPoll, "demandPoll");
        if (demandPoll.isNegative() || demandPoll.isZero()) {
            throw new IllegalArgumentException("demandPoll must be positive: " + demandPoll);
        }
    }

    /** Seam for embedding/tests: start with a known registry rather than discovering from a directory. */
    DefaultPluginHost(final PluginRegistry preloaded, final Transport bus, final Clock wallClock,
            final Supplier<RestartPolicy> policyFactory, final SupervisionConfig config) {
        this(preloaded, bus, wallClock, policyFactory, config, DEFAULT_DEMAND_POLL_INTERVAL);
    }

    /** Test seam with an injectable demand-poll interval (a short one keeps demand-routing tests fast). */
    DefaultPluginHost(final PluginRegistry preloaded, final Transport bus, final Clock wallClock,
            final Supplier<RestartPolicy> policyFactory, final SupervisionConfig config,
            final Duration demandPoll) {
        this(bus, wallClock, policyFactory, config, demandPoll);
        this.registry = Objects.requireNonNull(preloaded, "preloaded");
    }

    /**
     * Production defaults: system clock, default restart policy, 10 s health polling, 1 s demand poll.
     *
     * @param bus the transport the sources publish to and read demand from; the caller owns it
     * @return a host with an empty registry, to be filled by {@link #loadPlugins}
     */
    public static DefaultPluginHost create(final Transport bus) {
        return new DefaultPluginHost(bus, Clock.systemUTC(), RestartPolicy::defaults,
                SupervisionConfig.defaults(), DEFAULT_DEMAND_POLL_INTERVAL);
    }

    /**
     * Production defaults over a pre-built registry — for an embedder that bundles its plugins on the
     * classpath (e.g. the monolith) rather than discovering jars from a directory.
     *
     * @param bus      the transport the sources publish to and read demand from; the caller owns it
     * @param registry the plugins this host can run
     * @return a host over {@code registry}
     */
    public static DefaultPluginHost create(final Transport bus, final PluginRegistry registry) {
        return new DefaultPluginHost(registry, bus, Clock.systemUTC(), RestartPolicy::defaults,
                SupervisionConfig.defaults(), DEFAULT_DEMAND_POLL_INTERVAL);
    }

    private static String resolveInstanceId() {
        final String configured = System.getProperty("webui.adapter.instance-id");
        return configured != null && !configured.isBlank()
                ? configured.trim()
                : UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /**
     * Discover plugins under {@code pluginDir} and adopt them as the active registry. INTERIM: the prior
     * registry's classloaders are not yet closed on replacement, and {@link #close()} does not unload
     * plugins — registry/loader unload (and reload while sources are live) lands with the host-lifecycle
     * slice. Today this is a one-shot load at startup.
     */
    @Override
    public void loadPlugins(final Path pluginDir) {
        this.registry = PluginDiscovery.discover(pluginDir);
    }

    @Override
    public boolean hasPlugin(final String pluginId) {
        return registry.contains(pluginId);
    }

    @Override
    public SourceHandle startSource(final SourceDefinition definition) {
        // Public entry: serialize against reconcile (and other direct start/stops) so a direct start can't
        // interleave a reconcile plan and leave the host out of step with desired state.
        reconcileLock.lock();
        try {
            return startSourceLocked(definition);
        } finally {
            reconcileLock.unlock();
        }
    }

    /**
     * Start a source with the reconcile lock already held — the shared body for the public {@link
     * #startSource} wrapper and reconcile's own actions (which run under the lock the reconcile holds).
     */
    private SourceHandle startSourceLocked(final SourceDefinition definition) {
        final DiscoveredPlugin discovered = registry.find(definition.pluginId())
                .orElseThrow(() -> new IllegalArgumentException("no plugin '" + definition.pluginId()
                        + "' for source " + definition.sourceId()));
        if (!definition.tables().isEmpty() && !discovered.servesData()) {
            // A "source" is really a CONFIGURED PLUGIN INSTANCE: since ADR-0029 §8 an action-only plugin
            // is configured the same way, because that is where a plugin gets its lifecycle, its config
            // and its id — the thing a command's `source` names. So serving no data is legal; serving no
            // data while declaring TABLES is the operator mistake, and it is caught here, before a lease
            // is contended for and a scheduler allocated, rather than inside the supervisor's first
            // restart where it would look like a plugin fault.
            throw new IllegalArgumentException("plugin '" + definition.pluginId()
                    + "' does not implement DataSourcePlugin, so source " + definition.sourceId()
                    + " cannot declare tables");
        }
        refuseUnservableParams(definition, discovered);
        refuseScopelessTransport(definition);
        final boolean subscribeCapable = discovered.descriptor().supports(Capability.SUBSCRIBE);
        // Contend for the lease FIRST for a singleton source: this fails fast on a transport without group
        // leadership (e.g. Kafka today) before any scheduler/runtime is allocated, so nothing leaks.
        final @Nullable SourceLease lease = definition.singleton()
                ? transport.leaseManager().lease(definition.sourceId(), memberId) : null;
        final VirtualThreadScheduler sourceScheduler = new VirtualThreadScheduler();
        final SourceController controller;
        SourceRuntime runtime = null;
        try {
            // Concrete SimplePluginContext (not just PluginContext): the host updates its config on a
            // hot-patch so a later supervisor restart re-inits the plugin from the patched config (O7).
            final SimplePluginContext context = new SimplePluginContext(definition.sourceId(),
                    definition.config(), sourceScheduler,
                    // Both of these are host code a PLUGIN calls, so both return to the host's loader
                    // (#221). `invalidate` closes its own edge internally.
                    (source, spec) -> {
                        try (PluginCall.Scope hostLoader = PluginCall.hostScope()) {
                            notifications().raise(source, spec);
                        }
                    },
                    this::invalidate);
            // The source's own scheduler also drives the inbound-throttle drain (per-source, isolated).
            runtime = SourceRuntime.create(transport, definition, subscribeCapable, clock, sourceScheduler);
            // Decided from the plugin CLASS once, here, and handed to the runtime — whose release
            // branch is the consumer. A default `scopeReleased` would otherwise cost a scheduled task
            // on every pull-scope release of every bundled source, to reach a method that returns.
            runtime.signalsRelease(overridesScopeReleased(discovered));
            // Indirect through the FIELD, not the value: the sink is wired by the tier that renders
            // the state, which may be set before or after a source starts (as the notification sink
            // is). Capturing it here would make the order load-bearing.
            runtime.scopeStateSink(scope -> scopeStateSink.changed(scope));
            final SourceSupervisor supervisor = new SourceSupervisor(discovered::newInstance, context,
                    definition.tables(), sourceScheduler, clock, restartPolicyFactory.get(), this::publishStatus,
                    runtime, supervisionConfig);
            controller = new SourceController(definition, context, supervisor, runtime, sourceScheduler,
                    definition.tables().stream().map(t -> t.tableId()).toList(), lease,
                    overridesRefuseScope(discovered));
        } catch (final RuntimeException e) {
            // Setup failed before registration: close whatever was built so the scheduler, lease, and
            // runtime publishers don't leak.
            if (runtime != null) {
                runtime.close();
            }
            sourceScheduler.close();
            if (lease != null) {
                lease.close();
            }
            throw e;
        }
        if (sources.putIfAbsent(definition.sourceId(), controller) != null) {
            // Duplicate id: nothing was started, but create() already built per-table publishers — close
            // the runtime (with the scheduler + lease) so they don't leak. (start() never ran.)
            controller.closeBeforeBegin();
            throw new IllegalStateException("source already started: " + definition.sourceId());
        }
        try {
            // ensureDemandRouter is inside the try so a closed-host race (it throws) rolls the entry back.
            final DemandRouter router = ensureDemandRouter();
            // Non-singleton: activate now. Singleton: stand by until the lease is acquired on a heartbeat.
            controller.begin(router);
        } catch (final RuntimeException e) {
            // Roll back a failed start so the id is free to retry and nothing is leaked.
            sources.remove(definition.sourceId(), controller);
            controller.close();
            throw e;
        }
        return new Handle(controller);
    }

    @Override
    public void stopSource(final String sourceId) {
        reconcileLock.lock();
        try {
            stopSourceLocked(sourceId);
        } finally {
            reconcileLock.unlock();
        }
    }

    /** Stop a source with the reconcile lock already held (public wrapper + reconcile actions). */
    private void stopSourceLocked(final String sourceId) {
        final SourceController controller = sources.remove(sourceId);
        if (controller == null) {
            throw new IllegalArgumentException("no such source: " + sourceId);
        }
        // Fence BEFORE close() (which may block on the controller lock while a singleton's heartbeat is mid
        // activation): mark abandoned so an in-flight start returning during the stop does not enter service.
        controller.abandon();
        controller.close();
    }

    @Override
    public ReconcileResult reconcile(final Collection<SourceDefinition> desired) {
        // One reconcile at a time (a source's stop→start must not interleave with another reconcile's).
        reconcileLock.lock();
        try {
            final Map<String, SourceDefinition> want = new LinkedHashMap<>();
            for (final SourceDefinition def : desired) {
                if (want.putIfAbsent(def.sourceId(), def) != null) {
                    throw new IllegalArgumentException("duplicate source id in desired set: " + def.sourceId());
                }
            }
            final Map<String, SourceDefinition> have = new LinkedHashMap<>();
            for (final Map.Entry<String, SourceController> entry : sources.entrySet()) {
                have.put(entry.getKey(), entry.getValue().definition());
            }
            final List<Action> actions = new ArrayList<>();
            for (final String id : have.keySet()) {
                if (!want.containsKey(id)) {
                    actions.add(new Action(id, Kind.STOPPED, new AtomicBoolean(), () -> stopSourceLocked(id)));
                }
            }
            for (final Map.Entry<String, SourceDefinition> entry : want.entrySet()) {
                final String id = entry.getKey();
                final SourceDefinition target = entry.getValue();
                final SourceDefinition current = have.get(id);
                if (current == null) {
                    actions.add(new Action(id, Kind.STARTED, new AtomicBoolean(),
                            () -> startSourceLocked(target)));
                } else if (sameSource(current, target)) {
                    // no semantic change (table order is not semantic): no action
                } else if (isPatchOnly(current, target)) {
                    actions.add(new Action(id, Kind.PATCHED, new AtomicBoolean(),
                            () -> reconfigureSource(id, target.config())));
                } else {
                    final AtomicBoolean cancelled = new AtomicBoolean();
                    actions.add(new Action(id, Kind.RESTARTED, cancelled, () -> {
                        stopSourceLocked(id);
                        if (cancelled.get()) {
                            // The reconcile abandoned this restart while the stop was in flight (a hung
                            // close that has now returned) — do NOT start: a newer reconcile may have won,
                            // and starting here would revive stale metadata outside the reconcile lock.
                            return;
                        }
                        startSourceLocked(target);
                    }));
                }
            }
            return runActions(actions);
        } finally {
            reconcileLock.unlock();
        }
    }

    /** Apply the per-source config to the running source's live instance + its context (O7 hot-patch). */
    private void reconfigureSource(final String sourceId, final Map<String, String> config) {
        final SourceController controller = sources.get(sourceId);
        if (controller == null) {
            throw new IllegalArgumentException("no such source: " + sourceId);
        }
        controller.reconfigure(config);
    }

    /**
     * True when two definitions describe the same running source with no semantic change — a reconcile
     * no-op. Table order is not semantic (compared as a set), so a pure metadata reordering neither
     * restarts nor spuriously patches the source.
     */
    private static boolean sameSource(final SourceDefinition current, final SourceDefinition target) {
        return current.pluginId().equals(target.pluginId())
                && current.singleton() == target.singleton()
                && Objects.equals(current.throttle(), target.throttle())
                && current.config().equals(target.config())
                && tablesEqual(current.tables(), target.tables());
    }

    /**
     * A change is a live hot-patch (not a restart) only when nothing but config changed and every changed
     * key is declared patchable by the plugin. A plugin/tables/throttle/singleton change, or a change to a
     * non-patchable key (or a plugin that declares none), restarts the source.
     */
    private boolean isPatchOnly(final SourceDefinition current, final SourceDefinition target) {
        if (!current.pluginId().equals(target.pluginId())
                || current.singleton() != target.singleton()
                || !Objects.equals(current.throttle(), target.throttle())
                || !tablesEqual(current.tables(), target.tables())) {
            return false;
        }
        final Set<String> patchable = registry.find(target.pluginId())
                .map(plugin -> plugin.descriptor().patchableConfigKeys()).orElse(Set.of());
        if (patchable.isEmpty()) {
            return false;
        }
        return changedConfigKeys(current.config(), target.config()).stream().allMatch(patchable::contains);
    }

    /** Run each source's reconcile action on its own virtual thread, time-bounded so one can't block peers. */
    private ReconcileResult runActions(final List<Action> actions) {
        final Set<String> started = new HashSet<>();
        final Set<String> stopped = new HashSet<>();
        final Set<String> patched = new HashSet<>();
        final Set<String> restarted = new HashSet<>();
        final Map<String, Throwable> failed = new HashMap<>();
        if (actions.isEmpty()) {
            return new ReconcileResult(started, stopped, patched, restarted, failed);
        }
        final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            final Map<Action, Future<?>> futures = new LinkedHashMap<>();
            for (final Action action : actions) {
                futures.put(action, executor.submit(action.op()));
            }
            // One SHARED deadline from submission (actions run concurrently), so N hung actions bound the
            // total wait to ~one timeout, not N × timeout — a slow reconcile never stalls the publish path.
            final long deadlineNanos = System.nanoTime() + reconcileActionTimeout.toNanos();
            for (final Map.Entry<Action, Future<?>> entry : futures.entrySet()) {
                final Action action = entry.getKey();
                try {
                    entry.getValue().get(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
                    switch (action.kind()) {
                        case STARTED -> started.add(action.sourceId());
                        case STOPPED -> stopped.add(action.sourceId());
                        case PATCHED -> patched.add(action.sourceId());
                        case RESTARTED -> restarted.add(action.sourceId());
                    }
                } catch (final ExecutionException ex) {
                    failed.put(action.sourceId(), ex.getCause() != null ? ex.getCause() : ex);
                } catch (final TimeoutException ex) {
                    // A hung lifecycle call blocked past the deadline; fence it so a late return can't
                    // corrupt state: cancel a compound restart's not-yet-run start; tear down + unregister a
                    // hung (re)start that reached start; supersede a hung patch so it won't commit its stale
                    // value (all self-clean/re-sync on return). A start/patch that THREW already self-cleaned.
                    failed.put(action.sourceId(), ex);
                    action.cancelled().set(true);
                    abandonTimedOutAction(action);
                } catch (final InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    failed.put(action.sourceId(), ex);
                }
            }
        } finally {
            // Abandon (interrupt) any hung action rather than awaiting it, so a stuck plugin never blocks
            // the reconcile caller or its peers (a leaked virtual thread is bounded + isolated).
            executor.shutdownNow();
        }
        return new ReconcileResult(started, stopped, patched, restarted, failed);
    }

    /** Fence a timed-out action's source so a late-returning plugin lifecycle call can't corrupt state. */
    private void abandonTimedOutAction(final Action action) {
        final SourceController controller = sources.get(action.sourceId());
        if (controller == null) {
            return;
        }
        switch (action.kind()) {
            case STARTED, RESTARTED -> controller.abandon();  // hung (re)start: fence late activation
            case PATCHED -> controller.abandonPatch();        // hung patch: fence a late stale commit
            case STOPPED -> { }                               // a hung stop leaves nothing to fence
        }
    }

    /** Test seam: shorten the per-source reconcile-action deadline so the hung-start fence is exercisable. */
    void setReconcileActionTimeout(final Duration timeout) {
        this.reconcileActionTimeout = Objects.requireNonNull(timeout, "timeout");
    }

    /**
     * Refuse a source whose tables declare params its plugin cannot serve — or must not (ADR-0035 §2, §6).
     *
     * <p>Three refusals, checked here because here is where both halves of each rule are visible: the
     * document says what a table declares, and only the plugin's descriptor and class say what can be
     * served. All three run before a lease is contended for and a scheduler allocated, so a source
     * that cannot honour its scope never starts rather than failing somewhere less legible.
     *
     * <ol>
     *   <li><b>undeclared</b> — the plugin does not list the param at all;</li>
     *   <li><b>unentitled</b> — the plugin treats the param as deciding what a caller may see, but the
     *       document lets something other than the session supply it;</li>
     *   <li><b>un-widened</b> — the plugin advertises the param but never overrode the scoped
     *       {@code subscribe}, so it would be handed the scope and silently drop it.</li>
     * </ol>
     *
     * <p>Each message names both sides, because the fix is in one of them and the operator cannot know
     * which. None of this is a trust mechanism: a plugin that declares a param, overrides the method
     * and then ignores the value passes all three and fails the TCK, which is the half that tests
     * behaviour.
     */
    private static void refuseUnservableParams(final SourceDefinition definition,
            final DiscoveredPlugin discovered) {
        final PluginDescriptor descriptor = discovered.descriptor();
        for (final TableSpec table : definition.tables()) {
            for (final TableSpec.Param param : table.params()) {
                if (!descriptor.supportsParam(param.id())) {   // named, or ANY_PARAM (#318)
                    throw new IllegalArgumentException("table '" + table.tableId() + "' of source "
                            + definition.sourceId() + " declares param '" + param.id()
                            + "', which plugin '" + descriptor.pluginId() + "' does not support"
                            + " (it supports " + new java.util.TreeSet<>(descriptor.supportedParams())
                            + "); a plugin serving a scoped table must honour its params and say so");
                }
                // ADR-0035 §6. The plugin says this param decides WHAT A CALLER MAY SEE; the document
                // says where its value comes from. A client-supplied value for such a param is a
                // caller choosing its own entitlement, so the source never starts — refusing the
                // DECLARATION means the widening cannot exist, rather than being caught per-value.
                if (descriptor.entitlementParams().contains(param.id())
                        && param.provenance() != TableSpec.Provenance.PRINCIPAL) {
                    throw new IllegalArgumentException("table '" + table.tableId() + "' of source "
                            + definition.sourceId() + " declares param '" + param.id()
                            + "' with provenance " + param.provenance() + ", but plugin '"
                            + descriptor.pluginId() + "' treats it as entitlement-bearing; such a"
                            + " param takes its value from the session, so it must be declared"
                            + " \"provenance\": \"principal\"");
                }
            }
            if (!table.params().isEmpty()) {
                refuseUnwidenedPlugin(definition, table, discovered);
            }
            // A SNAPSHOT-mode table is DRIVEN by the framework (ADR-0035 §4), which can only work if
            // the plugin agreed to be driven that way. Declaring the capability is not the same as
            // implementing `snapshot` — every subscribe source may implement that, since it has always
            // been the adjunct serving the snapshot service — so the capability is the only honest
            // signal, and a table asking for a mode its plugin never offered fails here rather than
            // producing a table that is simply never fed.
            if (table.feed().isPull() && !descriptor.supports(Capability.SNAPSHOT)) {
                throw new IllegalArgumentException("table '" + table.tableId() + "' of source "
                        + definition.sourceId() + " declares snapshot mode, but plugin '"
                        + descriptor.pluginId() + "' does not declare the SNAPSHOT capability"
                        + " (it declares " + new java.util.TreeSet<>(descriptor.capabilities()) + ")");
            }
        }
    }

    /**
     * A descriptor is a CLAIM; the override is the capability, and only the second one serves data.
     *
     * <p>{@link DataSourcePlugin#subscribe(TableSpec, SubscriptionRequest, SubscriptionListener)}
     * defaults to delegating to the unscoped form, so a plugin that advertises a param but was never
     * rebuilt against the widened signature would be handed the scoped call, drop the params on the
     * floor, and serve the ENTIRE table — the precise failure the declaration was supposed to prevent,
     * arriving with a descriptor that says everything is fine.
     *
     * <p>Only the SUBSCRIBE path has this hazard: {@code SnapshotRequest} carries params as a record
     * component, so a snapshot source cannot fail to receive them.
     */
    private static void refuseUnwidenedPlugin(final SourceDefinition definition, final TableSpec table,
            final DiscoveredPlugin discovered) {
        if (!discovered.descriptor().supports(Capability.SUBSCRIBE)) {
            return;
        }
        try {
            final java.lang.reflect.Method scoped = discovered.pluginClass().getMethod("subscribe",
                    TableSpec.class, SubscriptionRequest.class, SubscriptionListener.class);
            if (!scoped.isDefault()) {
                return;
            }
        } catch (final NoSuchMethodException e) {
            // Cannot happen for a DataSourcePlugin (the interface declares it), but a plugin loaded
            // against a mismatched SPI jar is exactly the case this guard is for — so treat it as
            // un-widened rather than letting the reflection failure through as something else.
            throw new IllegalArgumentException("plugin '" + discovered.descriptor().pluginId()
                    + "' does not expose the scoped subscribe; it cannot serve scoped table '"
                    + table.tableId() + "'", e);
        }
        throw new IllegalArgumentException("table '" + table.tableId() + "' of source "
                + definition.sourceId() + " declares params " + table.params().stream()
                        .map(TableSpec.Param::id).toList() + ", but plugin '"
                + discovered.descriptor().pluginId() + "' does not override the scoped subscribe"
                + " — it would be delegated to the unscoped form and serve the whole table."
                + " Override subscribe(TableSpec, SubscriptionRequest, SubscriptionListener)");
    }

    /**
     * Refuse a source whose tables declare params when this host's TRANSPORT cannot carry a scope.
     *
     * <p><strong>This guards a configuration that does not exist yet, and that is the point.</strong>
     * Today a parameterised table can only be declared in metadata, which only the monolith reads, and
     * the monolith hardcodes the in-process transport — while the adapter, the one process that does
     * run Kafka, declares no {@code params} at all ({@code AdapterProperties.Table} has no params
     * syntax — it does carry {@code sourceOptions} since #217, but that is not a scope). So no
     * deployment can currently reach this. What makes it worth having anyway is the
     * failure it replaces, which is silent: the Transport SPI's {@code demandScopes}/
     * {@code demandedScopes} are DEFAULTS that drop params on publish and fabricate unscoped ones on
     * read, and {@code SourceRuntime.applyDemanded} then refuses the unscoped demand — so the source
     * is never asked, the panel never fills, and the only trace is a WARNING inside the host.
     *
     * <p>It becomes reachable the moment the UI-server transport is made selectable (ADR-0035 slice 6,
     * deferred). Whoever does that is looking at transport wiring, not at demand semantics, and has no
     * reason to look here — which is precisely why the check is written now rather than then.
     *
     * <p>A descriptor is a claim and the override is the capability, for the fourth time in this class:
     * the same rule as {@code refuseUnwidenedPlugin}, {@code overridesRefuseScope} and
     * {@code overridesScopeReleased}, applied to the transport instead of the plugin.
     *
     * <p>The params check comes first so the GUARD adds no {@code demandView()} call of its own — but
     * that is all it buys, and an earlier version of this comment claimed more. {@code startSourceLocked}
     * reaches {@code ensureDemandRouter()} on this same call, which asks for the view for the first
     * source on the host whatever its tables declare, so a Kafka host stands up its demand
     * infrastructure either way. Ordering the condition this way avoids a second call, not a first one.
     *
     * <p><strong>One half of a two-sided capability.</strong> {@code DemandPublisher.demandScopes} has a
     * lossy default too, and a transport overriding the view's accessor but not the publisher's would
     * pass this and fail exactly as before. The host never creates a publisher, so it cannot see that
     * half — the placement is right and the coverage is partial, which is worth knowing before anyone
     * reads this as making the failure impossible.
     */
    private void refuseScopelessTransport(final SourceDefinition definition) {
        final List<String> scoped = definition.tables().stream()
                .filter(table -> !table.params().isEmpty()).map(TableSpec::tableId).toList();
        if (scoped.isEmpty() || carriesScopes(transport.demandView())) {
            return;
        }
        throw new IllegalArgumentException("source " + definition.sourceId() + " serves table(s) "
                + scoped + " which declare params, but this host's transport ("
                + transport.getClass().getSimpleName() + ") does not carry scopes: its DemandView"
                + " leaves demandedScopes() on the SPI default, which fabricates an UNSCOPED demand"
                + " that the runtime then refuses. Such a table would never be fed and nothing above"
                + " this would say so. Run this source under a scope-carrying transport, or serve the"
                + " table without params.");
    }

    /** True when {@code view} overrides the scoped accessor rather than inheriting the lossy default. */
    private static boolean carriesScopes(final DemandView view) {
        try {
            return !view.getClass().getMethod("demandedScopes").isDefault();
        } catch (final NoSuchMethodException absent) {
            // Unreachable: `getMethod` resolves the interface default for any DemandView. Kept for the
            // same shape as its three siblings, and because "cannot answer ⇒ cannot carry" is the safe
            // direction if the surface ever moves.
            return false;
        }
    }

    /**
     * Whether this plugin's class actually overrides {@code scopeReleased} (ADR-0035 slice 9).
     *
     * <p>Same reflection as {@link #overridesRefuseScope} and for the same reason; a different home for
     * the answer, because a different thing consumes it.
     */
    static boolean overridesScopeReleased(final DiscoveredPlugin discovered) {
        if (!DataSourcePlugin.class.isAssignableFrom(discovered.pluginClass())) {
            return false;
        }
        try {
            return !discovered.pluginClass()
                    .getMethod("scopeReleased", TableSpec.class, FieldMap.class).isDefault();
        } catch (final NoSuchMethodException absent) {
            return false;
        }
    }

    /**
     * Whether this plugin's class actually overrides {@code refuseScope} (ADR-0035 slice 8).
     *
     * <p>The same rule and the same reflection as {@link #refuseUnwidenedPlugin}, for the opposite
     * purpose: there an un-overridden default is a source that must not start, here it is a source
     * there is no point asking. Decided once, at start, because the class cannot change under a
     * running source — a different class is a different plugin, which is a restart.
     *
     * <p>Two things are deliberately NOT copied from that method. It is not gated on
     * {@code Capability.SUBSCRIBE} — that one returns early without it, and {@code FilesystemPlugin}
     * declares {@code SNAPSHOT} alone, so the gate would silently disable this for its only real
     * implementer. And a missing method (a plugin loaded against a mismatched SPI jar) means NEVER
     * ASK rather than refuse-to-start: refusing at boot over a message-quality feature would be a
     * worse failure than the one it reports.
     */
    static boolean overridesRefuseScope(final DiscoveredPlugin discovered) {
        if (!DataSourcePlugin.class.isAssignableFrom(discovered.pluginClass())) {
            return false;
        }
        try {
            return !discovered.pluginClass()
                    .getMethod("refuseScope", TableSpec.class, FieldMap.class).isDefault();
        } catch (final NoSuchMethodException absent) {
            return false;
        }
    }

    /** True if the two table lists are the same set (metadata table order is not semantic). */
    private static boolean tablesEqual(final List<TableSpec> a, final List<TableSpec> b) {
        return new HashSet<>(a).equals(new HashSet<>(b));
    }

    /** The union of keys whose values differ between two configs (added, removed, or changed). */
    private static Set<String> changedConfigKeys(final Map<String, String> a, final Map<String, String> b) {
        final Set<String> keys = new HashSet<>(a.keySet());
        keys.addAll(b.keySet());
        keys.removeIf(key -> Objects.equals(a.get(key), b.get(key)));
        return keys;
    }

    @Override
    public Collection<SourceStatus> status() {
        return sources.values().stream().map(SourceController::status).toList();
    }

    /**
     * The currently-active plugin instance for a source, if it is running and elected (used by the command
     * bridge to dispatch a routed command). Empty if the source is unknown, restarting, or not the leader.
     *
     * @param sourceId the configured source id
     * @return the live, active instance, or empty
     */
    public Optional<Plugin> activePlugin(final String sourceId) {
        final SourceController controller = sources.get(sourceId);
        return controller == null ? Optional.empty() : controller.runtime().activePlugin();
    }

    /** Stop every source (closing its scheduler) and the demand loop. The injected transport is the caller's. */
    @Override
    public void close() {
        synchronized (demandLock) {
            closed = true;
            if (demandRouter != null) {
                demandRouter.close();
                demandRouter = null;
            }
            if (hostScheduler != null) {
                hostScheduler.close();
                hostScheduler = null;
            }
        }
        for (final SourceController controller : sources.values()) {
            controller.close();
        }
        sources.clear();
        // Abandon, never await: a scope-refusal ask blocked in a plugin must not hold up a host close.
        scopeRefusalExecutor.shutdownNow();
        final PluginNotifications notifications = pluginNotifications;
        if (notifications != null) {
            notifications.close();
        }
    }

    /**
     * Set where rate-capped, source-stamped plugin notifications go (notification-service.md). The
     * monolith wires this to the NotificationService; the distributed adapter wires it to the bus.
     *
     * @param sink the new destination; it applies to notifications raised from now on, including by
     *             sources already running
     */
    public void setNotificationSink(final PluginNotifications.Sink sink) {
        this.notificationSink = sink;
    }

    /**
     * Set where a scope's {@link ScopeState} change is announced (ADR-0035 §4). The monolith wires
     * this to the session tier, which then READS the current state when it sends.
     *
     * @param sink the new destination, used by sources already running as well as later ones; not null
     */
    public void setScopeStateSink(final ScopeStateSink sink) {
        this.scopeStateSink = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Re-read {@code scope} from its source now (ADR-0035 slice 4d); empty when nothing here
     * materialises it — a push table, or a scope nobody holds.
     *
     * <p>**The floor is per SOURCE, not per session.** Fifty sessions on one expensive scope each
     * spend their own budget against ONE source, so the limit that protects the source lives beside
     * the source — see {@link #allowManualRefresh}. It is measured from when the last manual read
     * STARTED rather than finished (a slow source must not extend its own refusal window) and is
     * checked before anything is queued, because a control left pending while it waits out a rate
     * limit is the pending-with-no-answer failure this design is shaped around.
     *
     * @param scope the table and params to re-read
     * @return the read's outcome once it completes, or empty when no source here materialises the scope
     */
    public Optional<CompletionStage<RefreshOutcome>> refresh(final TableScope scope) {
        for (final SourceController controller : sources.values()) {
            final SourceRuntime runtime = controller.runtime();
            if (!runtime.serves(scope.tableId())) {
                continue;
            }
            final Optional<CompletionStage<RefreshOutcome>> started = runtime.refresh(scope);
            if (started.isPresent()) {
                return started;
            }
        }
        return Optional.empty();
    }

    /**
     * True when {@code tableId} is a table the framework re-materialises.
     *
     * <p>Distinct from "this scope has a materialisation": a subscription's first read may still be
     * opening, and a user who asks then is asking for something that IS coming — which is a
     * different answer from asking a push table to re-read itself.
     *
     * @param tableId the table id, as named in the metadata
     * @return true when a running source here serves it as a pull table
     */
    public boolean isPullTable(final String tableId) {
        return sources.values().stream().map(SourceController::runtime).anyMatch(r -> r.isPull(tableId));
    }

    /**
     * Why one of {@code scopes} cannot be served, asked of the sources that serve them, or empty when
     * none of them objects (ADR-0035 §6, slice 8).
     *
     * <p><strong>This is a message, not a gate.</strong> Containment lives on the read path — a source
     * refuses an out-of-bounds scope inside {@code snapshot}, on every read, whatever this returns. So
     * every way of getting no answer resolves to "serve it": no source for the table (the distributed
     * deployment, where the plugin runs in another process), no live instance (a restart, or a source
     * whose config would not let it start), a plugin that throws, one that returns null, one that
     * blows the deadline, and a full permit pool. Refusing on any of those would turn a transient host
     * condition into a rejected subscription, which is worse than the spinner this replaces. If a
     * later change ever made this the only check, that direction would have to invert.
     *
     * <p><strong>A plugin that has not overridden {@code refuseScope} is not asked at all.</strong>
     * The default answers "nothing to say", which above this method is indistinguishable from never
     * having asked — so without the short-circuit every subscribe to every scoped table would pay
     * routing, a thread hop and a deadline to learn the default.
     *
     * <p>ONE deadline, absolute from submission, covers the whole set the way {@link #runActions}
     * does: a virtual table's scope fans out to several inputs, and N relative deadlines would make a
     * composed subscription N times slower to fail than a direct one.
     *
     * @param scopes the PHYSICAL scopes the subscription implies — one for a source table, several for
     *               a virtual one
     * @return the first refusal found, or empty
     */
    public Optional<ScopeRefusal> refuseScopes(final Collection<TableScope> scopes) {
        final Map<TableScope, Future<Optional<String>>> asks = new LinkedHashMap<>();
        // Deduped at entry: `asks` is keyed by scope, so a repeated one would replace its own future,
        // which is then neither awaited nor cancelled. Unreachable from today's callers (both pass a
        // set or a singleton) and this method is public, so the guard belongs with the map that needs it.
        for (final TableScope scope : new LinkedHashSet<>(scopes)) {
            ask(scope, asks);
        }
        if (asks.isEmpty()) {
            return Optional.empty();
        }
        return firstRefusal(asks);
    }

    /**
     * Ask the source serving {@code scope} whether it refuses it, adding the pending answer to
     * {@code asks}; adds nothing when no live data source here answers for it, or no permit is free.
     */
    private void ask(final TableScope scope, final Map<TableScope, Future<Optional<String>>> asks) {
        final SourceController controller = refusingSourceOf(scope.tableId());
        if (controller == null) {
            return;
        }
        final Plugin instance = controller.runtime().currentPlugin().orElse(null);
        if (!(instance instanceof final DataSourcePlugin dataSource)) {
            return;
        }
        final TableSpec table = controller.tableSpec(scope.tableId());
        if (table == null) {
            return;
        }
        final FieldMap params = scope.params();
        if (!refusalPermits.tryAcquire()) {
            LOG.log(System.Logger.Level.DEBUG, () -> "not asking about " + ScopeText.forLog(scope) + ": "
                    + MAX_CONCURRENT_REFUSAL_ASKS + " scope-refusal asks already outstanding");
            return;
        }
        try {
            // The permit is held for the life of the TASK, not of the wait, so an abandoned ask
            // keeps consuming one until the plugin actually returns. That is the point: it bounds
            // a leak that outlives its own deadline.
            asks.put(scope, scopeRefusalExecutor.submit(() -> {
                try {
                    return PluginCall.call(dataSource, () -> dataSource.refuseScope(table, params));
                } finally {
                    refusalPermits.release();
                }
            }));
        } catch (final RuntimeException rejected) {
            // The host closed with a SUBSCRIBE in flight. The release lives in the task's finally,
            // so a task that never ran would hold its permit for the life of the process — and the
            // rejection would escape onto the session thread, which nothing in this chain catches.
            // Both are "no answer", which is already defined.
            refusalPermits.release();
            LOG.log(System.Logger.Level.DEBUG,
                    () -> "could not ask about " + ScopeText.forLog(scope) + "; the subscription is served",
                    rejected);
        }
    }

    /** The first refusal among {@code asks}, under ONE deadline; whatever has not answered is cancelled. */
    private Optional<ScopeRefusal> firstRefusal(final Map<TableScope, Future<Optional<String>>> asks) {
        final long deadlineNanos = System.nanoTime() + scopeRefusalTimeout.toNanos();
        try {
            for (final Map.Entry<TableScope, Future<Optional<String>>> ask : asks.entrySet()) {
                final Optional<String> reason = awaitReason(ask.getKey(), ask.getValue(), deadlineNanos);
                // A blank reason is not a refusal with nothing to say, it is a plugin that did not
                // answer — rendering it would put `rejected:  (code 7)` in front of a user.
                if (reason.isPresent() && !reason.get().isBlank()) {
                    return Optional.of(new ScopeRefusal(ask.getKey().tableId(), truncated(reason.get())));
                }
            }
        } finally {
            // Whatever has not answered by now is abandoned, not awaited. Its value is never read, so a
            // late return cannot reject a subscription that has already been confirmed — weaker than
            // the fencing runActions needs, and sufficient, because an ask mutates no host state.
            asks.values().forEach(future -> future.cancel(true));
        }
        return Optional.empty();
    }

    /**
     * One source's answer, or empty for every way of not getting one.
     *
     * <p>Including the way that is not a throw: a plugin returning {@code null} where the signature
     * says {@code Optional} is an ordinary implementer bug, and without the guard below it is the ONE
     * misbehaviour that escapes — as an NPE, on a client's SUBSCRIBE thread, under the session's
     * lifecycle lock, past every containment this seam has. Same ruling the runtime already makes
     * about a null from a plugin: read it as a failure to answer.
     */
    private Optional<String> awaitReason(final TableScope scope, final Future<Optional<String>> ask,
            final long deadlineNanos) {
        try {
            final Optional<String> answer =
                    ask.get(Math.max(0, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (answer == null) {
                LOG.log(System.Logger.Level.WARNING, () -> "refuseScope returned null for " + ScopeText.forLog(scope)
                        + "; read as no answer, and the subscription is served");
                return Optional.empty();
            }
            return answer;
        } catch (final ExecutionException e) {
            LOG.log(System.Logger.Level.WARNING, () -> "refuseScope threw for " + ScopeText.forLog(scope)
                    + "; contained, and the subscription is served", e.getCause());
        } catch (final TimeoutException e) {
            // DEBUG, not WARNING: this fires once per scope per SUBSCRIBE, so against a wedged mount it
            // is a line per second per session, indefinitely — a log flood is its own outage.
            LOG.log(System.Logger.Level.DEBUG, () -> "refuseScope for " + ScopeText.forLog(scope)
                    + " blocked past the deadline; abandoned, and the subscription is served");
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return Optional.empty();
    }

    /** The source serving {@code tableId} whose plugin actually answers refusals, or null. */
    private @Nullable SourceController refusingSourceOf(final String tableId) {
        for (final SourceController controller : sources.values()) {
            if (controller.answersScopeRefusals() && controller.runtime().serves(tableId)) {
                return controller;
            }
        }
        return null;
    }

    /**
     * Bound a plugin's reason before it reaches a frame.
     *
     * <p>A plugin's string is not the framework's to trust: this one is client-visible, and nothing
     * else stops a plugin returning a megabyte. The bound is on the PLUGIN's contribution, not on the
     * finished sentence — a caller composing a virtual table's refusal adds a prefix of its own, and
     * what needs capping is the untrusted part.
     */
    private static String truncated(final String reason) {
        return reason.length() <= MAX_REFUSAL_CHARS ? reason
                : reason.substring(0, MAX_REFUSAL_CHARS - 1) + "…";
    }

    /**
     * A refusal, and which table refused.
     *
     * <p>The table id is carried because the asker may not be the refuser: a virtual table's scope is
     * translated to its inputs, so the answer has to say which input objected or it names nothing the
     * user can act on.
     *
     * @param tableId the table whose source refused — an input of a virtual table, not necessarily the
     *                table that was asked about
     * @param reason  the plugin's reason; the host never builds one from a blank reason, and cuts it to at
     *                most 256 characters
     */
    public record ScopeRefusal(String tableId, String reason) { }

    /**
     * Set how long a SUBSCRIBE waits for the sources it asks about a scope.
     *
     * <p>Public, like {@link #setManualRefreshFloor}, rather than a package-private test seam: it is a
     * number an operator may need on a slow network filesystem, AND the one the SUBSCRIBE-path test in
     * the session tier must shorten to reach the abandon path — which a package-private setter
     * ({@code setReconcileActionTimeout}'s scope) would put out of reach.
     *
     * @param timeout one deadline for all the asks of a SUBSCRIBE, measured from when they are submitted;
     *                default one second
     * @throws IllegalArgumentException when {@code timeout} is zero or negative
     */
    public void setScopeRefusalTimeout(final Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) {
            // Zero makes every ask time out instantly, so the feature is off with nothing in the log
            // to say so — and a knob whose extreme value silently disables what it configures is the
            // shape this repo keeps paying for. Refused at the setter, where the operator can see it.
            throw new IllegalArgumentException("the scope-refusal deadline must be positive: " + timeout);
        }
        this.scopeRefusalTimeout = timeout;
    }

    /**
     * A source says what we hold for one of ITS scopes is stale (ADR-0035 §4 trigger 4, slice 9).
     *
     * <p><strong>Routed by the calling source, not by the table.</strong> {@link #refresh} scans every
     * controller for one that serves the id, which is right for a UI-originated refresh and wrong here:
     * table ids are not source-private, so a scan would let one source drive reads on another's table.
     * The context stamps the caller's own id for exactly this.
     *
     * <p>Every way of not matching is an ordinary race rather than a fault — an unknown source, a table
     * it does not serve, a push table with nothing to re-materialise, a scope nobody holds, or params
     * that do not compare equal to the ones the source was handed. Logged at DEBUG naming the scope,
     * because otherwise "correct race" and "this never worked" are the same observation.
     *
     * @param sourceId the calling source, stamped by its context
     * @param tableId  the table of the stale scope; null or blank is a no-op
     * @param params   the scope's params, compared for equality with the ones the source was handed; null is
     *                 a no-op
     */
    public void invalidate(final String sourceId, final @Nullable String tableId,
            final @Nullable FieldMap params) {
        // The INBOUND edge (#221). A plugin calls this from its own thread, which carries the plugin's
        // loader, and the work it reaches is the host's: SourceRuntime schedules a trailing read, which
        // reads, applies and publishes. Without this the plugin's loader would ride into all of it —
        // the path the design gate found, and the reason "a task runs under its submitter's loader" is
        // only true once this edge is closed too.
        try (PluginCall.Scope hostLoader = PluginCall.hostScope()) {
            invalidateUnderHostLoader(sourceId, tableId, params);
        }
    }

    private void invalidateUnderHostLoader(final String sourceId, final @Nullable String tableId,
            final @Nullable FieldMap params) {
        if (tableId == null || tableId.isBlank() || params == null || sourceId == null) {
            // Normalised to the same no-op as every other unusable argument. The SPI frames misuse here
            // as ordinary rather than as a fault, and throwing back into plugin code for two arguments
            // while silently ignoring every other bad one would make that framing false.
            LOG.log(System.Logger.Level.DEBUG, () -> "invalidate from " + sourceId + " with no scope");
            return;
        }
        final SourceController controller = sources.get(sourceId);
        final TableScope scope = new TableScope(tableId, params);
        if (controller == null) {
            LOG.log(System.Logger.Level.DEBUG,
                    () -> "invalidate from unknown source " + sourceId + " for " + ScopeText.forLog(scope));
            return;
        }
        if (controller.runtime().invalidate(scope, invalidationFloor)) {
            invalidations.incrementAndGet();
            return;
        }
        // "does not materialise" covers a push table, a table it does not serve, and a scope nobody
        // holds — but ALSO a scope whose materialisation is fenced, which is a scope that is restarting
        // rather than one that is absent. Worded for the reader chasing this line, who will otherwise
        // conclude the source asked about something that never existed.
        LOG.log(System.Logger.Level.DEBUG, () -> "source " + sourceId + " invalidated " + ScopeText.forLog(scope)
                + ", which it does not currently materialise (not served, not open, or restarting)");
    }

    /**
     * Source-signalled invalidations this host ACTED on — see {@link #invalidations}.
     *
     * <p>Acted on, not read count: a burst of five inside the floor is five here and two reads, which
     * is the point of counting it separately from reads. What it excludes is every signal that reached
     * no live materialisation, because those are the ones an operator would want to see as a problem
     * rather than as work.
     *
     * <p>No caller yet, deliberately: the value it is here for is the Micrometer binding that reads
     * counters like this one and {@code ThrottleMetrics}' once observability lands.
     *
     * @return the running total since the host was created
     */
    public long invalidationsAccepted() {
        return invalidations.get();
    }

    /**
     * Re-read every scope {@code sourceId} holds for {@code tableId}, because a successful command named
     * the table in its {@code refreshes} (#316, command-router.md §Refresh on success). The same debounced
     * re-read as {@link #invalidate}, at the same floor, for every held scope rather than one.
     *
     * <p>Unlike {@link #invalidate} the source is the TABLE's, resolved from metadata by the compile, not
     * the caller's: the application document is what relates a command to a table, and it is trusted.
     *
     * <p>Takes no host or runtime monitor (see {@link SourceRuntime#invalidateTable}): the caller is a
     * plugin's reply thread. The runtime half is pinned by {@code CommandRefreshTest}; the host half (a
     * {@code ConcurrentHashMap} read and nothing else) is by inspection only, and no test fails if a lock
     * is added here. An unknown source, a push table and a table with no held scope are ordinary
     * and return 0, logged at DEBUG.
     *
     * @param sourceId the source that serves the table, as the metadata names it; null returns 0
     * @param tableId  the table the command named in its {@code refreshes}; null returns 0
     * @return how many held scopes accepted the re-read
     */
    public int invalidateTable(final @Nullable String sourceId, final @Nullable String tableId) {
        try (PluginCall.Scope hostLoader = PluginCall.hostScope()) {
            final SourceController controller = sourceId == null ? null : sources.get(sourceId);
            final int accepted = controller == null || tableId == null
                    ? 0 : controller.runtime().invalidateTable(tableId, invalidationFloor);
            commandRefreshes.addAndGet(accepted);
            if (accepted == 0) {
                LOG.log(System.Logger.Level.DEBUG, () -> "command refresh of " + sourceId + "/" + tableId
                        + " reached no held scope (not running, not a pull table, or nothing open)");
            }
            return accepted;
        }
    }

    /**
     * Scopes re-read because a successful command's {@code refreshes} named their table (#316).
     *
     * @return the running total of {@link #invalidateTable} acceptances since the host was created
     */
    public long commandRefreshesAccepted() {
        return commandRefreshes.get();
    }

    /**
     * Set the floor between two source-signalled reads of one scope (see {@link #INVALIDATION_FLOOR}).
     *
     * @param floor the minimum interval; zero is allowed; default 250 ms
     * @throws IllegalArgumentException when {@code floor} is negative
     */
    public void setInvalidationFloor(final Duration floor) {
        Objects.requireNonNull(floor, "floor");
        if (floor.isNegative()) {
            throw new IllegalArgumentException("the invalidation floor must not be negative: " + floor);
        }
        this.invalidationFloor = floor;
    }

    /**
     * True when {@code scope} may start a manual read now, stamping the attempt when it may.
     *
     * <p>Separate from {@link #refresh} so the tier above can answer RATE_LIMITED without starting
     * anything, and so the stamp is taken at the moment the read is allowed rather than when it
     * finishes.
     *
     * @param scope the table and params a user asked to refresh
     * @return true when a source here serves the table and its floor has passed for this scope; false also
     *         when nothing here materialises it
     */
    public boolean allowManualRefresh(final TableScope scope) {
        for (final SourceController controller : sources.values()) {
            final SourceRuntime runtime = controller.runtime();
            if (runtime.serves(scope.tableId()) && runtime.allowManualRefresh(scope, manualRefreshFloor)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The minimum interval between MANUAL reads of one scope (slice 4d); default one second.
     *
     * @param floor the minimum interval; not null
     */
    public void setManualRefreshFloor(final Duration floor) {
        this.manualRefreshFloor = Objects.requireNonNull(floor, "floor");
    }

    /**
     * What {@code scope} is currently showing, or empty when nothing here materialises it.
     *
     * <p>Read at SEND time by the tier that renders it, which is why this is a lookup rather than a
     * value pushed through the sink: a value carried through an asynchronous fan-out can arrive out
     * of order, and a reader left holding the older of two states has nothing to correct it.
     *
     * @param scope the table and params to look up
     * @return the scope's current state, or empty when no source here materialises it
     */
    public Optional<ScopeState> scopeState(final TableScope scope) {
        for (final SourceController controller : sources.values()) {
            final SourceRuntime runtime = controller.runtime();
            if (runtime.serves(scope.tableId())) {
                final Optional<ScopeState> state = runtime.scopeState(scope);
                if (state.isPresent()) {
                    return state;
                }
            }
        }
        return Optional.empty();
    }

    /** The plugin-notification pipeline, created on first use so an idle host spawns no flush thread. */
    private PluginNotifications notifications() {
        PluginNotifications pipeline = pluginNotifications;
        if (pipeline == null) {
            synchronized (notificationLock) {
                pipeline = pluginNotifications;
                if (pipeline == null) {
                    pipeline = new PluginNotifications(notification -> notificationSink.publish(notification));
                    pluginNotifications = pipeline;
                }
            }
        }
        return pipeline;
    }

    /** Lazily stand up and start the demand loop on the first source, so construction has no side effects. */
    private DemandRouter ensureDemandRouter() {
        synchronized (demandLock) {
            if (closed) {
                throw new IllegalStateException("plugin host is closed");
            }
            if (demandRouter == null) {
                hostScheduler = new VirtualThreadScheduler();
                demandRouter = new DemandRouter(transport.demandView(), hostScheduler, demandPollInterval,
                        () -> sources.values().stream().<DemandTarget>map(SourceController::runtime).toList());
                demandRouter.start();
            }
            return demandRouter;
        }
    }

    private void publishStatus(final String tableId, final TableStatus status) {
        statusPublishers.computeIfAbsent(tableId, transport::recordPublisher).status(status);
    }

    /** The kind of a reconcile action, for bucketing the {@link ReconcileResult}. */
    private enum Kind { STARTED, STOPPED, PATCHED, RESTARTED }

    /**
     * One source's reconcile action: the work to run, the outcome bucket to record on success, and a
     * cancellation flag the reconcile sets on timeout — a compound RESTARTED action checks it between its
     * stop and start so a hung stop that finally returns cannot start stale metadata after the reconcile
     * (and any newer one) has moved on.
     */
    private record Action(String sourceId, Kind kind, AtomicBoolean cancelled, Runnable op) {
    }

    /**
     * Governs one source's lifecycle. A non-singleton source activates immediately; a singleton source
     * stands by until it wins the {@link SourceLease}, polled on a heartbeat (the demand-poll cadence,
     * which is faster than the lease TTL). Activation registers snapshot providers, catches the runtime up
     * to current demand, and starts the supervised instance — at most once per controller. On close (or
     * losing the lease while active) the source's tables are marked {@code STALE} so UI servers see the
     * handoff window, then the lease is released so a standby takes over.
     */
    private final class SourceController {

        // Volatile so reconcile's patch-vs-restart diff reads the current desired def without the lock; the
        // context config is updated in lockstep so a supervisor restart re-inits from the patched config.
        private volatile SourceDefinition definition;
        private final SimplePluginContext context;
        private final SourceSupervisor supervisor;
        private final SourceRuntime runtime;
        private final VirtualThreadScheduler scheduler;
        private final List<String> tableIds;
        // Decided at start from the plugin CLASS: asking a plugin that does not override refuseScope
        // costs a thread hop and a deadline to be told the default answer (ADR-0035 slice 8).
        private final boolean answersScopeRefusals;
        private final @Nullable SourceLease lease;          // null when the source is not singleton
        private final Object lock = new Object();
        private @Nullable ScheduledHandle leaseHeartbeat;   // null until a singleton's begin()
        private boolean activatedOnce;
        private volatile boolean active;
        // Set when a reconcile abandons a hung (re)start of this source (its plugin lifecycle call blocked
        // past the deadline). If that call later returns, activate() tears the source down instead of
        // putting it into service for the abandoned generation. Volatile: written by the reconcile thread,
        // read by the (eventually unblocked) start thread.
        private volatile boolean abandoned;
        // Generation guard for hot-patches: each patch takes an epoch; a timeout (or a later patch) bumps it,
        // so a patch whose live reconfigure() blocked past the deadline finds itself superseded on return and
        // does not commit its (now stale) value — it re-syncs the live instance to the committed config.
        private final AtomicLong patchEpoch = new AtomicLong();
        private boolean closed;

        private SourceController(final SourceDefinition sourceDefinition, final SimplePluginContext pluginContext,
                final SourceSupervisor sourceSupervisor, final SourceRuntime sourceRuntime,
                final VirtualThreadScheduler sourceScheduler, final List<String> tables,
                final @Nullable SourceLease sourceLease, final boolean answersRefusals) {
            this.definition = sourceDefinition;
            this.context = pluginContext;
            this.supervisor = sourceSupervisor;
            this.runtime = sourceRuntime;
            this.scheduler = sourceScheduler;
            this.tableIds = tables;
            this.lease = sourceLease;
            this.answersScopeRefusals = answersRefusals;
        }

        /** Whether this source's plugin overrides {@code refuseScope}, so there is any point asking. */
        boolean answersScopeRefusals() {
            return answersScopeRefusals;
        }

        /**
         * This source's spec for {@code tableId}, or null.
         *
         * <p>Read from the CURRENT definition, which today can only ever equal the one captured at
         * start: a hot patch replaces config alone, and any change to `tables` restarts the source.
         * The volatile read costs nothing and stays correct if that ever stops being true — but it is
         * not guarding a hazard that exists, and saying otherwise would have a later reader design
         * against a race there isn't.
         */
        @Nullable TableSpec tableSpec(final String tableId) {
            return definition.tables().stream()
                    .filter(spec -> spec.tableId().equals(tableId)).findFirst().orElse(null);
        }

        SourceRuntime runtime() {
            return runtime;
        }

        SourceDefinition definition() {
            return definition;
        }

        /**
         * Hot-patch config (O7), fenced by a per-patch {@code patchEpoch}. Updates the context first (so a
         * supervisor restart racing the patch re-inits from the new config, not a stale one) but advances the
         * stored definition only AFTER the live {@code reconfigure} succeeds AND while this patch is still the
         * current epoch. A patch that THROWS, BLOCKS past the deadline (then gets {@link #abandonPatch}ed), or
         * is otherwise superseded therefore never commits its value: the definition stays at the old config
         * (so the reconcile records it failed and the next reconcile retries), and a superseded patch that
         * finally returns re-syncs the live instance to the current committed config instead of applying its
         * stale one. On a thrown failure while still current, the context is rolled back so the old config
         * stays in force.
         */
        void reconfigure(final Map<String, String> newConfig) {
            final SourceDefinition previous = this.definition;
            final long myEpoch = patchEpoch.incrementAndGet();
            // Context FIRST so a supervisor restart racing this patch re-inits from the new config, not a
            // stale one. Advance the stored DEFINITION only on SUCCESS AND while still current: if this patch
            // was superseded (a timeout {@link #abandonPatch}ed it while its live reconfigure() was blocked,
            // and newer metadata has since won), it must NOT commit its now-stale value — instead it re-syncs
            // the live instance + context back to the current committed config so the source converges to
            // desired. On a thrown failure while still current, restore the context so the old config stays
            // in force and the next reconcile retries (a hang can't signal here — the definition simply never
            // advances, which is what makes the retry work).
            context.updateConfig(newConfig);
            try {
                runtime.reconfigure(new MapConfig(newConfig));
            } catch (final Throwable t) {
                if (patchEpoch.get() == myEpoch) {
                    context.updateConfig(previous.config());
                } else {
                    resyncToCommitted();
                }
                throw t;
            }
            if (patchEpoch.get() == myEpoch) {
                this.definition = definition.withConfig(newConfig);
            } else {
                resyncToCommitted();
            }
        }

        // Bring the live instance + context back to the last committed definition (used when a superseded,
        // finally-returned patch must not leave its stale value applied). The runtime lock serializes this
        // with any concurrent patch; a subsequent reconcile then patches on to the latest desired if needed.
        private void resyncToCommitted() {
            final Map<String, String> committed = definition.config();
            context.updateConfig(committed);
            runtime.reconfigure(new MapConfig(committed));
        }

        // Fence an in-flight hot-patch whose live reconfigure() blocked past the deadline: bump the epoch so
        // it won't commit on return, and restore the context to the committed config for the limbo window
        // (the definition never advanced, so a restart meanwhile re-inits from the last committed config).
        void abandonPatch() {
            patchEpoch.incrementAndGet();
            context.updateConfig(definition.config());
        }

        /** Begin running: activate now (non-singleton) or start the lease heartbeat (singleton). */
        void begin(final DemandRouter router) {
            final SourceLease singletonLease = lease;
            if (singletonLease == null) {
                synchronized (lock) {
                    activate(router);
                }
                return;
            }
            // Heartbeat the lease at the demand-poll cadence; the first tick fires immediately.
            leaseHeartbeat = scheduler.scheduleAtFixedRate(() -> heartbeat(router, singletonLease),
                    Duration.ZERO, demandPollInterval);
        }

        private void heartbeat(final DemandRouter router, final SourceLease singletonLease) {
            synchronized (lock) {
                if (closed) {
                    return;
                }
                final boolean held = singletonLease.tryAcquireOrRenew();
                if (held && !active && !activatedOnce) {
                    activate(router);   // won the lease: take over
                } else if (!held && active) {
                    stepDown();         // lost the lease (e.g. partitioned): give it up terminally
                }
            }
        }

        // Marks a hung start of this source as abandoned (see the field). Safe off-lock — a volatile write.
        void abandon() {
            this.abandoned = true;
        }

        // Caller holds lock. Register providers, catch up to current demand, start the instance — once.
        private void activate(final DemandRouter router) {
            // Capture the tenure's fencing epoch from the held lease (valid here — the heartbeat just won
            // it, and activation is one-shot); 0 for a non-singleton source (unfenced). Stamped on every
            // record so a subscriber discards a superseded holder's stragglers after a failover (#44).
            runtime.start(lease != null ? lease.epoch() : 0L);
            runtime.reconcileDemand(router::currentDemand);
            // Fence the start inside the supervisor: if this source is abandoned while start() is blocked, the
            // supervisor stops the instance WITHOUT entering service (no subscriptions, no LIVE publish), so
            // an abandoned generation is never externally visible even briefly.
            supervisor.start(() -> abandoned);
            if (abandoned) {
                // The reconcile timed out and abandoned this start while it was blocked; now that it has
                // returned (fenced above — never in service), tear the source down and unregister so a later
                // reconcile can start a fresh instance (self-heal). close() is reentrant + idempotent.
                close();
                sources.remove(definition.sourceId(), SourceController.this);
                return;
            }
            active = true;
            activatedOnce = true;
        }

        // Caller holds lock. Losing the lease while active is terminal for this controller: mark the tables
        // stale, stop the (one-shot) instance, and STOP CONTENDING — cancel the heartbeat and release any
        // hold — so a healthy member takes over instead of this host renewing an unserved lease (an inert
        // holder). The runtime/supervisor are one-shot; recovery here is operator action / metadata
        // republish (FAILED-sticky semantics). Idempotent with close().
        private void stepDown() {
            active = false;
            // Stop serving snapshots first: a cross-process requester whose expected epoch has advanced must
            // get no reply from this superseded holder and re-route to the new owner (issue #44 slice 3). The
            // rest of the runtime (subscriptions, publisher) tears down when the supervisor stops the instance.
            runtime.deregisterSnapshotProviders();
            publishStale();
            supervisor.stop();
            if (leaseHeartbeat != null) {
                leaseHeartbeat.cancel();
            }
            if (lease != null) {
                lease.close();   // a no-op if a new holder already took it; otherwise releases for a standby
            }
        }

        SourceStatus status() {
            return new SourceStatus(supervisor.sourceId(),
                    active ? supervisor.state() : SupervisionState.STANDBY);
        }

        /** Close a controller that was never begun (duplicate-id rollback): only the pre-begin fixtures. */
        void closeBeforeBegin() {
            runtime.close();
            scheduler.close();
            if (lease != null) {
                lease.close();
            }
        }

        void close() {
            synchronized (lock) {
                if (closed) {
                    return;
                }
                closed = true;
                if (leaseHeartbeat != null) {
                    leaseHeartbeat.cancel();
                }
                // Mark the tables stale before releasing IFF this controller actually served: it was the
                // active member, OR its instance reached service (activePlugin present) — e.g. an abandoned
                // start whose activation raced a LIVE publish just before this close. NOT merely abandoned: a
                // singleton STANDBY that never served must not emit stale and clobber the active member's LIVE.
                if (active || runtime.activePlugin().isPresent()) {
                    publishStale();
                }
                // Order matters: stop() deactivates the instance before the runtime deregisters providers;
                // the scheduler closes last (the fire-and-forget instance stop() runs on it). The lease is
                // released after stale is published so a standby acquires only once we've stepped down.
                supervisor.stop();
                runtime.close();
                if (lease != null) {
                    lease.close();
                }
                scheduler.close();
                active = false;
            }
        }

        private void publishStale() {
            for (final String tableId : tableIds) {
                publishStatus(tableId, TableStatus.stale("source leaving service"));
            }
        }
    }

    private static final class Handle implements SourceHandle {

        private final SourceController controller;

        private Handle(final SourceController sourceController) {
            this.controller = sourceController;
        }

        @Override
        public String sourceId() {
            return controller.supervisor.sourceId();
        }

        @Override
        public SupervisionState state() {
            return controller.status().state();
        }

        @Override
        public void demand(final Set<String> tableIds) {
            controller.runtime().demand(tableIds);
        }

        @Override
        public void demandScopes(final Set<TableScope> scopes) {
            controller.runtime().demandScopes(scopes);
        }
    }
}
