/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.ingest.ThrottleConfig;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.plugin.host.supervise.SupervisionState;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.SourceLease;
import com.soliscode.webui.transport.spi.TableStatus;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The adapter kill-over AC (doc 14 §M4; server-apps-and-plugins.md): two adapters (two
 * {@link DefaultPluginHost}s) running the same singleton source over one bus elect a single active member
 * via the lease; killing the active one makes the standby take over, and a UI-side subscriber sees the
 * table go {@code STALE} during the handoff and {@code LIVE} again with fresh data — stale → recover. The
 * lease primitive's TTL-expiry takeover (a silent crash) is covered separately by InProcLeaseManagerTest;
 * this exercises the host wiring end to end over the in-proc bus.
 */
class AdapterKilloverTest {

    private static final String TABLE = "table.orders";
    private static final String SOURCE = "src.orders";
    private static final Duration HEARTBEAT = Duration.ofMillis(50);
    private static final long AWAIT_TIMEOUT_SECONDS = 10;

    private final InProcTransport transport = new InProcTransport();
    private final List<DefaultPluginHost> hosts = new CopyOnWriteArrayList<>();
    private final List<AutoCloseable> closeables = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (final DefaultPluginHost host : hosts) {
            host.close();
        }
        transport.close();
        for (final AutoCloseable closeable : closeables) {
            closeable.close();
        }
    }

    @Test
    void killingTheActiveAdapterFailsOverToTheStandby() {
        final Collector ui = new Collector();
        transport.subscribeRecords(TABLE, ui);
        final DemandPublisher demand = transport.demandPublisher("ui-server");
        demand.demand(Set.of(TABLE));

        final DefaultPluginHost hostA = newHost(transport, HEARTBEAT);
        final DefaultPluginHost hostB = newHost(transport, HEARTBEAT);
        hostA.startSource(singletonSource());
        hostB.startSource(singletonSource());

        // Exactly one member wins the lease and serves; the other stands by.
        await(() -> count(SupervisionState.RUNNING) == 1 && count(SupervisionState.STANDBY) == 1,
                "one active member, one standby");
        await(() -> ui.records.get() >= 1, "the active member published a record");
        await(() -> ui.states.contains(TableStatus.State.LIVE), "the table went LIVE");
        final long recordsBeforeKill = ui.records.get();

        // Kill the active adapter; the surviving host should take over.
        final DefaultPluginHost active = hostInState(SupervisionState.RUNNING);
        final DefaultPluginHost standby = hostA == active ? hostB : hostA;
        active.close();

        await(() -> state(standby) == SupervisionState.RUNNING, "the standby took over as active");
        await(() -> staleThenLive(ui.states), "the UI saw the table go STALE then LIVE again (recover)");
        await(() -> ui.records.get() > recordsBeforeKill, "data resumed flowing after the failover");

        assertTrue(staleThenLive(ui.states));
    }

    @Test
    void anActiveSingletonStepsDownAndStopsContendingWhenItLosesTheLease() {
        // A frozen, hand-advanced clock drives lease expiry deterministically; the host heartbeat (real
        // time, 100 ms) is longer than the TTL (50 ms) only because the frozen clock means a lease never
        // expires on its own between heartbeats — the test controls expiry by advancing the clock.
        final MutableClock clock = new MutableClock(Instant.EPOCH);
        final InProcTransport leasedBus = new InProcTransport(clock, Duration.ofMillis(50));
        closeables.add(leasedBus);
        final Collector ui = new Collector();
        leasedBus.subscribeRecords(TABLE, ui);
        leasedBus.demandPublisher("ui-server").demand(Set.of(TABLE));

        final DefaultPluginHost host = newHost(leasedBus, Duration.ofMillis(100));
        host.startSource(singletonSource());
        await(() -> state(host) == SupervisionState.RUNNING, "the host became the active member");

        // Another member steals the lease once it has expired (in clock time), before the host's next
        // heartbeat — so the host will observe the loss on that heartbeat.
        final SourceLease thief = leasedBus.leaseManager().lease(SOURCE, "thief");
        clock.advanceMillis(60);                     // past the 50 ms TTL
        assertTrue(thief.tryAcquireOrRenew(), "another member acquires the expired lease");

        // The host steps down terminally: stops serving (STANDBY), marks the table STALE, and stops
        // contending — it must not become an inert holder that renews a lease it no longer serves.
        await(() -> state(host) != SupervisionState.RUNNING, "the host stepped down after losing the lease");
        await(() -> ui.states.contains(TableStatus.State.STALE), "the host marked the table STALE on loss");
        assertTrue(thief.tryAcquireOrRenew(),
                "the new member keeps the lease — the stepped-down host does not contend for or reclaim it");
    }

    /**
     * The active member's heartbeat RENEWS the lease it holds and keeps serving: with the clock moved
     * on by less than the TTL between heartbeats, past several TTLs in all, nobody else can take the
     * lease. Mutation: skip the renewal of a held lease → it expires and the other member takes it.
     */
    @Test
    void anActiveSingletonRenewsItsLeaseOnEachHeartbeat() {
        final MutableClock clock = new MutableClock(Instant.EPOCH);
        final InProcTransport leasedBus = new InProcTransport(clock, Duration.ofMillis(50));
        closeables.add(leasedBus);
        leasedBus.demandPublisher("ui-server").demand(Set.of(TABLE));
        final DefaultPluginHost host = newHost(leasedBus, Duration.ofMillis(20));
        host.startSource(singletonSource());
        await(() -> state(host) == SupervisionState.RUNNING, "the host became the active member");
        final SourceLease other = leasedBus.leaseManager().lease(SOURCE, "other");

        for (int step = 0; step < 4; step++) {
            clock.advanceMillis(40);   // under the 50 ms TTL since the last renewal, 160 ms in all
            pause(300);                // many 20 ms heartbeats: the host renews at the new time
            assertTrue(state(host) == SupervisionState.RUNNING, "the host kept serving at step " + step);
        }
        assertFalse(other.tryAcquireOrRenew(), "the renewed lease is still the host's");
    }

    private static void pause(final long millis) {
        try {
            TimeUnit.MILLISECONDS.sleep(millis);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private DefaultPluginHost newHost(final InProcTransport bus, final Duration heartbeat) {
        final DefaultPluginHost host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(new LeaseTestPlugin().descriptor(),
                        LeaseTestPlugin.class))),
                bus, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults(), heartbeat);
        hosts.add(host);
        return host;
    }

    private static SourceDefinition singletonSource() {
        return new SourceDefinition(SOURCE, LeaseTestPlugin.PLUGIN_ID, Map.of(),
                List.of(TableSpec.of(TABLE, List.of("k"))), ThrottleConfig.unlimited(), true);
    }

    private long count(final SupervisionState wanted) {
        return hosts.stream().filter(host -> state(host) == wanted).count();
    }

    private DefaultPluginHost hostInState(final SupervisionState wanted) {
        return hosts.stream().filter(host -> state(host) == wanted).findFirst().orElseThrow();
    }

    private static SupervisionState state(final DefaultPluginHost host) {
        return host.status().stream().findFirst().map(SourceStatus::state).orElse(null);
    }

    /** True iff the status stream shows a LIVE, then a later STALE, then a later LIVE again. */
    private static boolean staleThenLive(final List<TableStatus.State> states) {
        int phase = 0;   // 0: want first LIVE, 1: want STALE, 2: want LIVE again
        for (final TableStatus.State state : states) {
            if (phase == 0 && state == TableStatus.State.LIVE) {
                phase = 1;
            } else if (phase == 1 && state == TableStatus.State.STALE) {
                phase = 2;
            } else if (phase == 2 && state == TableStatus.State.LIVE) {
                return true;
            }
        }
        return false;
    }

    private static void await(final BooleanSupplier condition, final String description) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_TIMEOUT_SECONDS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("timed out waiting for: " + description);
            }
            try {
                TimeUnit.MILLISECONDS.sleep(20);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    private static final class Collector implements RecordHandler {

        private final AtomicInteger records = new AtomicInteger();
        private final List<TableStatus.State> states = new CopyOnWriteArrayList<>();

        @Override
        public void onDelta(final int partition, final long seq, final long srcTs, final RecordDelta delta) {
            records.incrementAndGet();
        }

        @Override
        public void onClear() {
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
        }

        @Override
        public void onStatus(final TableStatus status) {
            states.add(status.state());
        }
    }
}
