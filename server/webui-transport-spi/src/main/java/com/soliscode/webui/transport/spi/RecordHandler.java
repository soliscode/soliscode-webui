package com.soliscode.webui.transport.spi;

import com.soliscode.webui.common.record.TableRecord;

/**
 * UI-server-side consumer of a table's record stream (transport-spi.md). Per-key ordering is
 * guaranteed; cross-key is not. The transport detects sequence discontinuities and reports them
 * via {@link #onGap} — it never papers over loss; recovery (re-snapshot) is the caller's policy.
 */
public interface RecordHandler {

    /** A record in arrival order; {@code rec.seq()} is per (table, partition) monotonic. */
    void onRecord(int partition, TableRecord rec);

    /** A detected sequence discontinuity on a partition (expected vs received). */
    void onGap(int partition, long expectedSeq, long gotSeq);

    /** Source health transitions (LIVE/STALE/ERROR). */
    void onStatus(TableStatus status);
}
