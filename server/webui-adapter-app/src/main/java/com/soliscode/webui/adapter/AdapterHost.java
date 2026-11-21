/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import jakarta.annotation.PreDestroy;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.soliscode.webui.adapter.AdapterProperties.Source;
import com.soliscode.webui.datasource.simulator.MarketSimulatorPlugin;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.plugin.host.DefaultPluginHost;
import com.soliscode.webui.plugin.host.SourceStatus;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.transport.kafka.KafkaTransport;
import com.soliscode.webui.transport.spi.NotificationPublisher;
import com.soliscode.webui.transport.spi.Transport;

/**
 * Owns the adapter's runtime: it builds the bus transport and the {@link DefaultPluginHost plugin host},
 * loads plugins (from {@code webui.plugins.dir}, or the compiled-in simulator for dev), and starts the
 * configured sources once the Spring context is ready — so a context smoke test can load without a
 * broker by setting {@code webui.adapter.autostart=false}. The host opens each source's subscription
 * lazily on bus demand and publishes its records/status onto the bus; this bean only governs lifecycle
 * and exposes per-source state for {@link AdapterReadinessHealthIndicator readiness}.
 */
@Component
public final class AdapterHost {

    private static final String KAFKA = "kafka";

    private static final Logger LOG = LoggerFactory.getLogger(AdapterHost.class);

    private final AdapterProperties props;

    // Built on application-ready when autostart is on; both closed on shutdown. The transport is owned
    // here (not the host) because the host treats an injected transport as the caller's to close.
    // All three null until start() builds them (and for good when autostart is off).
    private volatile @Nullable Transport transport;
    private volatile @Nullable DefaultPluginHost host;
    private volatile @Nullable NotificationPublisher notificationPublisher;
    private volatile boolean started;

    AdapterHost(final AdapterProperties properties) {
        this.props = properties;
    }

    /**
     * Builds the bus transport and the plugin host and starts every configured source, on Spring's
     * application-ready event. With {@code webui.adapter.autostart=false} it logs and returns, leaving the
     * host idle and unbuilt.
     *
     * <p>A source that fails to start ends the loop: the sources started before it keep running, the rest
     * are never started, and {@link #started()} stays false.
     *
     * @throws IllegalStateException if {@code webui.transport} is anything but {@code kafka}, the only bus
     *                               the adapter supports, or two configured sources share an id
     * @throws com.soliscode.webui.plugin.host.discovery.PluginLoadException if {@code webui.plugins.dir} is
     *                               not a readable directory or holds a bad plugin jar
     * @throws IllegalArgumentException if a source names a plugin that is not loaded (every source, when
     *                               no plugins dir is set and the dev simulator is off), declares tables on
     *                               a plugin that serves no data, or declares params its plugin or the
     *                               transport cannot serve
     */
    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!props.adapter().autostart()) {
            LOG.info("adapter autostart disabled — host idle (group={})", props.adapter().group());
            return;
        }
        final Transport bus = buildTransport();
        transport = bus;
        final DefaultPluginHost built = buildHost(bus);
        host = built;
        // Publish the host's rate-capped plugin notifications to the UI tier over the bus (issue #52).
        final NotificationPublisher publisher = bus.notificationPublisher(props.adapter().group());
        notificationPublisher = publisher;
        built.setNotificationSink(new AdapterNotificationSink(publisher));
        final List<Source> sources = props.adapter().sources();
        for (final Source source : sources) {
            built.startSource(source.toDefinition());
            LOG.info("started source {} (plugin {})", source.id(), source.pluginId());
        }
        started = true;
        LOG.info("adapter started: group={} transport={} sources={}",
                props.adapter().group(), props.transport(), sources.size());
    }

    private Transport buildTransport() {
        final String kind = props.transport().toLowerCase(Locale.ROOT);
        if (!KAFKA.equals(kind)) {
            throw new IllegalStateException("adapter supports only the kafka transport, got '"
                    + props.transport() + "' (the monolith runs inproc)");
        }
        // Give the transport a group-attributable, per-process-unique bus identity (issue #44) rather than
        // an anonymous random one, so its bus interactions are traceable to this adapter group + process.
        final String serverId = props.adapter().group() + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return new KafkaTransport(props.kafka().bootstrap(), props.kafka().namespace(),
                KafkaTransport.DEFAULT_LEASE_TTL, serverId, KafkaTransport.DEFAULT_SNAPSHOT_TIMEOUT);
    }

    private DefaultPluginHost buildHost(final Transport bus) {
        // Explicit dev/test opt-in wins: bundle the simulator on the classpath. Never the silent
        // default — a production adapter must load real plugins (or fail closed below).
        if (props.adapter().devSimulator()) {
            final PluginDescriptor descriptor = new MarketSimulatorPlugin().descriptor();
            LOG.warn("webui.adapter.dev-simulator=true — running the compiled-in simulator {} (dev/test only)",
                    descriptor.pluginId());
            return DefaultPluginHost.create(bus, PluginRegistry.of(
                    List.of(new DiscoveredPlugin(descriptor, MarketSimulatorPlugin.class))));
        }
        final DefaultPluginHost h = DefaultPluginHost.create(bus);
        if (props.plugins().configured()) {
            final Path dir = Path.of(props.plugins().dir());
            h.loadPlugins(dir);
            LOG.info("loaded plugins from {}", dir);
        } else {
            // Fail closed: no plugins loaded, so any configured source will fail to start (rather than
            // silently fall back to demo data). An adapter with no sources just runs idle.
            LOG.warn("no webui.plugins.dir and dev-simulator off — no plugins loaded; "
                    + "configured sources will fail to start");
        }
        return h;
    }

    /**
     * Marks the adapter not started, then closes the plugin host (which stops every source), the
     * notification publisher and the transport, in that order; whichever was never built is skipped.
     */
    @PreDestroy
    public void stop() {
        started = false;
        if (host != null) {
            host.close();   // stops every source, then the demand loop
        }
        if (notificationPublisher != null) {
            notificationPublisher.close();
        }
        if (transport != null) {
            transport.close();
        }
    }

    /**
     * Whether the configured sources have been started.
     *
     * @return true once {@link #start()} has started every configured source; false when autostart is
     *         off, before application-ready, and after {@link #stop()}
     */
    public boolean started() {
        return started;
    }

    /**
     * Whether autostart is enabled (an idle, autostart-off adapter is intentionally not "serving").
     *
     * @return the {@code webui.adapter.autostart} setting
     */
    public boolean autostartEnabled() {
        return props.adapter().autostart();
    }

    /**
     * The adapter-group identity, for readiness/metrics detail.
     *
     * @return the {@code webui.adapter.group} setting ({@code default} when unset)
     */
    public String group() {
        return props.adapter().group();
    }

    /**
     * Whether the bus is currently reachable (a bounded probe); false before start.
     *
     * @return the transport's {@code isConnected()} probe, or false while no transport has been built
     */
    public boolean busConnected() {
        final Transport t = transport;
        return t != null && t.isConnected();
    }

    /**
     * How many sources the adapter is configured to run.
     *
     * @return the size of {@code webui.adapter.sources}, whether or not they have been started
     */
    public int configuredSourceCount() {
        return props.adapter().sources().size();
    }

    /**
     * A snapshot of every running source's id and supervision state (empty before start).
     *
     * @return the host's per-source status, or an empty list while no host has been built
     */
    public Collection<SourceStatus> sourceStatus() {
        final DefaultPluginHost h = host;
        return h == null ? List.of() : h.status();
    }
}
