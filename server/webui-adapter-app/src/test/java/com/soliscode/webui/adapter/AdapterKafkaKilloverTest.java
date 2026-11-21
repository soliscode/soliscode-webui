/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.datasource.simulator.MarketSimulatorPlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.plugin.host.DefaultPluginHost;
import com.soliscode.webui.plugin.host.SourceDefinition;
import com.soliscode.webui.plugin.host.SourceStatus;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.ingest.ThrottleConfig;
import com.soliscode.webui.plugin.host.supervise.SupervisionState;
import com.soliscode.webui.transport.kafka.KafkaTransport;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.TableStatus;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The adapter kill-over AC (doc 14 §M4) over REAL Kafka — the capstone that ties issue #44 slices 1–3
 * together end to end: two adapter processes (two {@link DefaultPluginHost}s, each on its own
 * {@link KafkaTransport}) run the same {@code singleton} source over one broker/namespace and elect a
 * single active member via the Kafka lease (slice 1). Killing the active member makes the standby take
 * over at a HIGHER lease epoch; a UI-side subscriber sees the record fence signal the takeover (slice 2),
 * and a subscriber seeded with that epoch sees fresh records flow from the new active — the true
 * snapshot-recovery path is covered by {@code KafkaSnapshotRoutingTest} + {@code SourceTableFeedTest}
 * (slice 3). The in-proc equivalent is {@code AdapterKilloverTest} in webui-plugin-host.
 */
@Tag("integration")
class AdapterKafkaKilloverTest {

    private static final String TABLE = "prices";
    private static final String SOURCE = "src.prices";
    // A DELIBERATELY long TTL so a graceful (RELEASE-driven) failover — which happens in a few seconds — is
    // unambiguously faster than a TTL-expiry failover. The default 1s host heartbeat satisfies the
    // transport's heartbeat <= TTL/3 guard with huge slack.
    private static final Duration LEASE_TTL = Duration.ofSeconds(30);
    // The standby must take over well within this bound after a graceful kill; that is far below the TTL, so
    // reaching it proves the takeover came from the active's RELEASE record — NOT a slow TTL-expiry crash
    // recovery. Generous enough to absorb CI/broker jitter on the release → materialize → re-acquire path.
    private static final Duration MAX_GRACEFUL_FAILOVER = Duration.ofSeconds(15);
    private static final long AWAIT_SECONDS = 60;

    private final List<DefaultPluginHost> hosts = new CopyOnWriteArrayList<>();
    private final List<AutoCloseable> closeables = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        for (final DefaultPluginHost host : hosts) {
            closeQuietly(host);
        }
        // Reverse registration order: a child handle (DemandPublisher / subscription) must close BEFORE its
        // owning transport — DemandPublisher.close() writes a tombstone through the transport, which would
        // otherwise resurrect a producer on an already-closed transport.
        for (int i = closeables.size() - 1; i >= 0; i--) {
            closeQuietly(closeables.get(i));
        }
    }

    @Test
    void killingTheActiveAdapterFailsOverToTheStandbyOverKafka() {
        final String ns = "killover-" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        final String bootstrap = KafkaTestBroker.bootstrapServers();

        // Two adapter "processes": separate transports (each runs its own lease member) over one namespace.
        final KafkaTransport transportA = register(new KafkaTransport(bootstrap, ns, LEASE_TTL));
        final KafkaTransport transportB = register(new KafkaTransport(bootstrap, ns, LEASE_TTL));
        final DefaultPluginHost hostA = newHost(transportA);
        final DefaultPluginHost hostB = newHost(transportB);

        // UI side: a long-lived subscriber (from the start of the stream) + demand for the table.
        final KafkaTransport ui = register(new KafkaTransport(bootstrap, ns));
        final Recorder longLived = new Recorder();
        register(ui.subscribeRecords(TABLE, longLived));
        final DemandPublisher demand = ui.demandPublisher("ui-killover");
        register(demand);
        demand.demand(Set.of(TABLE));

        hostA.startSource(singletonSource());
        hostB.startSource(singletonSource());

        // Exactly one member wins the lease and serves; the other stands by, and data flows over Kafka.
        await(() -> oneActiveOneStandby(hostA, hostB), "one active member, one standby");
        await(() -> longLived.records.get() >= 1, "the active member published a record over Kafka");

        // Kill the active adapter GRACEFULLY: close the host FIRST (it publishes STALE and releases the
        // lease while its transport is still open), THEN its transport — otherwise this is a crash/TTL test.
        final boolean aActive = stateOf(hostA) == SupervisionState.RUNNING;
        final DefaultPluginHost active = aActive ? hostA : hostB;
        final DefaultPluginHost standby = aActive ? hostB : hostA;
        final KafkaTransport activeTransport = aActive ? transportA : transportB;
        final long killNanos = System.nanoTime();
        active.close();
        activeTransport.close();

        // The standby takes over. Two independent proofs that this is a GRACEFUL failover, not a TTL-expiry
        // crash recovery: (1) it happens well within MAX_GRACEFUL_FAILOVER, far below the 30s TTL, so the
        // standby must have acquired from the active's RELEASE record, not by waiting out the TTL; and
        // (2) the long-lived subscriber sees STALE, which the active publishes on its way out (a crashed
        // holder publishes nothing). Either alone would let a regressed kill path pass silently.
        await(() -> stateOf(standby) == SupervisionState.RUNNING, "the standby took over as active");
        final Duration failover = Duration.ofNanos(System.nanoTime() - killNanos);
        assertTrue(failover.compareTo(MAX_GRACEFUL_FAILOVER) < 0,
                "the standby took over in " + failover.toMillis() + "ms — via the RELEASE record, well below the "
                        + LEASE_TTL.toSeconds() + "s TTL (a graceful failover, not a slow crash recovery)");
        await(() -> longLived.staleSeen.get(),
                "the killed active published STALE on graceful step-down (not a TTL-expiry crash)");
        // The record fence flags the takeover at a higher epoch (the lease epoch bumped across the real
        // Kafka handoff — slices 1+2).
        await(() -> longLived.takeoverEpoch.get() > 0, "the UI saw a higher-epoch takeover after the failover");

        // Prove the new active is publishing LIVE via a subscriber SEEDED with the takeover epoch and a RESET
        // watermark — the faithful recovery path (this is exactly what SourceTableFeed does on a takeover: the
        // new holder's seqs reset below the old subscriber's lastSeq, so a plain long-lived subscriber DROPS
        // them; only a re-established subscriber sees them). It fences out the old holder's lower-epoch replay,
        // and its count keeps GROWING — proving records still flow live, not a one-shot.
        final Recorder fresh = new Recorder();
        register(ui.subscribeRecords(TABLE, Map.of(), longLived.takeoverEpoch.get(), fresh));
        await(() -> fresh.records.get() >= 1, "an epoch-seeded subscriber sees the new active's records");
        final int seen = fresh.records.get();
        await(() -> fresh.records.get() > seen, "records keep flowing live from the new active after failover");

        assertTrue(longLived.takeoverEpoch.get() > 0);
    }

    private DefaultPluginHost newHost(final KafkaTransport bus) {
        final DefaultPluginHost host = DefaultPluginHost.create(bus, simulatorRegistry());
        hosts.add(host);
        return host;
    }

    private static PluginRegistry simulatorRegistry() {
        return PluginRegistry.of(List.of(new DiscoveredPlugin(
                new MarketSimulatorPlugin().descriptor(), MarketSimulatorPlugin.class)));
    }

    private static SourceDefinition singletonSource() {
        return new SourceDefinition(SOURCE, "soliscode.market-simulator",
                Map.of("instrumentCount", "10", "ticksPerSecond", "20", "updatesPerTick", "5"),
                List.of(TableSpec.of(TABLE, List.of("symbol"))), ThrottleConfig.unlimited(), true);
    }

    private <T extends AutoCloseable> T register(final T closeable) {
        closeables.add(closeable);
        return closeable;
    }

    private static boolean oneActiveOneStandby(final DefaultPluginHost a, final DefaultPluginHost b) {
        final SupervisionState sa = stateOf(a);
        final SupervisionState sb = stateOf(b);
        return (sa == SupervisionState.RUNNING && sb == SupervisionState.STANDBY)
                || (sa == SupervisionState.STANDBY && sb == SupervisionState.RUNNING);
    }

    private static SupervisionState stateOf(final DefaultPluginHost host) {
        return host.status().stream().findFirst().map(SourceStatus::state).orElse(null);
    }

    private static void await(final BooleanSupplier condition, final String description) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("timed out waiting for: " + description);
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
    }

    private static void closeQuietly(final AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (final Exception ignored) {
            // teardown best-effort; an already-closed resource is a no-op
        }
    }

    private static final class Recorder implements RecordHandler {

        private final AtomicInteger records = new AtomicInteger();
        private final AtomicLong takeoverEpoch = new AtomicLong();
        private final AtomicBoolean staleSeen = new AtomicBoolean();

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
        public void onTakeover(final long newEpoch) {
            takeoverEpoch.accumulateAndGet(newEpoch, Math::max);
        }

        @Override
        public void onStatus(final TableStatus status) {
            if (status.state() == TableStatus.State.STALE) {
                staleSeen.set(true);
            }
        }
    }
}
