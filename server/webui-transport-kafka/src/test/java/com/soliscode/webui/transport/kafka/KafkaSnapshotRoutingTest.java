package com.soliscode.webui.transport.kafka;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-process snapshot routing (issue #44 slice 3): a provider registered on one transport serves a
 * requester on a <em>separate</em> transport over the {@code swp.snap.req/resp} topics — the case the
 * single-instance contract test cannot cover. Proves rows + watermark round-trip, epoch fencing rejects a
 * superseded holder, and a multi-chunk snapshot reassembles in order. Both transports share a namespace
 * (so their topics match) but have distinct reply identities.
 */
@Tag("integration")
class KafkaSnapshotRoutingTest {

    private static final String TABLE = "table.routed";
    private static final String GROUP = "grp";

    private static KafkaTransport newTransport(final String namespace, final String serverId,
            final Duration snapshotTimeout) {
        return new KafkaTransport(KafkaTestBroker.bootstrapServers(), namespace, Duration.ofSeconds(15),
                serverId, snapshotTimeout);
    }

    private static String namespace() {
        return "ns" + UUID.randomUUID().toString().replace("-", "");
    }

    private static TableRecord row(final String key, final long ordinal) {
        return new TableRecord(TABLE, RecordKey.of(key), 0L, 0L,
                FieldMap.builder().int64("n", ordinal).build());
    }

    @Test
    void snapshotRoutesFromAProviderOnAnotherTransport() throws Exception {
        final String ns = namespace();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(8));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(8))) {
            final List<TableRecord> served = List.of(row("a", 1), row("b", 2), row("c", 3));
            adapter.snapshotServer(TABLE, 7L, request -> served); // tenure epoch 7

            final SnapshotResponse resp = ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest(7L))
                    .toCompletableFuture().get(15, TimeUnit.SECONDS);

            assertEquals(7L, resp.leaseEpoch(), "the serving tenure's epoch rides back on the response");
            assertEquals(Map.of("a", 1L, "b", 2L, "c", 3L), state(resp),
                    "every served row must route across the process boundary");
        }
    }

    @Test
    void unfencedRequestAcceptsAnUnfencedProvider() throws Exception {
        final String ns = namespace();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(8));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(8))) {
            adapter.snapshotServer(TABLE, 0L, request -> List.of(row("a", 1))); // epoch 0 = unfenced

            final SnapshotResponse resp = ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest())
                    .toCompletableFuture().get(15, TimeUnit.SECONDS);

            assertEquals(0L, resp.leaseEpoch());
            assertEquals(Map.of("a", 1L), state(resp));
        }
    }

    @Test
    void fencesASupersededHolderWhoseEpochIsBelowTheRequest() {
        final String ns = namespace();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(3));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(3))) {
            adapter.snapshotServer(TABLE, 3L, request -> List.of(row("a", 1))); // stale holder, epoch 3

            // The requester expects epoch 5: the epoch-3 holder must NOT answer, so the request times out.
            final ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest(5L))
                            .toCompletableFuture().get(15, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, ex.getCause(),
                    "a superseded holder is fenced; the request fails closed via timeout");
        }
    }

    @Test
    void noProviderTimesOut() {
        final String ns = namespace();
        try (KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(3))) {
            final ExecutionException ex = assertThrows(ExecutionException.class,
                    () -> ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest())
                            .toCompletableFuture().get(15, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, ex.getCause());
        }
    }

    @Test
    void aMultiChunkSnapshotReassemblesInOrder() throws Exception {
        final String ns = namespace();
        try (KafkaTransport adapter = newTransport(ns, "ui-adapter", Duration.ofSeconds(20));
                KafkaTransport ui = newTransport(ns, "ui-client", Duration.ofSeconds(20))) {
            final int count = 2_500; // > SNAPSHOT_CHUNK_ROWS (1000): three chunks
            final List<TableRecord> served = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                served.add(row("k" + i, i));
            }
            adapter.snapshotServer(TABLE, 1L, request -> served);

            final SnapshotResponse resp = ui.requestSnapshot(GROUP, TABLE, new SnapshotRequest(1L))
                    .toCompletableFuture().get(30, TimeUnit.SECONDS);

            assertEquals(count, resp.rows().size(), "every row across all chunks must be delivered");
            final Map<String, Long> reassembled = state(resp);
            assertEquals(count, reassembled.size(), "no key may be dropped or duplicated");
            assertEquals(0L, reassembled.get("k0"));
            assertEquals((long) (count - 1), reassembled.get("k" + (count - 1)));
            assertTrue(resp.highWaterSeqByPartition().size() >= 1, "the terminal chunk carries a watermark");
        }
    }

    private static Map<String, Long> state(final SnapshotResponse resp) {
        final Map<String, Long> state = new HashMap<>();
        for (final TableRecord row : resp.rows()) {
            state.put(row.key().value(), row.fields().getLong("n"));
        }
        return state;
    }
}
