package com.soliscode.webui.plugin.host;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.plugin.host.supervise.SupervisionState;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.TableStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginHostTest {

    private final InProcTransport transport = new InProcTransport();
    private final VirtualThreadScheduler scheduler = new VirtualThreadScheduler();

    @AfterEach
    void tearDown() {
        scheduler.close();
        transport.close();
    }

    private DefaultPluginHost host(final DiscoveredPlugin... plugins) {
        return new DefaultPluginHost(PluginRegistry.of(List.of(plugins)), transport, scheduler,
                Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults());
    }

    private static DiscoveredPlugin healthyPlugin() {
        final PluginDescriptor descriptor = new PluginDescriptor(HealthyTestPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE));
        return new DiscoveredPlugin(descriptor, HealthyTestPlugin.class);
    }

    private static SourceDefinition source(final String sourceId, final String table) {
        return new SourceDefinition(sourceId, HealthyTestPlugin.PLUGIN_ID, Map.of(),
                List.of(TableSpec.of(table, List.of("k"))));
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
        final DefaultPluginHost pluginHost = DefaultPluginHost.create(transport, scheduler);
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
