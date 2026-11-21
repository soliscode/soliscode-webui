/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.soliscode.webui.common.record.TableRecord;

/**
 * Adapter → UI-server snapshot reply (transport-spi.md §Snapshots). Carries the keyed last-value
 * rows plus the per-partition high-water {@code seq} they reflect, so the caller can reconcile
 * snapshot ⊕ live deltas deterministically: apply these rows, then apply only deltas with
 * {@code seq >} the watermark for their partition (subscription-manager.md §snapshot-then-deltas).
 *
 * <p>The watermark is captured by the transport (which owns the per-(table, partition) seq) immediately
 * before the rows are read, so the rows reflect every record up to — and possibly past — the watermark;
 * keyed last-value semantics make rows newer than the watermark harmless (plugin-host.md §Snapshot
 * service). {@code truncated} signals the row set was size-capped; chunked streaming over the bus and
 * thus a {@code true} value land with the cross-process snapshot wiring (issue #15).
 *
 * @param rows                    keyed last-value rows (defensively copied; immutable)
 * @param highWaterSeqByPartition per-partition watermark the rows reflect (defensively copied; immutable)
 * @param truncated               whether the row set was size-capped (always {@code false} today)
 * @param leaseEpoch              the serving tenure's lease epoch (issue #44 slice 3): the caller rejects a
 *                                response below its expected epoch (a stale holder). {@code 0} = unfenced.
 */
public record SnapshotResponse(
        List<TableRecord> rows, Map<Integer, Long> highWaterSeqByPartition, boolean truncated,
        long leaseEpoch) {

    /**
     * Copies {@code rows} and {@code highWaterSeqByPartition}.
     *
     * @throws NullPointerException if {@code rows} or {@code highWaterSeqByPartition} is {@code null}
     */
    public SnapshotResponse {
        rows = List.copyOf(Objects.requireNonNull(rows, "rows"));
        highWaterSeqByPartition =
                Map.copyOf(Objects.requireNonNull(highWaterSeqByPartition, "highWaterSeqByPartition"));
    }

    /**
     * An unfenced response (lease epoch 0) — a non-singleton source / single-adapter deployment.
     *
     * @param snapshotRows keyed last-value rows (defensively copied; immutable)
     * @param watermark    per-partition watermark the rows reflect (defensively copied; immutable)
     * @param sizeCapped   whether the row set was size-capped
     * @throws NullPointerException if {@code snapshotRows} or {@code watermark} is {@code null}
     */
    public SnapshotResponse(final List<TableRecord> snapshotRows,
            final Map<Integer, Long> watermark, final boolean sizeCapped) {
        this(snapshotRows, watermark, sizeCapped, 0L);
    }
}
