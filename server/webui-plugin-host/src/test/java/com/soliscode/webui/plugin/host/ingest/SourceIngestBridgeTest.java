package com.soliscode.webui.plugin.host.ingest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
