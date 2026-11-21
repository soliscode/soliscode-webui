/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import com.soliscode.webui.common.record.RecordDelta;

/**
 * UI-server-side consumer of a table's sequenced delta stream (transport-spi.md). Per-key ordering
 * is guaranteed (a key maps to one partition); cross-key is not. The transport detects sequence
 * discontinuities and reports them via {@link #onGap} — it never papers over loss; recovery
 * (re-snapshot) is the caller's policy.
 */
public interface RecordHandler {

    /**
     * A keyed delta ({@code Upsert}/{@code Patch}/{@code Delete}) in arrival order. {@code seq} is
     * per (table, partition) monotonic; {@code srcTimestampMicros} is the source-ingress time (L1).
     *
     * @param partition          the bus partition the delta's key hashes to
     * @param seq                the delta's sequence number within its (table, partition)
     * @param srcTimestampMicros the source-ingress time, epoch microseconds
     * @param delta              the keyed delta
     */
    void onDelta(int partition, long seq, long srcTimestampMicros, RecordDelta delta);

    /** Table reset ({@code RecordDelta.Clear}); the consumer drops state and re-initializes. */
    void onClear();

    /**
     * A detected sequence discontinuity on a partition (expected vs received).
     *
     * @param partition   the partition the discontinuity was seen on
     * @param expectedSeq the {@code seq} the transport expected next
     * @param gotSeq      the {@code seq} it received instead
     */
    void onGap(int partition, long expectedSeq, long gotSeq);

    /**
     * A singleton source failed over: records now carry a higher lease {@code newEpoch} (issue #44 slice
     * 2). The new holder is a different adapter process with its own {@code seq} counters (reset to 1), so
     * the consumer must re-establish the stream from the new holder — re-snapshot then resubscribe at
     * {@code newEpoch} (see {@code SourceTableFeed}). The default is a no-op: this is <em>source-compatible</em>,
     * not failover-correct — a consumer that serves a singleton-source table over Kafka MUST implement it or
     * its stream freezes after the seq reset. Never fired by a seq-continuous transport (in-proc/monolith).
     *
     * @param newEpoch the new holder's lease epoch, higher than the latest this subscription had seen (its
     *                 starting {@code fromEpoch}, or an epoch adopted or taken over since)
     */
    default void onTakeover(final long newEpoch) {
        // default: unhandled — see the javadoc contract.
    }

    /**
     * Source health transitions (LIVE/STALE/ERROR).
     *
     * @param status the table's new source health
     */
    void onStatus(TableStatus status);
}
