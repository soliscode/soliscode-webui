package com.soliscode.webui.plugin.host;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.PluginContext;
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

    private final Transport transport;
    private final Clock clock;
    private final Supplier<RestartPolicy> restartPolicyFactory;
    private final SupervisionConfig supervisionConfig;
    private final Duration demandPollInterval;
    private final Map<String, SourceEntry> sources = new ConcurrentHashMap<>();
    private final Map<String, RecordPublisher> statusPublishers = new ConcurrentHashMap<>();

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
        final VirtualThreadScheduler sourceScheduler = new VirtualThreadScheduler();
        final PluginContext context =
                new SimplePluginContext(definition.sourceId(), definition.config(), sourceScheduler);
        final boolean subscribeCapable = discovered.descriptor().supports(Capability.SUBSCRIBE);
        // The source's own scheduler also drives the inbound-throttle drain (per-source, isolated).
        final SourceRuntime runtime =
                SourceRuntime.create(transport, definition, subscribeCapable, clock, sourceScheduler);
        final SourceSupervisor supervisor = new SourceSupervisor(discovered::newInstance, context,
                definition.tables(), sourceScheduler, clock, restartPolicyFactory.get(), this::publishStatus,
                runtime, supervisionConfig);
        final SourceEntry entry = new SourceEntry(supervisor, runtime, sourceScheduler);
        if (sources.putIfAbsent(definition.sourceId(), entry) != null) {
            // Duplicate id: nothing was started, but create() already built per-table publishers — close
            // the runtime so they don't leak. (No providers were registered yet; start() never ran.)
            runtime.close();
            sourceScheduler.close();
            throw new IllegalStateException("source already started: " + definition.sourceId());
        }
        try {
            // ensureDemandRouter is inside the try so a closed-host race (it throws) rolls the entry back.
            final DemandRouter router = ensureDemandRouter();
            // Register snapshot providers only after the id is claimed (so a duplicate never clobbers the
            // live source's providers). Catch up to current bus demand before the instance activates so
            // onActivate opens exactly the demanded subscriptions in one reconcile (the router fans out
            // later changes). reconcileDemand reads the router's latest under the runtime lock — the same
            // authority and read discipline the router uses — so it can't be overwritten by, or overwrite,
            // a concurrent router task. Then start the instance, which activates the runtime.
            runtime.start();
            runtime.reconcileDemand(router::currentDemand);
            supervisor.start();
        } catch (final RuntimeException e) {
            // Roll back a failed start so the id is free to retry and nothing is leaked.
            sources.remove(definition.sourceId(), entry);
            entry.close();
            throw e;
        }
        return new Handle(supervisor, runtime);
    }

    @Override
    public void stopSource(final String sourceId) {
        final SourceEntry entry = sources.remove(sourceId);
        if (entry == null) {
            throw new IllegalArgumentException("no such source: " + sourceId);
        }
        entry.close();
    }

    @Override
    public Collection<SourceStatus> status() {
        return sources.values().stream()
                .map(entry -> new SourceStatus(entry.supervisor().sourceId(), entry.supervisor().state()))
                .toList();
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
        for (final SourceEntry entry : sources.values()) {
            entry.close();
        }
        sources.clear();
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
                        () -> sources.values().stream().<DemandTarget>map(SourceEntry::runtime).toList());
                demandRouter.start();
            }
            return demandRouter;
        }
    }

    private void publishStatus(final String tableId, final TableStatus status) {
        statusPublishers.computeIfAbsent(tableId, transport::recordPublisher).status(status);
    }

    private record SourceEntry(SourceSupervisor supervisor, SourceRuntime runtime,
            VirtualThreadScheduler scheduler) {

        void close() {
            // Order matters: stop() deactivates the instance (the runtime drops its subscription handles)
            // before the runtime deregisters its snapshot providers; the scheduler closes last because the
            // fire-and-forget instance stop() runs on it.
            supervisor.stop();
            runtime.close();
            scheduler.close();
        }
    }

    private record Handle(SourceSupervisor supervisor, SourceRuntime runtime) implements SourceHandle {

        @Override
        public String sourceId() {
            return supervisor.sourceId();
        }

        @Override
        public SupervisionState state() {
            return supervisor.state();
        }

        @Override
        public void demand(final Set<String> tableIds) {
            runtime.demand(tableIds);
        }
    }
}
