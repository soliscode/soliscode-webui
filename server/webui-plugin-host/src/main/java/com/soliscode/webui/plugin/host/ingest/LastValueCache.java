package com.soliscode.webui.plugin.host.ingest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;

/**
 * A keyed last-value view of a table, built by applying the delta stream (plugin-host.md §Snapshot
 * service). When a plugin has no {@code snapshot()} of its own, the host serves snapshots from this
 * cache: {@link #rows(String)} returns the current row per key, which the transport stamps with the
 * per-partition high-water seq.
 *
 * <p>The cache is updated <em>before</em> the matching record is published (see
 * {@link SourceIngestBridge}), so it never lags the transport's seq counters — upholding the
 * {@code SnapshotProvider} contract that a snapshot reflects every record emitted so far, and keyed
 * last-value semantics make rows newer than the watermark harmless on resume.
 */
public final class LastValueCache {

    private final Map<RecordKey, FieldMap> rows = new ConcurrentHashMap<>();

    /** Apply a delta: {@code Upsert} replaces, {@code Patch} merges, {@code Delete}/{@code Clear} remove. */
    public void apply(final RecordDelta delta) {
        switch (delta) {
            case RecordDelta.Upsert upsert -> rows.put(upsert.key(), upsert.fields());
            case RecordDelta.Patch patch -> rows.merge(patch.key(), patch.changed(), FieldMap::merge);
            case RecordDelta.Delete delete -> rows.remove(delete.key());
            case RecordDelta.Clear ignored -> rows.clear();
        }
    }

    /** The current keyed last-value rows for {@code tableId} (seq/srcTs are stamped by the transport). */
    public List<TableRecord> rows(final String tableId) {
        final List<TableRecord> out = new ArrayList<>(rows.size());
        for (final Map.Entry<RecordKey, FieldMap> entry : rows.entrySet()) {
            out.add(new TableRecord(tableId, entry.getKey(), 0L, 0L, entry.getValue()));
        }
        return out;
    }

    public int size() {
        return rows.size();
    }
}
