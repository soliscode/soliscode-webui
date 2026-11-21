/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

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
 * The record-path lease-epoch fence (issue #44 slice 2): a subscriber adopts the first non-zero epoch,
 * discards a superseded (lower-epoch) holder's stragglers after a failover, and reports the failover via
 * {@link RecordHandler#onTakeover}. Uses the {@code injectDelta} seam to stamp explicit seq + epoch.
 */
@Tag("integration")
class KafkaRecordFenceTest {

    private static final String TABLE = "table.fenced";

    private static KafkaTransport newTransport() {
        return new KafkaTransport(KafkaTestBroker.bootstrapServers(),
                "ns" + UUID.randomUUID().toString().replace("-", ""));
    }

    private static Upsert upsert(final String key, final long ordinal) {
        return new Upsert(RecordKey.of(key), FieldMap.builder().int64("n", ordinal).build());
    }

    @Test
    void adoptsTheFirstEpochWithoutSignalingATakeover() throws Exception {
        try (KafkaTransport t = newTransport()) {
            final Recorder r = new Recorder();
            t.subscribeRecords(TABLE, r);
            t.injectDelta(TABLE, 0, 1, 10, 5L, upsert("a", 1)); // first record, epoch 5

            assertEquals(1L, r.nextDelta().seq(), "the first non-zero epoch is adopted and delivered");
            assertNull(r.takeovers.poll(1, TimeUnit.SECONDS), "the first epoch is not a takeover");
        }
    }

    @Test
    void discardsASupersededHolderAndSignalsTheTakeover() throws Exception {
        try (KafkaTransport t = newTransport()) {
            final Recorder r = new Recorder();
            t.subscribeRecords(TABLE, r);

            // Holder A (epoch 1): seq 1, 2 delivered (epoch 1 adopted).
            t.injectDelta(TABLE, 0, 1, 10, 1L, upsert("a", 1));
            t.injectDelta(TABLE, 0, 2, 20, 1L, upsert("a", 2));
            assertEquals(1L, r.nextDelta().seq());
            assertEquals(2L, r.nextDelta().seq());

            // Holder B takes over (epoch 2, its own seqs reset to 1): a failover is SIGNALLED, the record
            // itself is not delivered (the subscriber re-establishes from the new holder — SourceTableFeed).
            t.injectDelta(TABLE, 0, 1, 30, 2L, upsert("b", 1));
            final Long takeover = r.takeovers.poll(5, TimeUnit.SECONDS);
            assertNotNull(takeover, "a higher lease epoch must signal onTakeover");
            assertEquals(2L, takeover);

            // Zombie A keeps publishing at epoch 1 (< current 2): its stragglers are DISCARDED.
            t.injectDelta(TABLE, 0, 3, 40, 1L, upsert("a", 3));
            t.injectDelta(TABLE, 0, 4, 50, 1L, upsert("a", 4));
            assertNull(r.deltas.poll(2, TimeUnit.SECONDS),
                    "a superseded holder's records must be fenced out, not delivered");
        }
    }

    private static final class Recorder implements RecordHandler {
        record Delta(int partition, long seq) {
        }

        final BlockingQueue<Delta> deltas = new LinkedBlockingQueue<>();
        final BlockingQueue<Long> takeovers = new LinkedBlockingQueue<>();

        @Override
        public void onDelta(final int partition, final long seq, final long srcTs, final RecordDelta delta) {
            deltas.add(new Delta(partition, seq));
        }

        @Override
        public void onClear() {
            // unused
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
            // unused
        }

        @Override
        public void onTakeover(final long newEpoch) {
            takeovers.add(newEpoch);
        }

        @Override
        public void onStatus(final TableStatus status) {
            // unused
        }

        Delta nextDelta() throws InterruptedException {
            final Delta d = deltas.poll(5, TimeUnit.SECONDS);
            assertNotNull(d, "expected a delta");
            return d;
        }
    }
}
