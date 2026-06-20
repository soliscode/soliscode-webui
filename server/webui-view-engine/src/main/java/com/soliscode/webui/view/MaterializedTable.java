package com.soliscode.webui.view;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

/**
 * A materialized keyed source table: the current full row per key, kept up to date from a bus
 * {@link RecordDelta} stream (view-engine.md §Materialized table store). {@code Patch} deltas are
 * merged into the stored whole row so views always see complete rows. Each mutation fans out to the
 * pinned {@link ViewInstance}s.
 *
 * <p>M1.5 is a single-writer table guarded by intrinsic locking; shard partitioning and the
 * lock-free per-record path are a later performance milestone (the contract is identical).
 */
public final class MaterializedTable {

    private final String tableId;
    private final Map<RecordKey, FieldMap> rows = new HashMap<>();
    private final List<SubscriptionView> views = new ArrayList<>();

    public MaterializedTable(final String id) {
        this.tableId = id;
    }

    public String tableId() {
        return tableId;
    }

    public synchronized int size() {
        return rows.size();
    }

    /** Applies one delta to the stored rows and fans the effect out to pinned views. */
    public synchronized void apply(final RecordDelta delta) {
        switch (delta) {
            case RecordDelta.Upsert upsert -> {
                final FieldMap previous = rows.put(upsert.key(), upsert.fields());
                notifyChange(upsert.key(), previous, upsert.fields());
            }
            case RecordDelta.Patch patch -> {
                final FieldMap previous = rows.get(patch.key());
                // A Patch for an unseen key (no prior Upsert/snapshot) is an ordering anomaly —
                // it normally signals a gap. M1.5 has no snapshot/gap machinery yet (M4), so we
                // materialize the patch as the row losslessly; gap detection will firm this up.
                final FieldMap merged = previous == null ? patch.changed() : previous.merge(patch.changed());
                rows.put(patch.key(), merged);
                notifyChange(patch.key(), previous, merged);
            }
            case RecordDelta.Delete delete -> {
                final FieldMap previous = rows.remove(delete.key());
                if (previous != null) {
                    notifyChange(delete.key(), previous, null);
                }
            }
            case RecordDelta.Clear ignored -> {
                rows.clear();
                for (final SubscriptionView view : views) {
                    view.onClear();
                }
            }
        }
    }

    /** Creates a flat view over this table, seeded from the current rows (emits initial deltas). */
    public synchronized ViewInstance createView(final RowFilter filter, final List<SortKey> sort,
            final Viewport viewport, final ViewDeltaSink sink) {
        final ViewInstance view = new ViewInstance(this, filter, sort, viewport, sink);
        register(view);
        return view;
    }

    /**
     * Creates a hierarchical (tree) view: rows are flattened pre-order over the {@code parentKey}
     * relation, with collapsed subtrees excluded and {@code _sc_depth}/{@code _sc_hasChildren} on each
     * emitted row (view-engine.md §Tree views). Seeded from the current rows.
     */
    public synchronized TreeViewInstance createTreeView(final String parentKeyColumn,
            final List<SortKey> sort, final java.util.Set<RecordKey> expanded, final Viewport viewport,
            final ViewDeltaSink sink) {
        final TreeViewInstance view = new TreeViewInstance(this, parentKeyColumn, sort, expanded, viewport, sink);
        register(view);
        return view;
    }

    private void register(final SubscriptionView view) {
        views.add(view);
        view.seed(rows);
    }

    private void notifyChange(final RecordKey key, final FieldMap previous, final FieldMap current) {
        for (final SubscriptionView view : views) {
            view.onRowChange(key, previous, current);
        }
    }

    synchronized Map<RecordKey, FieldMap> snapshotRows() {
        return new HashMap<>(rows);
    }

    synchronized void removeView(final SubscriptionView view) {
        views.remove(view);
    }
}
