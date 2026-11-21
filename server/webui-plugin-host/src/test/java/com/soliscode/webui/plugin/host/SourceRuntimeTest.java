/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.plugin.host.ingest.ThrottleConfig;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.TableStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Demand-driven subscription opening, snapshot serving, and restart re-open — over the in-proc bus. */
class SourceRuntimeTest {

    private static final String TABLE = "table.a";
    private static final String OTHER = "table.b";
    private static final String GROUP = "group.test";

    private final InProcTransport transport = new InProcTransport();
    private final VirtualThreadScheduler scheduler = new VirtualThreadScheduler();

    @AfterEach
    void tearDown() {
        scheduler.close();
        transport.close();
    }

    private SourceRuntime runtime(final boolean subscribeCapable, final String... tableIds) {
        final List<TableSpec> tables = new ArrayList<>();
        for (final String tableId : tableIds) {
            tables.add(TableSpec.of(tableId, List.of("k")));
        }
        final SourceDefinition definition = new SourceDefinition("s1", "plugin.x", Map.of(), tables);
        final SourceRuntime runtime = SourceRuntime.create(transport, definition, subscribeCapable);
        runtime.start();
        return runtime;
    }

    private SourceRuntime throttledRuntime(final ThrottleConfig throttle, final String... tableIds) {
        final List<TableSpec> tables = new ArrayList<>();
        for (final String tableId : tableIds) {
            tables.add(TableSpec.of(tableId, List.of("k")));
        }
        final SourceDefinition definition = new SourceDefinition("s1", "plugin.x", Map.of(), tables, throttle);
        final SourceRuntime runtime =
                SourceRuntime.create(transport, definition, true, Clock.systemUTC(), scheduler);
        runtime.start();
        return runtime;
    }

    private static FieldMap n(final long value) {
        return FieldMap.builder().int64("n", value).build();
    }

    private SnapshotResponse snapshot(final String tableId) throws Exception {
        return transport.requestSnapshot(GROUP, tableId, new SnapshotRequest())
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    void demandOpensASubscriptionAndIngestFlowsToTheBusAndCache() throws Exception {
        final SourceRuntime runtime = runtime(true, TABLE);
        final RecordingPlugin plugin = new RecordingPlugin();
        runtime.onActivate(plugin);

        // No demand yet: nothing subscribed.
        assertEquals(0, plugin.subscribes.get(), "subscriptions open lazily on demand, not at activation");

        final Collector bus = new Collector();
        transport.subscribeRecords(TABLE, bus);
        runtime.demand(Set.of(TABLE));
        assertEquals(1, plugin.subscribes.get(), "demand opens the subscription on the active instance");

        // The bridge handed to subscribe is the listener; push a record through it.
        plugin.listenerFor(TABLE).onRecord(RecordKey.of("a"), n(1));
        assertEquals(1, bus.deltas.size(), "the record is normalized onto the bus");

        final SnapshotResponse snapshot = snapshot(TABLE);
        assertEquals(1, snapshot.rows().size(), "and the cache-backed snapshot reflects it");
        assertEquals(1L, snapshot.rows().get(0).fields().getLong("n"));
    }

    @Test
    void demandIsOrderIndependentWithActivation() {
        final SourceRuntime runtime = runtime(true, TABLE);
        final RecordingPlugin plugin = new RecordingPlugin();

        // Demand arrives before any instance is active: deferred until activation.
        runtime.demand(Set.of(TABLE));
        assertEquals(0, plugin.subscribes.get());

        runtime.onActivate(plugin);
        assertEquals(1, plugin.subscribes.get(), "the pending demand opens on activation");
    }

    @Test
    void droppingDemandClosesTheSubscription() {
        final SourceRuntime runtime = runtime(true, TABLE);
        final RecordingPlugin plugin = new RecordingPlugin();
        runtime.onActivate(plugin);
        runtime.demand(Set.of(TABLE));

        runtime.demand(Set.of());
        assertEquals(1, plugin.closes.get(), "a demand-drop closes the live subscription");
    }

    @Test
    void tablesNotServedBySourceAreIgnored() {
        final SourceRuntime runtime = runtime(true, TABLE);
        final RecordingPlugin plugin = new RecordingPlugin();
        runtime.onActivate(plugin);

        runtime.demand(Set.of(OTHER));
        assertEquals(0, plugin.subscribes.get(), "a source only subscribes to tables it serves");
    }

    @Test
    void aNonSubscribeCapableSourceNeverSubscribes() {
        final SourceRuntime runtime = runtime(false, TABLE);
        final RecordingPlugin plugin = new RecordingPlugin();
        runtime.onActivate(plugin);

        runtime.demand(Set.of(TABLE));
        assertEquals(0, plugin.subscribes.get());
    }

    @Test
    void restartReopensTheSubscriptionOnAFreshInstanceWithoutClosingTheDeadOne() {
        final SourceRuntime runtime = runtime(true, TABLE);
        final RecordingPlugin first = new RecordingPlugin();
        runtime.onActivate(first);
        runtime.demand(Set.of(TABLE));
        assertEquals(1, first.subscribes.get());

        // The supervisor deactivates the failed instance: its subscriptions die with its stop(), so the
        // runtime drops the handle WITHOUT calling close() (closing under the supervisor monitor is what
        // the instance's own stop() is for).
        runtime.onDeactivate();
        assertEquals(0, first.closes.get(), "the dead instance's subscription is dropped, not closed");

        final RecordingPlugin second = new RecordingPlugin();
        runtime.onActivate(second);
        assertEquals(1, second.subscribes.get(), "demand is re-opened on the fresh instance");
    }

    @Test
    void aDeactivatedInstanceCannotPublishStaleRecords() throws Exception {
        final SourceRuntime runtime = runtime(true, TABLE);
        final RecordingPlugin plugin = new RecordingPlugin();
        runtime.onActivate(plugin);
        runtime.demand(Set.of(TABLE));
        final SubscriptionListener staleBridge = plugin.listenerFor(TABLE);

        runtime.onDeactivate();   // the instance leaves service; its bridge is fenced

        final Collector bus = new Collector();
        transport.subscribeRecords(TABLE, bus);
        staleBridge.onRecord(RecordKey.of("zombie"), n(99));   // an abandoned instance keeps ticking

        assertEquals(0, bus.deltas.size(), "a fenced instance's callbacks never reach the bus");
        assertTrue(snapshot(TABLE).rows().isEmpty(), "and never reach the snapshot cache");
    }

    @Test
    void snapshotKeepsServingFromTheCacheAcrossARestartGap() throws Exception {
        final SourceRuntime runtime = runtime(true, TABLE);
        final RecordingPlugin plugin = new RecordingPlugin();
        runtime.onActivate(plugin);
        runtime.demand(Set.of(TABLE));
        plugin.listenerFor(TABLE).onRecord(RecordKey.of("a"), n(7));

        // Instance crashes (deactivated); the cache and snapshot provider outlive it.
        runtime.onDeactivate();
        final SnapshotResponse duringGap = snapshot(TABLE);
        assertEquals(1, duringGap.rows().size(), "the last-value cache still serves while restarting");
        assertEquals(7L, duringGap.rows().get(0).fields().getLong("n"));
    }

    @Test
    void closeDeregistersTheSnapshotProvider() {
        final SourceRuntime runtime = runtime(true, TABLE);
        runtime.close();

        final ExecutionException ex = assertThrows(ExecutionException.class,
                () -> snapshot(TABLE));
        assertTrue(ex.getCause() instanceof IllegalStateException,
                "no provider remains after close");
    }

    @Test
    void closeClosesAnyStillOpenSubscriptions() {
        final SourceRuntime runtime = runtime(true, TABLE);
        final RecordingPlugin plugin = new RecordingPlugin();
        runtime.onActivate(plugin);
        runtime.demand(Set.of(TABLE));

        // stopSource path: the instance may still be alive when the runtime closes, so leftover handles
        // are real demand-drop closes.
        runtime.close();
        assertEquals(1, plugin.closes.get());
    }

    @Test
    void anOrphanBridgeFromAFailedSubscribeIsFenced() throws Exception {
        final SourceRuntime runtime = runtime(true, TABLE);
        final RecordingPlugin plugin = new RecordingPlugin();
        plugin.captureThenFailFor(TABLE);
        runtime.onActivate(plugin);

        runtime.demand(Set.of(TABLE));   // subscribe captures the bridge then throws — contained
        final SubscriptionListener orphan = plugin.listenerFor(TABLE);
        assertTrue(orphan != null, "the plugin captured the bridge before failing");

        final Collector bus = new Collector();
        transport.subscribeRecords(TABLE, bus);
        orphan.onRecord(RecordKey.of("x"), n(5));   // the plugin still holds the captured listener

        assertEquals(0, bus.deltas.size(), "the orphaned bridge is fenced despite never being stored");
        assertTrue(snapshot(TABLE).rows().isEmpty());
    }

    @Test
    void aFailingSubscribeDoesNotBlockTheOtherTables() {
        final SourceRuntime runtime = runtime(true, TABLE, OTHER);
        final RecordingPlugin plugin = new RecordingPlugin();
        plugin.failSubscribeFor(TABLE);
        runtime.onActivate(plugin);

        runtime.demand(Set.of(TABLE, OTHER));
        assertTrue(plugin.listenerFor(TABLE) == null, "the failing table did not open");
        assertTrue(plugin.listenerFor(OTHER) != null, "the other table still opened");
    }

    @Test
    void aThrottledSourceWrapsIngestAndStillFlowsToTheBus() throws Exception {
        // A high per-key rate keeps every record on the immediate path (no coalescing), so this exercises
        // the throttle-wrapping wiring without depending on drain timing.
        final SourceRuntime runtime = throttledRuntime(ThrottleConfig.perKey(1000, true), TABLE);
        final RecordingPlugin plugin = new RecordingPlugin();
        runtime.onActivate(plugin);

        final Collector bus = new Collector();
        transport.subscribeRecords(TABLE, bus);
        runtime.demand(Set.of(TABLE));
        assertEquals(1, plugin.subscribes.get());

        plugin.listenerFor(TABLE).onRecord(RecordKey.of("a"), n(1));   // plugin → throttle → bridge → bus
        assertEquals(1, bus.deltas.size(), "records flow through the throttle stage onto the bus");
        assertEquals(1, snapshot(TABLE).rows().size());
    }

    @Test
    void aThrottledSourceFencesTheThrottleStageOnRestartAndDemandDrop() {
        final SourceRuntime runtime = throttledRuntime(ThrottleConfig.perKey(1000, true), TABLE);
        final RecordingPlugin first = new RecordingPlugin();
        runtime.onActivate(first);
        runtime.demand(Set.of(TABLE));
        assertEquals(1, first.subscribes.get());

        // Restart: the dead instance's throttle stage is fenced and a fresh one opens on the new instance.
        runtime.onDeactivate();
        final RecordingPlugin second = new RecordingPlugin();
        runtime.onActivate(second);
        assertEquals(1, second.subscribes.get());

        // Demand-drop closes the live subscription (and its throttle stage) on the fresh instance.
        runtime.demand(Set.of());
        assertEquals(1, second.closes.get());
    }

    @Test
    void aThrottledSourceRequiresAScheduler() {
        final SourceDefinition throttled = new SourceDefinition("s1", "plugin.x", Map.of(),
                List.of(TableSpec.of(TABLE, List.of("k"))), ThrottleConfig.perKey(10, true));
        assertThrows(IllegalArgumentException.class,
                () -> SourceRuntime.create(transport, throttled, true, Clock.systemUTC(), null));
    }

    private static final class Collector implements RecordHandler {
        private final List<RecordDelta> deltas = new ArrayList<>();

        @Override
        public void onDelta(final int partition, final long seq, final long srcTs, final RecordDelta delta) {
            deltas.add(delta);
        }

        @Override
        public void onClear() {
            deltas.add(new RecordDelta.Clear());
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
        }

        @Override
        public void onStatus(final TableStatus status) {
        }
    }

    /** A SUBSCRIBE plugin that records its subscribe/close calls and exposes the bound listeners. */
    private static final class RecordingPlugin implements DataSourcePlugin {

        private final Map<String, SubscriptionListener> listeners = new ConcurrentHashMap<>();
        private final Set<String> failingTables = ConcurrentHashMap.newKeySet();
        private final Set<String> captureThenFailTables = ConcurrentHashMap.newKeySet();
        private final AtomicInteger subscribes = new AtomicInteger();
        private final AtomicInteger closes = new AtomicInteger();

        void failSubscribeFor(final String tableId) {
            failingTables.add(tableId);
        }

        /** subscribe() captures the listener (as a plugin might) and then throws — exercises the orphan path. */
        void captureThenFailFor(final String tableId) {
            captureThenFailTables.add(tableId);
        }

        SubscriptionListener listenerFor(final String tableId) {
            return listeners.get(tableId);
        }

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor("plugin.x", Version.of(1, 0, 0), Version.of(0, 1, 0),
                    Set.of(Capability.SUBSCRIBE));
        }

        @Override
        public void init(final PluginContext ctx) {
        }

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public HealthStatus health() {
            return HealthStatus.up();
        }

        @Override
        public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
            if (captureThenFailTables.contains(table.tableId())) {
                listeners.put(table.tableId(), listener);   // captured the listener before failing
                throw new IllegalStateException("captured then failed for " + table.tableId());
            }
            if (failingTables.contains(table.tableId())) {
                throw new IllegalStateException("induced subscribe failure for " + table.tableId());
            }
            subscribes.incrementAndGet();
            listeners.put(table.tableId(), listener);
            return () -> {
                closes.incrementAndGet();
                listeners.remove(table.tableId());
            };
        }
    }
}
