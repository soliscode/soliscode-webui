package com.soliscode.webui.plugin.host.ingest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
        return rows(tableId, FieldMap.empty());
    }

    /**
     * The rows belonging to one <em>scope</em> of the table (ADR-0035 §3).
     *
     * <p>Every scope of a table shares this one cache, so a snapshot for `/home` must not hand back
     * `/etc`'s rows just because they are still resident. Empty params mean the whole table, which is
     * every table that declares none.
     */
    public List<TableRecord> rows(final String tableId, final FieldMap params) {
        final List<TableRecord> out = new ArrayList<>(rows.size());
        for (final Map.Entry<RecordKey, FieldMap> entry : rows.entrySet()) {
            if (inScope(entry.getValue(), params)) {
                out.add(new TableRecord(tableId, entry.getKey(), 0L, 0L, entry.getValue()));
            }
        }
        return out;
    }

    /**
     * Drop the rows of one scope, returning how many went.
     *
     * <p>Called when the last demand for a scope is released. This is a local eviction, not a
     * deletion: nothing is published, because the source never said those rows ceased to exist. Empty
     * params would match every row, which would make "release one scope" mean "clear the table", so
     * they are refused rather than obeyed.
     */
    public int evictScope(final FieldMap params) {
        if (params.size() == 0) {
            throw new IllegalArgumentException("refusing to evict every row for an empty scope");
        }
        final int before = rows.size();
        rows.entrySet().removeIf(entry -> inScope(entry.getValue(), params));
        return before - rows.size();
    }

    /**
     * Whether a row belongs to a scope — decided by the param COLUMNS IN THE ROW, never by its
     * {@link RecordKey}.
     *
     * <p>The key is an opaque plugin-chosen string; nothing can be parsed out of it. That is precisely
     * why ADR-0035 §3 requires every param to be a column of its table: the column values are what
     * make a row's scope derivable here, and a table that published without them would produce rows
     * nobody could attribute.
     */
    private static boolean inScope(final FieldMap row, final FieldMap params) {
        for (final String column : params.columns()) {
            if (!Objects.equals(row.get(column), params.get(column))) {
                return false;
            }
        }
        return true;
    }

    public int size() {
        return rows.size();
    }
}
