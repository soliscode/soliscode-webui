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
     */
    void onDelta(int partition, long seq, long srcTimestampMicros, RecordDelta delta);

    /** Table reset ({@code RecordDelta.Clear}); the consumer drops state and re-initializes. */
    void onClear();

    /** A detected sequence discontinuity on a partition (expected vs received). */
    void onGap(int partition, long expectedSeq, long gotSeq);

    /** Source health transitions (LIVE/STALE/ERROR). */
    void onStatus(TableStatus status);
}
