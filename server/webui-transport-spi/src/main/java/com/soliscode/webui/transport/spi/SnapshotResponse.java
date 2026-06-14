package com.soliscode.webui.transport.spi;

import java.util.List;
import java.util.Map;

import com.soliscode.webui.common.record.TableRecord;

/**
 * Point-in-time snapshot plus the per-partition high-water seq at snapshot point, so callers can
 * reconcile snapshot ⊕ post-watermark deltas deterministically (transport-spi.md, plugin-host.md).
 */
public record SnapshotResponse(
        TableSchema schema,
        List<TableRecord> rows,
        Map<Integer, Long> highWaterSeqByPartition,
        boolean truncated) {

    public SnapshotResponse {
        rows = List.copyOf(rows);
        highWaterSeqByPartition = Map.copyOf(highWaterSeqByPartition);
    }
}
