package com.soliscode.webui.transport.contract;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordDelta.Delete;
import com.soliscode.webui.common.record.RecordDelta.Patch;
import com.soliscode.webui.common.record.RecordDelta.Upsert;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Behavioral contract every {@link Transport} implementation must satisfy (transport-spi.md
 * §Testing notes): per-key ordering, transport-assigned per-partition seq (stable under
 * concurrency), table-wide Clear, and demand union. Induced-gap / duplicate-suppression are added
 * with the Kafka impl (M4), where loss is possible — in-proc is lossless by construction.
 */
public abstract class AbstractTransportContractTest {

    private static final String TABLE = "table.quotes";

    protected abstract Transport newTransport();

    private static Upsert upsert(final String key, final long ordinal) {
        return new Upsert(RecordKey.of(key), FieldMap.builder().int64("n", ordinal).build());
    }

    private record Delivery(int partition, long seq, RecordDelta delta) {
        long ordinal() {
            return switch (delta) {
                case Upsert u -> u.fields().getLong("n");
                case Patch p -> p.changed().getLong("n");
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
            for (int i = 0; i < count; i++) {
                final Delivery d = deliveries.poll(5, TimeUnit.SECONDS);
                assertNotNull(d, "expected " + count + " deliveries, got " + out.size());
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
    void concurrentPublishesKeepPerPartitionSeqContiguous() throws Exception {
        final int threads = 4;
        final int perThread = 100;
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
            assertEquals(Set.of("table.a", "table.b", "table.c"), t.demandView().demandedTables());
        }
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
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
}
