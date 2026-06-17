package com.soliscode.webui.plugin.host;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginDiscovery;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SourceSupervisor;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.plugin.host.supervise.SupervisionState;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;

/**
 * Default {@link PluginHost}: wires discovery + supervision over a {@link Transport}. {@code loadPlugins}
 * builds the registry; {@code startSource} resolves the plugin, builds its {@link PluginContext}, and
 * hands a fresh-instance factory to a {@link SourceSupervisor} that runs and watches it, publishing each
 * table-status transition onto the bus. Record ingest and snapshot serving wire in over later slices.
 *
 * <p>Thread-safe: sources are tracked in a concurrent map; one supervisor per {@code sourceId}.
 */
public final class DefaultPluginHost implements PluginHost, AutoCloseable {

    private final Transport transport;
    private final Scheduler scheduler;
    private final Clock clock;
    private final Supplier<RestartPolicy> restartPolicyFactory;
    private final SupervisionConfig supervisionConfig;
    private final Map<String, SourceSupervisor> supervisors = new ConcurrentHashMap<>();
    private final Map<String, RecordPublisher> statusPublishers = new ConcurrentHashMap<>();

    private volatile PluginRegistry registry = PluginRegistry.of(List.of());

    public DefaultPluginHost(final Transport bus, final Scheduler taskScheduler, final Clock wallClock,
            final Supplier<RestartPolicy> policyFactory, final SupervisionConfig config) {
        this.transport = Objects.requireNonNull(bus, "bus");
        this.scheduler = Objects.requireNonNull(taskScheduler, "taskScheduler");
        this.clock = Objects.requireNonNull(wallClock, "wallClock");
        this.restartPolicyFactory = Objects.requireNonNull(policyFactory, "policyFactory");
        this.supervisionConfig = Objects.requireNonNull(config, "config");
    }

    /** Seam for embedding/tests: start with a known registry rather than discovering from a directory. */
    DefaultPluginHost(final PluginRegistry preloaded, final Transport bus, final Scheduler taskScheduler,
            final Clock wallClock, final Supplier<RestartPolicy> policyFactory,
            final SupervisionConfig config) {
        this(bus, taskScheduler, wallClock, policyFactory, config);
        this.registry = Objects.requireNonNull(preloaded, "preloaded");
    }

    /** Production defaults: system clock, default restart policy, 10 s health polling. */
    public static DefaultPluginHost create(final Transport bus, final Scheduler taskScheduler) {
        return new DefaultPluginHost(bus, taskScheduler, Clock.systemUTC(), RestartPolicy::defaults,
                SupervisionConfig.defaults());
    }

    @Override
    public void loadPlugins(final Path pluginDir) {
        this.registry = PluginDiscovery.discover(pluginDir);
    }

    @Override
    public SourceHandle startSource(final SourceDefinition definition) {
        final DiscoveredPlugin discovered = registry.find(definition.pluginId())
                .orElseThrow(() -> new IllegalArgumentException("no plugin '" + definition.pluginId()
                        + "' for source " + definition.sourceId()));
        final PluginContext context =
                new SimplePluginContext(definition.sourceId(), definition.config(), scheduler);
        final SourceSupervisor supervisor = new SourceSupervisor(discovered::newInstance, context,
                definition.tables(), scheduler, clock, restartPolicyFactory.get(), this::publishStatus,
                supervisionConfig);
        if (supervisors.putIfAbsent(definition.sourceId(), supervisor) != null) {
            throw new IllegalStateException("source already started: " + definition.sourceId());
        }
        supervisor.start();
        return new Handle(supervisor);
    }

    @Override
    public void stopSource(final String sourceId) {
        final SourceSupervisor supervisor = supervisors.remove(sourceId);
        if (supervisor == null) {
            throw new IllegalArgumentException("no such source: " + sourceId);
        }
        supervisor.stop();
    }

    @Override
    public Collection<SourceStatus> status() {
        return supervisors.values().stream()
                .map(supervisor -> new SourceStatus(supervisor.sourceId(), supervisor.state()))
                .toList();
    }

    /** Stop every source. The injected transport and scheduler are the caller's to close. */
    @Override
    public void close() {
        for (final SourceSupervisor supervisor : supervisors.values()) {
            supervisor.stop();
        }
        supervisors.clear();
    }

    private void publishStatus(final String tableId, final TableStatus status) {
        statusPublishers.computeIfAbsent(tableId, transport::recordPublisher).status(status);
    }

    private record Handle(SourceSupervisor supervisor) implements SourceHandle {

        @Override
        public String sourceId() {
            return supervisor.sourceId();
        }

        @Override
        public SupervisionState state() {
            return supervisor.state();
        }
    }
}
