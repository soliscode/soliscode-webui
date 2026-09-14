package com.soliscode.webui.plugin.host.ingest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Ingest bridge ⊕ snapshot cache, end-to-end over the in-proc bus (no Kafka). */
class SourceIngestBridgeTest {

    private static final String TABLE = "table.quotes";
    private static final String GROUP = "group.test";

    private static FieldMap n(final long value) {
        return FieldMap.builder().int64("n", value).build();
    }

    @Test
    void normalizesCallbacksToDeltasAndCacheServesTheSnapshot() throws Exception {
        try (Transport transport = new InProcTransport()) {
            final LastValueCache cache = new LastValueCache();
            final SourceIngestBridge bridge =
                    new SourceIngestBridge(TABLE, cache, transport.recordPublisher(TABLE));
            transport.snapshotServer(TABLE, request -> cache.rows(TABLE));

            final Collector collector = new Collector();
            transport.subscribeRecords(TABLE, collector);

            bridge.onRecord(RecordKey.of("a"), n(1));
            bridge.onRecord(RecordKey.of("b"), n(2));
            bridge.onPatch(RecordKey.of("a"), n(10));
            bridge.onDelete(RecordKey.of("b"));

            // In-proc delivers synchronously, so the four normalized deltas are already here, in order.
            assertEquals(4, collector.deltas.size());
            assertInstanceOf(RecordDelta.Upsert.class, collector.deltas.get(0));
            assertInstanceOf(RecordDelta.Patch.class, collector.deltas.get(2));
            assertInstanceOf(RecordDelta.Delete.class, collector.deltas.get(3));

            // The cache-backed snapshot reflects the final state: a→n=10, b deleted.
            final SnapshotResponse snapshot = transport.requestSnapshot(GROUP, TABLE, new SnapshotRequest())
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(1, snapshot.rows().size());
            final TableRecord row = snapshot.rows().get(0);
            assertEquals("a", row.key().value());
            assertEquals(10L, row.fields().getLong("n"));
        }
    }

    @Test
    void clearPublishesClearAndEmptiesTheCache() throws Exception {
        try (Transport transport = new InProcTransport()) {
            final LastValueCache cache = new LastValueCache();
            final SourceIngestBridge bridge =
                    new SourceIngestBridge(TABLE, cache, transport.recordPublisher(TABLE));
            transport.snapshotServer(TABLE, request -> cache.rows(TABLE));
            final Collector collector = new Collector();
            transport.subscribeRecords(TABLE, collector);

            bridge.onRecord(RecordKey.of("a"), n(1));
            bridge.onClear();

            assertTrue(collector.cleared);
            final SnapshotResponse snapshot = transport.requestSnapshot(GROUP, TABLE, new SnapshotRequest())
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(snapshot.rows().isEmpty(), "Clear emptied the cache");
        }
    }

    @Test
    void aDetachedBridgeDropsEveryCallback() throws Exception {
        try (Transport transport = new InProcTransport()) {
            final LastValueCache cache = new LastValueCache();
            final SourceIngestBridge bridge =
                    new SourceIngestBridge(TABLE, cache, transport.recordPublisher(TABLE));
            transport.snapshotServer(TABLE, request -> cache.rows(TABLE));
            final Collector collector = new Collector();
            transport.subscribeRecords(TABLE, collector);

            bridge.onRecord(RecordKey.of("a"), n(1));
            bridge.detach();
            bridge.onRecord(RecordKey.of("b"), n(2));   // dropped — the bound instance left service
            bridge.onClear();                           // dropped too

            assertEquals(1, collector.deltas.size(), "only the pre-detach record reached the bus");
            assertFalse(collector.cleared, "the post-detach Clear was fenced");
            final SnapshotResponse snapshot = transport.requestSnapshot(GROUP, TABLE, new SnapshotRequest())
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(1, snapshot.rows().size(), "the cache reflects only the pre-detach record");
            assertEquals("a", snapshot.rows().get(0).key().value());
        }
    }

    @Test
    void cacheStaysConsistentWithThePublishedStreamUnderConcurrentEmitsAndClears() throws Exception {
        try (Transport transport = new InProcTransport()) {
            final LastValueCache cache = new LastValueCache();
            final SourceIngestBridge bridge =
                    new SourceIngestBridge(TABLE, cache, transport.recordPublisher(TABLE));
            final OrderedCollector published = new OrderedCollector();
            transport.subscribeRecords(TABLE, published);

            final int threadCount = 4;
            final int opsPerThread = 250;
            final Thread[] workers = new Thread[threadCount];
            for (int t = 0; t < threadCount; t++) {
                final int seed = t;
                workers[t] = new Thread(() -> {
                    final Random rnd = new Random(seed);
                    for (int i = 0; i < opsPerThread; i++) {
                        final RecordKey key = RecordKey.of("k" + rnd.nextInt(8));
                        switch (rnd.nextInt(10)) {
                            case 0 -> bridge.onClear();
                            case 1 -> bridge.onDelete(key);
                            case 2, 3 -> bridge.onPatch(key, n(rnd.nextInt(1000)));
                            default -> bridge.onRecord(key, n(rnd.nextInt(1000)));
                        }
                    }
                });
            }
            for (final Thread worker : workers) {
                worker.start();
            }
            for (final Thread worker : workers) {
                worker.join();
            }

            // The cache must equal a replay of exactly what was published, in published order — which
            // holds for any interleaving only because emit() is a serialized cache+publish barrier.
            final LastValueCache replay = new LastValueCache();
            for (final RecordDelta delta : published.snapshot()) {
                replay.apply(delta);
            }
            assertEquals(asMap(replay.rows(TABLE)), asMap(cache.rows(TABLE)),
                    "cache is consistent with the published delta stream");
        }
    }

    private static Map<String, FieldMap> asMap(final List<TableRecord> rows) {
        final Map<String, FieldMap> map = new HashMap<>();
        for (final TableRecord row : rows) {
            map.put(row.key().value(), row.fields());
        }
        return map;
    }

    private static final class OrderedCollector implements RecordHandler {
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
            // not exercised here
        }

        @Override
        public void onStatus(final TableStatus status) {
            // not exercised here
        }

        List<RecordDelta> snapshot() {
            return new ArrayList<>(deltas);
        }
    }

    @Test
    void stampsTheTenureLeaseEpochOnPublishedRecords() {
        final CapturingPublisher fenced = new CapturingPublisher();
        new SourceIngestBridge(TABLE, new LastValueCache(), fenced, new Object(), 7L)
                .onRecord(RecordKey.of("a"), n(1));
        assertEquals(7L, fenced.lastEpoch, "a singleton tenure stamps its lease epoch on every record (#44)");

        final CapturingPublisher unfenced = new CapturingPublisher();
        new SourceIngestBridge(TABLE, new LastValueCache(), unfenced).onRecord(RecordKey.of("b"), n(2));
        assertEquals(0L, unfenced.lastEpoch, "a non-singleton source publishes unfenced (epoch 0)");
    }

    private static final class CapturingPublisher implements RecordPublisher {
        volatile long lastEpoch = -1L;

        @Override
        public void publish(final RecordDelta delta, final long srcTimestampMicros) {
            publish(delta, srcTimestampMicros, 0L);
        }

        @Override
        public void publish(final RecordDelta delta, final long srcTimestampMicros, final long leaseEpoch) {
            lastEpoch = leaseEpoch;
        }

        @Override
        public void status(final TableStatus status) {
            // unused
        }

        @Override
        public void close() {
            // unused
        }
    }

    private static final class Collector implements RecordHandler {
        private final List<RecordDelta> deltas = new ArrayList<>();
        private volatile boolean cleared;

        @Override
        public void onDelta(final int partition, final long seq, final long srcTs, final RecordDelta delta) {
            deltas.add(delta);
        }

        @Override
        public void onClear() {
            cleared = true;
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
            // not exercised here
        }

        @Override
        public void onStatus(final TableStatus status) {
            // not exercised here
        }
    }

    /**
     * A PATCH can insert, so an insert-shaped one must carry the param columns like an upsert.
     *
     * <p>{@link LastValueCache} applies a patch with {@code Map.merge}, which creates the row when the
     * key is absent — so exempting every patch (as an earlier version did, on the reasoning that "a
     * patch reaches an existing row") left the identical leak open through a different delta. A patch
     * onto a row already held stays exempt: that row was attributed when it arrived.
     */
    @Test
    void anInsertShapedPatchWithoutItsParamColumnIsDropped() {
        final LastValueCache scopedCache = new LastValueCache();
        final SourceIngestBridge scoped = new SourceIngestBridge("files", scopedCache,
                new CapturingPublisher(), new Object(), 0L, List.of("dir"));

        // No row held for this key, so the patch would INSERT one — and it carries no `dir`.
        scoped.onPatch(RecordKey.of("k1"), FieldMap.builder().put("name", "orphan").build());
        assertEquals(0, scopedCache.size(), "an insert-shaped patch must not create an orphan row");

        // With the row attributed first, a later patch carrying only `name` is legitimate.
        scoped.onRecord(RecordKey.of("k1"), FieldMap.builder().put("dir", "/home").build());
        scoped.onPatch(RecordKey.of("k1"), FieldMap.builder().put("name", "real").build());
        assertEquals(1, scopedCache.size());
        assertEquals("real", scopedCache.rows("files").get(0).fields().getString("name"));
        assertEquals("/home", scopedCache.rows("files").get(0).fields().getString("dir"));
    }
}
