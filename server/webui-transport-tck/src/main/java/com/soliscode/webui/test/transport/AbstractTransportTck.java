/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.test.transport;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordDelta.Clear;
import com.soliscode.webui.common.record.RecordDelta.Delete;
import com.soliscode.webui.common.record.RecordDelta.Patch;
import com.soliscode.webui.common.record.RecordDelta.Upsert;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.spi.BusNotification;
import com.soliscode.webui.transport.spi.BusNotificationAction;
import com.soliscode.webui.transport.spi.NotificationPublisher;
import com.soliscode.webui.transport.spi.NotificationSubscription;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Behavioral contract every {@link Transport} implementation must satisfy (transport-spi.md
 * §Testing notes): per-key ordering, transport-assigned per-partition seq (stable under
 * concurrency), table-wide Clear, and demand union. Induced-gap / duplicate-suppression are added
 * with the Kafka impl (M4), where loss is possible — in-proc is lossless by construction.
 */
public abstract class AbstractTransportTck {

    private static final String TABLE = "table.quotes";
    private static final String GROUP = "group.test";
    // Drain liveness bounds (NOT part of any invariant under test — the assertions check seq contiguity /
    // ordering, which are timing-independent). Two guards, whichever trips first: a per-delivery
    // QUIESCENCE window (fail fast on a genuinely dead stream) and a TOTAL budget (a working-but-slow
    // stream that trickles steadily can't hang the merge gate). Both are generous because a Testcontainers
    // Kafka consumer can be badly CPU/IO-starved under full-suite load — measured as low as ~2 records/s
    // when the JVM suite and the JS build compete for one machine (issue #97). The deeper mitigation is
    // NOT to widen these further but to (a) keep the concurrent-publish volume modest — see
    // concurrentPublishesKeepPerPartitionSeqContiguous — and (b) not run the server + client gates
    // concurrently (CLAUDE.md); a fixed timeout can never be robust to unbounded contention.
    private static final long DRAIN_QUIESCENCE_NANOS = 30L * 1_000_000_000L;
    private static final long DRAIN_TOTAL_NANOS = 180L * 1_000_000_000L;

    /** Creates the suite; a subclass supplies the transport through {@link #newTransport()}. */
    public AbstractTransportTck() {
        // Each case opens and closes a transport of its own.
    }

    /**
     * A fresh transport, sharing no state with any other the suite has opened.
     *
     * @return a new transport, which the case that asked for it closes
     */
    protected abstract Transport newTransport();

    private static Upsert upsert(final String key, final long ordinal) {
        return new Upsert(RecordKey.of(key), FieldMap.builder().int64("n", ordinal).build());
    }

    private static long ordinalOf(final FieldMap fields) {
        return Objects.requireNonNull(fields.getLong("n"), "the delivered delta has lost its field n");
    }

    private record Delivery(int partition, long seq, RecordDelta delta) {
        long ordinal() {
            return switch (delta) {
                case Upsert u -> ordinalOf(u.fields());
                case Patch p -> ordinalOf(p.changed());
                default -> -1L;
            };
        }

        String key() {
            return switch (delta) {
                case Upsert u -> u.key().value();
                case Patch p -> p.key().value();
                case Delete d -> d.key().value();
                default -> "";
            };
        }
    }

    private static final class Collector implements RecordHandler {
        final BlockingQueue<Delivery> deliveries = new LinkedBlockingQueue<>();
        final BlockingQueue<Boolean> clearSignals = new LinkedBlockingQueue<>();
        final AtomicInteger clears = new AtomicInteger();

        @Override
        public void onDelta(final int partition, final long seq, final long srcTs,
                final RecordDelta delta) {
            deliveries.add(new Delivery(partition, seq, delta));
        }

        @Override
        public void onClear() {
            clears.incrementAndGet();
            clearSignals.add(Boolean.TRUE);
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
            // not exercised by lossless in-proc; asserted in the Kafka contract (M4)
        }

        @Override
        public void onStatus(final TableStatus status) {
            // recorded by status-specific tests when added
        }

        List<Delivery> drain(final int count) throws InterruptedException {
            final List<Delivery> out = new ArrayList<>();
            final long totalDeadline = System.nanoTime() + DRAIN_TOTAL_NANOS;
            for (int i = 0; i < count; i++) {
                // Fail on whichever comes first: no single delivery for the quiescence window (a genuinely
                // dead stream), or the total budget exhausted (a pathological trickle). Neither bound
                // affects the assertion — it only decides how long to wait for records that ARE coming.
                final long budget = Math.min(DRAIN_QUIESCENCE_NANOS, totalDeadline - System.nanoTime());
                final Delivery d = budget > 0 ? deliveries.poll(budget, TimeUnit.NANOSECONDS) : null;
                assertNotNull(d, "expected " + count + " deliveries, got " + out.size()
                        + " (no delivery within the " + (DRAIN_QUIESCENCE_NANOS / 1_000_000_000L)
                        + "s quiescence window, or the " + (DRAIN_TOTAL_NANOS / 1_000_000_000L)
                        + "s total budget was exhausted — the stream stalled, not a contract failure)");
                out.add(d);
            }
            return out;
        }

        void awaitClears(final int count) throws InterruptedException {
            for (int i = 0; i < count; i++) {
                assertNotNull(clearSignals.poll(5, TimeUnit.SECONDS), "expected " + count + " clears");
            }
        }
    }

    @Test
    void perKeyOrderingPreservedAndSeqAssignedPerPartition() throws Exception {
        try (Transport t = newTransport()) {
            final Collector c = new Collector();
            t.subscribeRecords(TABLE, c);
            final RecordPublisher pub = t.recordPublisher(TABLE);
            pub.publish(upsert("AAPL", 0), 1);
            pub.publish(upsert("MSFT", 0), 2);
            pub.publish(new Patch(RecordKey.of("AAPL"), FieldMap.builder().int64("n", 1).build()), 3);
            pub.publish(upsert("MSFT", 1), 4);
            pub.publish(upsert("AAPL", 2), 5);

            final List<Delivery> all = c.drain(5);
            assertEquals(List.of(0L, 1L, 2L), ordinals(all, "AAPL"));
            assertEquals(List.of(0L, 1L), ordinals(all, "MSFT"));
            assertPerPartitionSeqStrictlyIncreasing(all);
            assertEquals(1, distinctPartitions(all, "AAPL"), "a key maps to one partition");
        }
    }

    @Test
    void clearIsDeliveredTableWide() throws Exception {
        try (Transport t = newTransport()) {
            final Collector c = new Collector();
            t.subscribeRecords(TABLE, c);
            final RecordPublisher pub = t.recordPublisher(TABLE);
            pub.publish(new RecordDelta.Clear(), 1);
            // Clear has no per-partition seq; it resets all consumers. Delivery is synchronous for
            // in-proc and asynchronous over Kafka, so await the signal rather than reading instantly.
            c.awaitClears(1);
            assertEquals(1, c.clears.get());
            assertEquals(0, c.deliveries.size());
        }
    }

    @Test
    void deleteIsDeliveredAsDelta() throws Exception {
        try (Transport t = newTransport()) {
            final Collector c = new Collector();
            t.subscribeRecords(TABLE, c);
            final RecordPublisher pub = t.recordPublisher(TABLE);
            pub.publish(new Delete(RecordKey.of("AAPL")), 1);
            final Delivery d = c.drain(1).get(0);
            assertInstanceOf(Delete.class, d.delta());
            assertEquals("AAPL", d.key());
        }
    }

    @Test
    void notificationStreamFansOutToSubscribersAndStopsOnClose() throws Exception {
        try (Transport t = newTransport()) {
            final BlockingQueue<BusNotification> a = new LinkedBlockingQueue<>();
            final BlockingQueue<BusNotification> b = new LinkedBlockingQueue<>();
            // Two UI instances each subscribe — each independently receives every notification (fan-out).
            t.subscribeNotifications("ui-a", GROUP, a::add);
            final NotificationSubscription subB = t.subscribeNotifications("ui-b", GROUP, b::add);

            final NotificationPublisher pub = t.notificationPublisher(GROUP);
            pub.publish(new BusNotification("n1", "src.x", "WARNING", "Fill", "AAPL x100",
                    "notification.fill",
                    List.of(new BusNotificationAction("open-panel", "View", "panel.blotter")), 42L));

            final BusNotification gotA = a.poll(5, TimeUnit.SECONDS);
            final BusNotification gotB = b.poll(5, TimeUnit.SECONDS);
            assertNotNull(gotA, "ui-a received the notification");
            assertNotNull(gotB, "ui-b received the notification (fan-out)");
            assertEquals("n1", gotA.id());
            assertEquals("src.x", gotA.sourceId());
            assertEquals("WARNING", gotA.severity());
            assertEquals("notification.fill", gotA.eventClass());
            assertEquals(1, gotA.actions().size());
            assertEquals("panel.blotter", gotA.actions().get(0).target());

            // After ui-b unsubscribes, only ui-a receives the next notification.
            subB.close();
            pub.publish(new BusNotification("n2", "src.x", "INFO", "Update", "",
                    "notification.fill", List.of(), 43L));
            final BusNotification secondA = a.poll(5, TimeUnit.SECONDS);
            assertNotNull(secondA, "ui-a received the second notification");
            assertEquals("n2", secondA.id());
            assertNull(b.poll(1, TimeUnit.SECONDS), "a closed subscription receives nothing");
        }
    }

    @Test
    void concurrentPublishesKeepPerPartitionSeqContiguous() throws Exception {
        // 4-way concurrency is the stressor for the per-partition seq-assignment race; the per-thread
        // depth is kept modest (a correct atomic seq never races at any depth, and a broken one shows up
        // readily at this volume) so the total delivery footprint stays small enough to complete under a
        // contended Testcontainers Kafka broker (issue #97).
        final int threads = 4;
        final int perThread = 50;
        try (Transport t = newTransport()) {
            final Collector c = new Collector();
            t.subscribeRecords(TABLE, c);
            final RecordPublisher pub = t.recordPublisher(TABLE);

            final CountDownLatch start = new CountDownLatch(1);
            final List<Thread> workers = new ArrayList<>();
            for (int w = 0; w < threads; w++) {
                final String key = "k" + w;
                final Thread thread = new Thread(() -> {
                    awaitQuietly(start);
                    for (int i = 0; i < perThread; i++) {
                        pub.publish(upsert(key, i), 1);
                    }
                });
                workers.add(thread);
                thread.start();
            }
            start.countDown();
            for (final Thread thread : workers) {
                thread.join(10_000);
            }

            final List<Delivery> all = c.drain(threads * perThread);
            // Each key's ordinals arrive in publish order.
            for (int w = 0; w < threads; w++) {
                final List<Long> expected = new ArrayList<>();
                for (long i = 0; i < perThread; i++) {
                    expected.add(i);
                }
                assertEquals(expected, ordinals(all, "k" + w), "order for k" + w);
            }
            // Per partition the seq is contiguous 1..n with no gaps or duplicates (no races).
            for (final var entry : seqsByPartition(all).entrySet()) {
                final List<Long> seqs = new ArrayList<>(entry.getValue());
                seqs.sort(Long::compareTo);
                for (int i = 0; i < seqs.size(); i++) {
                    assertEquals((long) (i + 1), seqs.get(i),
                            "contiguous seq in partition " + entry.getKey());
                }
            }
        }
    }

    @Test
    void demandUnionsAcrossUiServers() {
        try (Transport t = newTransport()) {
            t.demandPublisher("ui-1").demand(Set.of("table.a", "table.b"));
            t.demandPublisher("ui-2").demand(Set.of("table.b", "table.c"));
            // demandView() is synchronous in-proc but eventually-consistent over Kafka (a compacted
            // topic materialized by a background consumer), so await convergence rather than read instantly
            // — same spirit as awaiting Clears above. The plugin host's DemandRouter likewise polls.
            awaitDemand(t, Set.of("table.a", "table.b", "table.c"));
        }
    }

    private static void awaitDemand(final Transport t, final Set<String> expected) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (expected.equals(t.demandView().demandedTables())) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
        assertEquals(expected, t.demandView().demandedTables(), "demand union did not converge");
    }

    @Test
    void snapshotPlusPostWatermarkDeltasReconstructTheFinalState() throws Exception {
        try (Transport t = newTransport()) {
            // Adapter side: a stream-built last-value cache (as the plugin host keeps), fed by tapping
            // the stream; the snapshot provider serves its rows and the transport stamps the watermark.
            final LastValueCache cache = new LastValueCache();
            t.subscribeRecords(TABLE, cache);
            t.snapshotServer(TABLE, request -> cache.rows(TABLE));
            final RecordPublisher pub = t.recordPublisher(TABLE);

            // Oracle: replay every delta to get the authoritative final state.
            final Map<String, FieldMap> oracle = new HashMap<>();

            // Phase 1 — these updates land in the snapshot (spread across partitions; some keys twice).
            final List<RecordDelta> phase1 = new ArrayList<>();
            for (int k = 0; k < 8; k++) {
                phase1.add(upsert("k" + k, k));
            }
            for (int k = 0; k < 4; k++) {
                phase1.add(new Patch(RecordKey.of("k" + k), FieldMap.builder().int64("n", 50 + k).build()));
            }
            for (final RecordDelta delta : phase1) {
                pub.publish(delta, 1);
                apply(oracle, delta);
            }
            cache.awaitIngested(phase1.size());

            final SnapshotResponse snap = t.requestSnapshot(GROUP, TABLE, new SnapshotRequest())
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertFalse(snap.truncated(), "row set is not size-capped");

            // Phase 2 — published after the snapshot; only these should reach a watermark subscriber.
            final Collector post = new Collector();
            t.subscribeRecords(TABLE, snap.highWaterSeqByPartition(), post);
            final List<RecordDelta> phase2 = List.of(
                    new Patch(RecordKey.of("k0"), FieldMap.builder().int64("n", 100).build()),
                    upsert("k8", 8),
                    new Delete(RecordKey.of("k2")),
                    upsert("k3", 200),
                    new Patch(RecordKey.of("k5"), FieldMap.builder().int64("n", 105).build()));
            for (final RecordDelta delta : phase2) {
                pub.publish(delta, 1);
                apply(oracle, delta);
            }

            final List<Delivery> delivered = post.drain(phase2.size());

            // snapshot rows ⊕ post-watermark deltas ≡ replay of everything (transport-spi.md §Snapshots #3).
            final Map<String, FieldMap> reconstructed = rowsToState(snap.rows());
            for (final Delivery d : delivered) {
                apply(reconstructed, d.delta());
            }
            assertEquals(oracle, reconstructed);
        }
    }

    @Test
    void requestSnapshotFailsWhenNoProviderRegistered() {
        try (Transport t = newTransport()) {
            final ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> t.requestSnapshot(GROUP, TABLE, new SnapshotRequest())
                            .toCompletableFuture().get(10, TimeUnit.SECONDS));
            assertInstanceOf(noProviderCause(), ex.getCause());
        }
    }

    /**
     * The exception a no-provider {@code requestSnapshot} completes with. A local transport (in-proc) knows
     * synchronously that no provider is registered and fails fast with {@link IllegalStateException}; a wire
     * transport (Kafka) cannot distinguish "no provider" from "a provider that never answers", so it fails
     * closed with a {@link java.util.concurrent.TimeoutException}. Subclasses override to match.
     *
     * @return the expected cause of the failed request
     */
    protected Class<? extends Throwable> noProviderCause() {
        return IllegalStateException.class;
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static List<Long> ordinals(final List<Delivery> all, final String key) {
        return all.stream().filter(d -> d.key().equals(key)).map(Delivery::ordinal).toList();
    }

    private static long distinctPartitions(final List<Delivery> all, final String key) {
        return all.stream().filter(d -> d.key().equals(key)).map(Delivery::partition).distinct().count();
    }

    private static Map<Integer, List<Long>> seqsByPartition(final List<Delivery> all) {
        final Map<Integer, List<Long>> byPartition = new LinkedHashMap<>();
        for (final Delivery d : all) {
            byPartition.computeIfAbsent(d.partition(), k -> new ArrayList<>()).add(d.seq());
        }
        return byPartition;
    }

    private static void assertPerPartitionSeqStrictlyIncreasing(final List<Delivery> all) {
        final Map<Integer, Long> last = new LinkedHashMap<>();
        for (final Delivery d : all) {
            final Long prev = last.put(d.partition(), d.seq());
            if (prev != null) {
                assertEquals(true, d.seq() > prev, "seq must increase within partition " + d.partition());
            }
        }
    }

    /** Applies a delta to a keyed last-value state (Upsert replaces, Patch merges, Delete/Clear remove). */
    private static void apply(final Map<String, FieldMap> state, final RecordDelta delta) {
        switch (delta) {
            case Upsert u -> state.put(u.key().value(), u.fields());
            case Patch p -> state.merge(p.key().value(), p.changed(), FieldMap::merge);
            case Delete d -> state.remove(d.key().value());
            case Clear ignored -> state.clear();
        }
    }

    private static Map<String, FieldMap> rowsToState(final List<TableRecord> rows) {
        final Map<String, FieldMap> state = new HashMap<>();
        for (final TableRecord row : rows) {
            state.put(row.key().value(), row.fields());
        }
        return state;
    }

    /**
     * Adapter-side stream-built last-value cache: applies the delta stream and serves the current rows
     * as a snapshot. Access is synchronized so the test thread reading {@link #rows} sees a consistent
     * view of what the (possibly async) delivery thread has applied.
     */
    private static final class LastValueCache implements RecordHandler {
        private final Map<String, FieldMap> state = new HashMap<>();
        private final BlockingQueue<Boolean> ingested = new LinkedBlockingQueue<>();

        @Override
        public synchronized void onDelta(final int partition, final long seq, final long srcTs,
                final RecordDelta delta) {
            apply(state, delta);
            ingested.add(Boolean.TRUE);
        }

        @Override
        public synchronized void onClear() {
            state.clear();
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
            // a stream-built cache tolerates gaps; the watermark is what reconciliation relies on
        }

        @Override
        public void onStatus(final TableStatus status) {
            // not exercised here
        }

        synchronized List<TableRecord> rows(final String tableId) {
            final List<TableRecord> out = new ArrayList<>(state.size());
            for (final Map.Entry<String, FieldMap> entry : state.entrySet()) {
                out.add(new TableRecord(tableId, RecordKey.of(entry.getKey()), 0L, 0L, entry.getValue()));
            }
            return out;
        }

        void awaitIngested(final int count) throws InterruptedException {
            for (int i = 0; i < count; i++) {
                assertNotNull(ingested.poll(5, TimeUnit.SECONDS), "cache did not ingest " + count + " records");
            }
        }
    }
}
