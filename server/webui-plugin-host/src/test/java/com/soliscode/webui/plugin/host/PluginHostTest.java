/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.plugin.host.supervise.SupervisionState;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.TableStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginHostTest {

    private final InProcTransport transport = new InProcTransport();
    private DefaultPluginHost createdHost;

    @AfterEach
    void tearDown() {
        if (createdHost != null) {
            createdHost.close();
        }
        transport.close();
    }

    private DefaultPluginHost host(final DiscoveredPlugin... plugins) {
        createdHost = new DefaultPluginHost(PluginRegistry.of(List.of(plugins)), transport,
                Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults());
        return createdHost;
    }

    private static DiscoveredPlugin healthyPlugin() {
        final PluginDescriptor descriptor = new PluginDescriptor(HealthyTestPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE));
        return new DiscoveredPlugin(descriptor, HealthyTestPlugin.class);
    }

    private static DiscoveredPlugin ingestPlugin() {
        final PluginDescriptor descriptor = new PluginDescriptor(IngestTestPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE));
        return new DiscoveredPlugin(descriptor, IngestTestPlugin.class);
    }

    private static SourceDefinition source(final String sourceId, final String table) {
        return new SourceDefinition(sourceId, HealthyTestPlugin.PLUGIN_ID, Map.of(),
                List.of(TableSpec.of(table, List.of("k"))));
    }

    private static SourceDefinition ingestSource(final String sourceId, final String table) {
        return new SourceDefinition(sourceId, IngestTestPlugin.PLUGIN_ID, Map.of(),
                List.of(TableSpec.of(table, List.of("k"))));
    }

    @Test
    void hasPluginAnswersFromTheRegistryNotFromRunningSources() {
        final DefaultPluginHost pluginHost = host(healthyPlugin());
        // Registered, though no source runs it: the reconciler's #327 warning asks exactly this.
        assertTrue(pluginHost.hasPlugin(HealthyTestPlugin.PLUGIN_ID));
        assertFalse(pluginHost.hasPlugin(IngestTestPlugin.PLUGIN_ID), "not registered here");
    }

    @Test
    void startSourceRunsHealthyAndPublishesLiveStatus() throws Exception {
        final DefaultPluginHost pluginHost = host(healthyPlugin());
        final BlockingQueue<TableStatus> statuses = new LinkedBlockingQueue<>();
        transport.subscribeRecords("table.a", new StatusRecorder(statuses));

        final SourceHandle handle = pluginHost.startSource(source("s1", "table.a"));

        // The supervisor's first health check runs synchronously in start(), so a healthy source is
        // RUNNING by the time startSource returns.
        assertEquals(SupervisionState.RUNNING, handle.state());
        assertEquals("s1", handle.sourceId());
        final TableStatus published = statuses.poll(5, TimeUnit.SECONDS);
        assertNotNull(published, "the table-status transition reached the bus");
        assertEquals(TableStatus.State.LIVE, published.state());
    }

    @Test
    void demandOpensASubscriptionAndTheSnapshotServesIngestedRows() throws Exception {
        IngestTestPlugin.reset();
        final DefaultPluginHost pluginHost = host(ingestPlugin());
        final SourceHandle handle = pluginHost.startSource(ingestSource("s1", "table.a"));

        // Lazy: the running source has not subscribed to the plugin until demand arrives.
        assertNotNull(IngestTestPlugin.latest(), "the host instantiated the plugin");
        assertNull(IngestTestPlugin.latest().listenerFor("table.a"),
                "no subscription opens until a table is demanded");

        handle.demand(Set.of("table.a"));
        final IngestTestPlugin plugin = IngestTestPlugin.latest();
        assertNotNull(plugin.listenerFor("table.a"), "demand opened the plugin subscription");

        // Ingest a record through the bound bridge; it reaches the bus and the snapshot cache.
        plugin.listenerFor("table.a").onRecord(RecordKey.of("a"),
                FieldMap.builder().int64("n", 42L).build());
        final SnapshotResponse snapshot = transport
                .requestSnapshot("group.test", "table.a", new SnapshotRequest())
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(1, snapshot.rows().size());
        assertEquals(42L, snapshot.rows().get(0).fields().getLong("n"));

        // Stopping the source deregisters its snapshot provider.
        pluginHost.stopSource("s1");
        final ExecutionException ex = assertThrows(ExecutionException.class,
                () -> transport.requestSnapshot("group.test", "table.a", new SnapshotRequest())
                        .toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertTrue(ex.getCause() instanceof IllegalStateException, "the provider was deregistered on stop");
    }

    @Test
    void busDemandRoutesSubscriptionsToRunningSources() throws Exception {
        IngestTestPlugin.reset();
        // A short demand poll so the router reacts quickly in the test.
        final DefaultPluginHost pluginHost = new DefaultPluginHost(
                PluginRegistry.of(List.of(ingestPlugin())), transport, Clock.systemUTC(),
                RestartPolicy::defaults, SupervisionConfig.defaults(), Duration.ofMillis(20));
        createdHost = pluginHost;
        pluginHost.startSource(ingestSource("s1", "table.a"));
        final IngestTestPlugin plugin = IngestTestPlugin.latest();
        assertNull(plugin.listenerFor("table.a"), "no demand on the bus yet → no subscription");

        // A UI server declares demand on the bus; the router polls it and opens the subscription.
        final DemandPublisher demand = transport.demandPublisher("ui-1");
        demand.demand(Set.of("table.a"));
        assertEquals("table.a", plugin.awaitSubscribe(5, TimeUnit.SECONDS),
                "the demand router opened the subscription");

        // Dropping demand closes it again.
        demand.demand(Set.of());
        assertEquals("table.a", plugin.awaitClose(5, TimeUnit.SECONDS),
                "the demand router closed the subscription when demand dropped");
    }

    @Test
    void statusReportsRunningSourcesAndStopRemovesThem() {
        final DefaultPluginHost pluginHost = host(healthyPlugin());
        pluginHost.startSource(source("s1", "table.a"));
        pluginHost.startSource(source("s2", "table.b"));

        assertEquals(2, pluginHost.status().size());
        assertTrue(pluginHost.status().stream()
                .allMatch(status -> status.state() == SupervisionState.RUNNING));

        pluginHost.stopSource("s1");
        assertEquals(1, pluginHost.status().size());
        assertEquals("s2", pluginHost.status().iterator().next().sourceId());
    }

    @Test
    void unknownPluginFailsToStart() {
        final DefaultPluginHost pluginHost = host();
        final SourceDefinition def = new SourceDefinition("s", "missing.plugin", Map.of(),
                List.of(TableSpec.of("t", List.of("k"))));
        assertThrows(IllegalArgumentException.class, () -> pluginHost.startSource(def));
    }

    @Test
    void duplicateSourceIdFails() {
        final DefaultPluginHost pluginHost = host(healthyPlugin());
        pluginHost.startSource(source("s1", "table.a"));
        assertThrows(IllegalStateException.class, () -> pluginHost.startSource(source("s1", "table.a")));
    }

    @Test
    void stopUnknownSourceFails() {
        assertThrows(IllegalArgumentException.class, () -> host().stopSource("nope"));
    }

    @Test
    void closeStopsEverySource() {
        final DefaultPluginHost pluginHost = host(healthyPlugin());
        pluginHost.startSource(source("s1", "table.a"));
        pluginHost.startSource(source("s2", "table.b"));

        pluginHost.close();
        assertTrue(pluginHost.status().isEmpty());
    }

    @Test
    void loadPluginsFromAnEmptyDirectoryDiscoversNothing(@TempDir final Path dir) {
        final DefaultPluginHost pluginHost = DefaultPluginHost.create(transport);
        createdHost = pluginHost;
        pluginHost.loadPlugins(dir);
        assertThrows(IllegalArgumentException.class, () -> pluginHost.startSource(source("s", "table.a")));
    }

    private record StatusRecorder(BlockingQueue<TableStatus> statuses) implements RecordHandler {

        @Override
        public void onDelta(final int partition, final long seq, final long srcTs, final RecordDelta delta) {
            // not exercised here
        }

        @Override
        public void onClear() {
            // not exercised here
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
            // not exercised here
        }

        @Override
        public void onStatus(final TableStatus status) {
            statuses.add(status);
        }
    }
}
