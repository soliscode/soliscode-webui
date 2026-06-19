package com.soliscode.webui.plugin.host;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginDiscovery;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.InstanceListener;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SourceSupervisor;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.plugin.host.supervise.SupervisionState;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.SourceLease;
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

    /** Distinguishes this host instance as an adapter-group member when contending for source leases. */
    private static final AtomicLong MEMBER_SEQ = new AtomicLong();

    /** This host's adapter-group member id; distinct per instance so co-located hosts contend correctly. */
    private final String memberId = "host-" + MEMBER_SEQ.incrementAndGet();

    private final Transport transport;
    private final Clock clock;
    private final Supplier<RestartPolicy> restartPolicyFactory;
    private final SupervisionConfig supervisionConfig;
    private final Duration demandPollInterval;
    private final Map<String, SourceController> sources = new ConcurrentHashMap<>();
    private final Map<String, RecordPublisher> statusPublishers = new ConcurrentHashMap<>();

    // Plugin-raised notifications (PluginContext.raiseNotification): rate-capped + coalesced, then handed
    // to the sink the deployment sets (the monolith → NotificationService; the bus when distributed). The
    // sink is swappable at runtime; the pipeline (and its trailing-flush thread) is created lazily on the
    // first raise so a host that never runs a notifying source stays side-effect-free.
    private volatile PluginNotifications.Sink notificationSink = notification -> { };
    private final Object notificationLock = new Object();
    private volatile PluginNotifications pluginNotifications;

    // Lazily created on the first startSource so construction is side-effect-free (no idle threads for a
    // host that never runs a source); both are closed by close(). Guarded by demandLock.
    private final Object demandLock = new Object();
    private VirtualThreadScheduler hostScheduler;
    private DemandRouter demandRouter;
    private boolean closed;

    private volatile PluginRegistry registry = PluginRegistry.of(List.of());

    public DefaultPluginHost(final Transport bus, final Clock wallClock,
            final Supplier<RestartPolicy> policyFactory, final SupervisionConfig config) {
        this(bus, wallClock, policyFactory, config, DEFAULT_DEMAND_POLL_INTERVAL);
    }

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

    /** Production defaults: system clock, default restart policy, 10 s health polling, 1 s demand poll. */
    public static DefaultPluginHost create(final Transport bus) {
        return new DefaultPluginHost(bus, Clock.systemUTC(), RestartPolicy::defaults,
                SupervisionConfig.defaults(), DEFAULT_DEMAND_POLL_INTERVAL);
    }

    /**
     * Production defaults over a pre-built registry — for an embedder that bundles its plugins on the
     * classpath (e.g. the monolith) rather than discovering jars from a directory.
     */
    public static DefaultPluginHost create(final Transport bus, final PluginRegistry registry) {
        return new DefaultPluginHost(registry, bus, Clock.systemUTC(), RestartPolicy::defaults,
                SupervisionConfig.defaults(), DEFAULT_DEMAND_POLL_INTERVAL);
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
    public SourceHandle startSource(final SourceDefinition definition) {
        final DiscoveredPlugin discovered = registry.find(definition.pluginId())
                .orElseThrow(() -> new IllegalArgumentException("no plugin '" + definition.pluginId()
                        + "' for source " + definition.sourceId()));
        final boolean subscribeCapable = discovered.descriptor().supports(Capability.SUBSCRIBE);
        // Contend for the lease FIRST for a singleton source: this fails fast on a transport without group
        // leadership (e.g. Kafka today) before any scheduler/runtime is allocated, so nothing leaks.
        final SourceLease lease = definition.singleton()
                ? transport.leaseManager().lease(definition.sourceId(), memberId) : null;
        final VirtualThreadScheduler sourceScheduler = new VirtualThreadScheduler();
        final SourceController controller;
        SourceRuntime runtime = null;
        try {
            final PluginContext context = new SimplePluginContext(definition.sourceId(),
                    definition.config(), sourceScheduler, (source, spec) -> notifications().raise(source, spec));
            // The source's own scheduler also drives the inbound-throttle drain (per-source, isolated).
            runtime = SourceRuntime.create(transport, definition, subscribeCapable, clock, sourceScheduler);
            final SourceSupervisor supervisor = new SourceSupervisor(discovered::newInstance, context,
                    definition.tables(), sourceScheduler, clock, restartPolicyFactory.get(), this::publishStatus,
                    runtime, supervisionConfig);
            controller = new SourceController(supervisor, runtime, sourceScheduler,
                    definition.tables().stream().map(t -> t.tableId()).toList(), lease);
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
        final SourceController controller = sources.remove(sourceId);
        if (controller == null) {
            throw new IllegalArgumentException("no such source: " + sourceId);
        }
        controller.close();
    }

    @Override
    public Collection<SourceStatus> status() {
        return sources.values().stream().map(SourceController::status).toList();
    }

    /**
     * The currently-active plugin instance for a source, if it is running and elected (used by the command
     * bridge to dispatch a routed command). Empty if the source is unknown, restarting, or not the leader.
     */
    public Optional<DataSourcePlugin> activePlugin(final String sourceId) {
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
        final PluginNotifications notifications = pluginNotifications;
        if (notifications != null) {
            notifications.close();
        }
    }

    /**
     * Set where rate-capped, source-stamped plugin notifications go (notification-service.md). The
     * monolith wires this to the NotificationService; the distributed adapter wires it to the bus.
     */
    public void setNotificationSink(final PluginNotifications.Sink sink) {
        this.notificationSink = sink;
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

    /**
     * Governs one source's lifecycle. A non-singleton source activates immediately; a singleton source
     * stands by until it wins the {@link SourceLease}, polled on a heartbeat (the demand-poll cadence,
     * which is faster than the lease TTL). Activation registers snapshot providers, catches the runtime up
     * to current demand, and starts the supervised instance — at most once per controller. On close (or
     * losing the lease while active) the source's tables are marked {@code STALE} so UI servers see the
     * handoff window, then the lease is released so a standby takes over.
     */
    private final class SourceController {

        private final SourceSupervisor supervisor;
        private final SourceRuntime runtime;
        private final VirtualThreadScheduler scheduler;
        private final List<String> tableIds;
        private final SourceLease lease;          // null when the source is not singleton
        private final Object lock = new Object();
        private ScheduledHandle leaseHeartbeat;
        private boolean activatedOnce;
        private volatile boolean active;
        private boolean closed;

        private SourceController(final SourceSupervisor sourceSupervisor, final SourceRuntime sourceRuntime,
                final VirtualThreadScheduler sourceScheduler, final List<String> tables,
                final SourceLease sourceLease) {
            this.supervisor = sourceSupervisor;
            this.runtime = sourceRuntime;
            this.scheduler = sourceScheduler;
            this.tableIds = tables;
            this.lease = sourceLease;
        }

        SourceRuntime runtime() {
            return runtime;
        }

        /** Begin running: activate now (non-singleton) or start the lease heartbeat (singleton). */
        void begin(final DemandRouter router) {
            if (lease == null) {
                synchronized (lock) {
                    activate(router);
                }
                return;
            }
            // Heartbeat the lease at the demand-poll cadence; the first tick fires immediately.
            leaseHeartbeat = scheduler.scheduleAtFixedRate(() -> heartbeat(router),
                    Duration.ZERO, demandPollInterval);
        }

        private void heartbeat(final DemandRouter router) {
            synchronized (lock) {
                if (closed) {
                    return;
                }
                final boolean held = lease.tryAcquireOrRenew();
                if (held && !active && !activatedOnce) {
                    activate(router);   // won the lease: take over
                } else if (!held && active) {
                    stepDown();         // lost the lease (e.g. partitioned): give it up terminally
                }
            }
        }

        // Caller holds lock. Register providers, catch up to current demand, start the instance — once.
        private void activate(final DemandRouter router) {
            runtime.start();
            runtime.reconcileDemand(router::currentDemand);
            supervisor.start();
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
                // If we were the active member, mark the tables stale before releasing so the handoff is
                // visible to UI servers (stale → a standby's takeover republishes live).
                if (active) {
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

    private final class Handle implements SourceHandle {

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
    }
}
