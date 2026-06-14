package com.soliscode.webui.transport.contract;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.TableSchema;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Behavioral contract every {@link Transport} implementation must satisfy (transport-spi.md
 * §Testing notes). Run by each implementation by extending this and supplying {@link #newTransport}.
 * Covers per-key ordering, transport-assigned per-partition seq, snapshot watermark, and demand
 * union. Induced-gap / duplicate-suppression are added with the Kafka impl (M4), where loss is
 * possible — the in-proc transport is lossless by construction.
 */
public abstract class AbstractTransportContractTest {

    private static final String TABLE = "table.quotes";

    protected abstract Transport newTransport();

    private static FieldMap n(final long ordinal) {
        return FieldMap.builder().int64("n", ordinal).build();
    }

    private record Delivery(int partition, TableRecord record) {}

    private static final class Collector implements RecordHandler {
        final BlockingQueue<Delivery> deliveries = new LinkedBlockingQueue<>();
        final List<TableStatus> statuses = new CopyOnWriteArrayList<>();

        @Override
        public void onRecord(final int partition, final TableRecord r) {
            deliveries.add(new Delivery(partition, r));
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
            // not exercised by lossless in-proc; asserted in the Kafka contract (M4)
        }

        @Override
        public void onStatus(final TableStatus status) {
            statuses.add(status);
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
    }

    @Test
    void perKeyOrderingPreservedAndSeqAssignedPerPartition() throws Exception {
        try (Transport t = newTransport()) {
            final Collector c = new Collector();
            t.subscribeRecords(TABLE, c);
            final RecordPublisher pub = t.recordPublisher(TABLE);
            // Interleave two keys; each key's ordinals must arrive in publish order.
            pub.publish(RecordKey.of("AAPL"), n(1), 1);
            pub.publish(RecordKey.of("MSFT"), n(1), 2);
            pub.publish(RecordKey.of("AAPL"), n(2), 3);
            pub.publish(RecordKey.of("MSFT"), n(2), 4);
            pub.publish(RecordKey.of("AAPL"), n(3), 5);

            final List<Delivery> all = c.drain(5);

            assertEquals(List.of(1L, 2L, 3L), ordinalsFor(all, "AAPL"), "AAPL order");
            assertEquals(List.of(1L, 2L), ordinalsFor(all, "MSFT"), "MSFT order");

            // Within each partition the transport-assigned seq is strictly increasing.
            for (final var byPartition : groupSeqsByPartition(all).entrySet()) {
                final List<Long> seqs = byPartition.getValue();
                for (int i = 1; i < seqs.size(); i++) {
                    assertEquals(true, seqs.get(i) > seqs.get(i - 1),
                            "seq must increase within partition " + byPartition.getKey());
                }
            }
            // A given key always lands on one partition.
            assertEquals(1, all.stream().filter(d -> key(d).equals("AAPL"))
                    .map(Delivery::partition).distinct().count());
        }
    }

    @Test
    void snapshotCarriesHighWaterWatermark() throws Exception {
        try (Transport t = newTransport()) {
            t.snapshotServer(TABLE, req -> new SnapshotResponse(
                    new TableSchema(List.of()),
                    List.of(new TableRecord(TABLE, RecordKey.of("AAPL"), 5, 5, n(5)),
                            new TableRecord(TABLE, RecordKey.of("MSFT"), 7, 7, n(7))),
                    Map.of(0, 5L, 1, 7L),
                    false));

            final SnapshotResponse snap =
                    t.requestSnapshot(TABLE, SnapshotRequest.all()).toCompletableFuture().get();
            assertEquals(2, snap.rows().size());
            assertEquals(Map.of(0, 5L, 1, 7L), snap.highWaterSeqByPartition());
            assertFalse(snap.truncated());
        }
    }

    @Test
    void demandUnionsAcrossUiServers() throws Exception {
        try (Transport t = newTransport()) {
            t.demandPublisher("ui-1").demand(Set.of("table.a", "table.b"));
            t.demandPublisher("ui-2").demand(Set.of("table.b", "table.c"));
            assertEquals(Set.of("table.a", "table.b", "table.c"), t.demandView().demandedTables());
        }
    }

    private static String key(final Delivery d) {
        return d.record().key().value();
    }

    private static List<Long> ordinalsFor(final List<Delivery> deliveries, final String key) {
        return deliveries.stream()
                .filter(d -> key(d).equals(key))
                .map(d -> d.record().fields().getLong("n"))
                .toList();
    }

    private static Map<Integer, List<Long>> groupSeqsByPartition(final List<Delivery> deliveries) {
        final Map<Integer, List<Long>> byPartition = new java.util.LinkedHashMap<>();
        for (final Delivery d : deliveries) {
            byPartition.computeIfAbsent(d.partition(), k -> new ArrayList<>()).add(d.record().seq());
        }
        return byPartition;
    }
}
