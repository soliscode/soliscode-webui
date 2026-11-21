/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordDelta.Upsert;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.TableStatus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Kafka-specific behavior the lossless in-proc contract cannot exercise: per-partition sequence-gap
 * detection, duplicate/replay suppression, and source-status propagation. Uses the {@code injectDelta}
 * test seam to simulate a producer/bus that skips or repeats a seq.
 */
@Tag("integration")
class KafkaTransportGapTest {

    private static final String TABLE = "table.gaps";

    private static KafkaTransport newTransport() {
        return new KafkaTransport(KafkaTestBroker.bootstrapServers(),
                "ns" + UUID.randomUUID().toString().replace("-", ""));
    }

    private static Upsert upsert(final String key, final long ordinal) {
        return new Upsert(RecordKey.of(key), FieldMap.builder().int64("n", ordinal).build());
    }

    @Test
    void reportsGapWhenSeqSkipsThenStillDeliversTheRecord() throws Exception {
        try (KafkaTransport t = newTransport()) {
            final Recorder r = new Recorder();
            t.subscribeRecords(TABLE, r);
            // seq 1 then seq 3 on partition 0 (seq 2 lost): onDelta(1), onGap(2,3), onDelta(3).
            t.injectDelta(TABLE, 0, 1, 10, upsert("a", 1));
            t.injectDelta(TABLE, 0, 3, 30, upsert("a", 3));

            assertEquals(1L, r.nextDelta().seq());
            final Recorder.Gap gap = r.gaps.poll(5, TimeUnit.SECONDS);
            assertNotNull(gap, "expected a gap");
            assertEquals(0, gap.partition());
            assertEquals(2L, gap.expected());
            assertEquals(3L, gap.got());
            assertEquals(3L, r.nextDelta().seq());
        }
    }

    @Test
    void suppressesDuplicateSeq() throws Exception {
        try (KafkaTransport t = newTransport()) {
            final Recorder r = new Recorder();
            t.subscribeRecords(TABLE, r);
            t.injectDelta(TABLE, 0, 1, 10, upsert("a", 1));
            t.injectDelta(TABLE, 0, 1, 10, upsert("a", 1)); // replay of seq 1
            t.injectDelta(TABLE, 0, 2, 20, upsert("a", 2));

            // Distinct seqs 1 and 2 are delivered; the replay is dropped (seq 2 follows seq 1).
            assertEquals(1L, r.nextDelta().seq());
            assertEquals(2L, r.nextDelta().seq());
            assertNull(r.deltas.poll(1, TimeUnit.SECONDS), "duplicate seq must be suppressed");
            assertNull(r.gaps.poll(0, TimeUnit.SECONDS), "no gap across 1,1,2");
        }
    }

    @Test
    void clearWatermarkSuppressesPreClearStragglersDeliveredAfterTheClear() throws Exception {
        try (KafkaTransport t = newTransport()) {
            final Recorder r = new Recorder();
            t.subscribeRecords(TABLE, r);
            // A Clear that floors partition 1 to seq 2 (its high-water as of the Clear). Awaiting the
            // onClear guarantees the consumer has applied the floor before the stragglers are injected,
            // so this deterministically exercises the cross-partition reconciliation (a straggler that
            // logically predates the Clear but is consumed after it must be dropped).
            t.injectClear(TABLE, new long[] {0, 2, 0, 0});
            assertNotNull(r.clears.poll(5, TimeUnit.SECONDS), "expected the clear");

            t.injectDelta(TABLE, 1, 1, 10, upsert("a", 1)); // pre-clear straggler — dropped
            t.injectDelta(TABLE, 1, 2, 20, upsert("a", 2)); // pre-clear straggler — dropped
            t.injectDelta(TABLE, 1, 3, 30, upsert("a", 3)); // post-clear — delivered

            assertEquals(3L, r.nextDelta().seq());
            assertNull(r.deltas.poll(1, TimeUnit.SECONDS), "pre-clear stragglers must be suppressed");
            assertNull(r.gaps.poll(0, TimeUnit.SECONDS), "flooring to the watermark is not a gap");
        }
    }

    @Test
    void resumeWatermarkSuppressesAClearAlreadyCoveredBySnapshot() throws Exception {
        try (KafkaTransport t = newTransport()) {
            // Pre-snapshot history on partition 0: a delta, a Clear flooring to {1,0,0,0}, then deltas.
            // We resume from a snapshot watermark of seq 2 on partition 0 — which covers the Clear's
            // clear-watermark, so the Clear's effect is already in the (applied) snapshot rows. Replaying
            // it would call onClear and wipe them; it must be suppressed. Everything is on partition 0, so
            // delivery of the post-watermark seq 3 proves the consumer already read past the Clear — a
            // deterministic barrier for asserting the Clear did NOT fire.
            t.injectDelta(TABLE, 0, 1, 10, upsert("a", 1)); // ≤ resume watermark — suppressed
            t.injectClear(TABLE, new long[] {1, 0, 0, 0});  // covered by resume watermark — suppressed
            t.injectDelta(TABLE, 0, 2, 20, upsert("a", 2)); // ≤ resume watermark — suppressed
            t.injectDelta(TABLE, 0, 3, 30, upsert("a", 3)); // > resume watermark — the only delivery

            final Recorder r = new Recorder();
            t.subscribeRecords(TABLE, Map.of(0, 2L), r);

            assertEquals(3L, r.nextDelta().seq(), "only the post-watermark delta is delivered");
            assertNull(r.clears.poll(1, TimeUnit.SECONDS),
                    "a Clear already covered by the resume watermark must not replay");
            assertNull(r.deltas.poll(0, TimeUnit.SECONDS));
        }
    }

    @Test
    void propagatesSourceStatus() throws Exception {
        try (KafkaTransport t = newTransport()) {
            final Recorder r = new Recorder();
            t.subscribeRecords(TABLE, r);
            t.recordPublisher(TABLE).status(TableStatus.stale("source lag"));

            final TableStatus status = r.statuses.poll(5, TimeUnit.SECONDS);
            assertNotNull(status, "expected a status");
            assertEquals(TableStatus.State.STALE, status.state());
            assertEquals("source lag", status.detail());
        }
    }

    private static final class Recorder implements RecordHandler {
        record Gap(int partition, long expected, long got) {
        }

        record Delta(int partition, long seq, RecordDelta delta) {
        }

        final BlockingQueue<Delta> deltas = new LinkedBlockingQueue<>();
        final BlockingQueue<Gap> gaps = new LinkedBlockingQueue<>();
        final BlockingQueue<TableStatus> statuses = new LinkedBlockingQueue<>();
        final BlockingQueue<Boolean> clears = new LinkedBlockingQueue<>();

        @Override
        public void onDelta(final int partition, final long seq, final long srcTs,
                final RecordDelta delta) {
            deltas.add(new Delta(partition, seq, delta));
        }

        @Override
        public void onClear() {
            clears.add(Boolean.TRUE);
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
            gaps.add(new Gap(partition, expectedSeq, gotSeq));
        }

        @Override
        public void onStatus(final TableStatus status) {
            statuses.add(status);
        }

        Delta nextDelta() throws InterruptedException {
            final Delta d = deltas.poll(5, TimeUnit.SECONDS);
            assertNotNull(d, "expected a delta");
            return d;
        }
    }
}
