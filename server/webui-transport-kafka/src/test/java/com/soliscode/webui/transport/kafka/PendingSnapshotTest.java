/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.bus.generated.v1.BusSnapshotChunk;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.kafka.KafkaTransport.PendingSnapshot;
import com.soliscode.webui.transport.spi.SnapshotResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deterministic coverage of {@link PendingSnapshot#accept} — the chunk-reassembly logic (issue #44 slice 3)
 * whose gap / epoch-relock / serve-dedup paths are impractical to induce over a real broker. Chunks are
 * built through the real {@link BusSnapshotCodec} encode/decode round-trip.
 */
class PendingSnapshotTest {

    private static final String TABLE = "table.routed";

    private static BusSnapshotChunk chunk(final String serveId, final long seq, final boolean last,
            final long epoch, final boolean error, final List<TableRecord> rows,
            final Map<Integer, Long> highWater) {
        return BusSnapshotCodec.decode(
                BusSnapshotCodec.encode("corr", serveId, seq, rows, last, highWater, epoch, error, ""));
    }

    private static TableRecord row(final String key, final long ordinal) {
        return new TableRecord(TABLE, RecordKey.of(key), 0L, 0L,
                FieldMap.builder().int64("n", ordinal).build());
    }

    @Test
    void reassemblesAllChunksInOrder() throws Exception {
        final PendingSnapshot pending = new PendingSnapshot(TABLE, 0L);
        assertFalse(pending.accept(chunk("s", 0, false, 1, false, List.of(row("a", 1)), Map.of())));
        assertTrue(pending.accept(chunk("s", 1, true, 1, false, List.of(row("b", 2)), Map.of(0, 9L))));

        final SnapshotResponse resp = pending.future.get();
        assertEquals(2, resp.rows().size());
        assertEquals(1L, resp.leaseEpoch());
        assertEquals(Map.of(0, 9L), resp.highWaterSeqByPartition());
    }

    @Test
    void aDroppedChunkFailsClosedRatherThanCompletingPartial() {
        final PendingSnapshot pending = new PendingSnapshot(TABLE, 0L);
        assertFalse(pending.accept(chunk("s", 0, false, 1, false, List.of(row("a", 1)), Map.of())));
        // seq 1 was lost; the terminal seq 2 arrives — a gap, so fail (never silently complete a partial).
        assertTrue(pending.accept(chunk("s", 2, true, 1, false, List.of(row("c", 3)), Map.of(0, 9L))));

        assertTrue(pending.future.isCompletedExceptionally());
        final ExecutionException ex = assertThrows(ExecutionException.class, () -> pending.future.get());
        assertInstanceOf(IllegalStateException.class, ex.getCause());
    }

    @Test
    void ignoresADuplicateChunkRatherThanFailingItAsAGap() throws Exception {
        final PendingSnapshot pending = new PendingSnapshot(TABLE, 0L);
        assertFalse(pending.accept(chunk("s", 0, false, 1, false, List.of(row("a", 1)), Map.of())));
        // An at-least-once redelivery of seq 0 must be ignored (a duplicate, not a gap) — not fail the request.
        assertFalse(pending.accept(chunk("s", 0, false, 1, false, List.of(row("a", 1)), Map.of())));
        assertFalse(pending.future.isDone());
        assertTrue(pending.accept(chunk("s", 1, true, 1, false, List.of(row("b", 2)), Map.of(0, 9L))));
        assertEquals(2, pending.future.get().rows().size(), "the duplicate did not double-count rows");
    }

    @Test
    void dropsAResponderBelowTheExpectedEpoch() {
        final PendingSnapshot pending = new PendingSnapshot(TABLE, 5L);
        assertFalse(pending.accept(chunk("stale", 0, true, 3, false, List.of(row("a", 1)), Map.of())));
        assertFalse(pending.future.isDone(), "a lower-epoch responder must not complete the request");
    }

    @Test
    void aHigherEpochServeResetsAndRelocks() throws Exception {
        final PendingSnapshot pending = new PendingSnapshot(TABLE, 0L);
        // Serve A (epoch 1) delivers a non-terminal chunk, then a higher-epoch serve B supersedes it.
        assertFalse(pending.accept(chunk("A", 0, false, 1, false, List.of(row("a", 1)), Map.of())));
        assertTrue(pending.accept(chunk("B", 0, true, 2, false, List.of(row("b", 2)), Map.of(0, 4L))));

        final SnapshotResponse resp = pending.future.get();
        assertEquals(List.of("b"), resp.rows().stream().map(r -> r.key().value()).toList(),
                "the higher-epoch serve resets the accumulated rows");
        assertEquals(2L, resp.leaseEpoch());
    }

    @Test
    void dropsADifferentServeAtTheSameEpoch() throws Exception {
        final PendingSnapshot pending = new PendingSnapshot(TABLE, 0L);
        assertFalse(pending.accept(chunk("A", 0, false, 1, false, List.of(row("a", 1)), Map.of())));
        // A duplicate/competing serve at the same epoch is ignored (locked to serve A).
        assertFalse(pending.accept(chunk("B", 0, true, 1, false, List.of(row("b", 2)), Map.of())));
        assertFalse(pending.future.isDone());
        // Serve A's own terminal chunk completes it.
        assertTrue(pending.accept(chunk("A", 1, true, 1, false, List.of(row("c", 3)), Map.of(0, 2L))));
        assertEquals(2, pending.future.get().rows().size());
    }

    @Test
    void failsClosedOnAMalformedNonUpsertRow() {
        // A snapshot row is always an Upsert; a Delete (or any non-Upsert) is a protocol violation and must
        // fail the request closed, not silently drop the row and complete a partial snapshot.
        final BusSnapshotChunk malformed = BusSnapshotChunk.newBuilder()
                .setCorrelationId("corr").setServeId("s").setChunkSeq(0).setLast(true).setLeaseEpoch(1)
                .addRows(BusRecordCodec.toBusRecord(new RecordDelta.Delete(RecordKey.of("a"))))
                .build();
        final PendingSnapshot pending = new PendingSnapshot(TABLE, 0L);
        assertTrue(pending.accept(malformed));
        assertTrue(pending.future.isCompletedExceptionally());
    }

    @Test
    void anErrorChunkFailsClosed() {
        final PendingSnapshot pending = new PendingSnapshot(TABLE, 0L);
        assertTrue(pending.accept(chunk("s", 0, true, 1, true, List.of(), Map.of())));
        assertTrue(pending.future.isCompletedExceptionally());
    }

    @Test
    void anEmptySnapshotCompletesWithNoRows() throws Exception {
        final PendingSnapshot pending = new PendingSnapshot(TABLE, 0L);
        assertTrue(pending.accept(chunk("s", 0, true, 1, false, List.of(), Map.of(0, 0L))));
        assertEquals(0, pending.future.get().rows().size());
    }
}
