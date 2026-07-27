package com.soliscode.webui.view;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;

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
    // Raw delta taps (#45): unlike views (which run under the table monitor), a tap is delivered OUTSIDE
    // the monitor so a downstream consumer that touches another table (e.g. a virtual table's pipeline)
    // can't chain the store's monitor into a cross-table lock — and a slow consumer can't stall ingest.
    private final Set<Tap> taps = new LinkedHashSet<>();

    public MaterializedTable(final String id) {
        this.tableId = id;
    }

    public String tableId() {
        return tableId;
    }

    public synchronized int size() {
        return rows.size();
    }

    /** Applies one delta to the stored rows, fans the effect out to pinned views, and taps it downstream. */
    public void apply(final RecordDelta delta) {
        final List<Tap> toDrain;
        synchronized (this) {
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
                    final FieldMap merged =
                            previous == null ? patch.changed() : previous.merge(patch.changed());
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
            for (final Tap tap : taps) {
                tap.enqueue(delta); // buffered under the monitor; delivered below, outside it
            }
            toDrain = taps.isEmpty() ? List.of() : new ArrayList<>(taps);
        }
        for (final Tap tap : toDrain) {
            tap.drain();
        }
    }

    /**
     * Attach a raw delta {@code listener} with a consistent initial snapshot (#45): the current rows are
     * delivered as {@code Upsert}s, immediately followed by every subsequent delta — one ordered,
     * gap-free stream, exactly once across the snapshot boundary. Delivery happens OUTSIDE this table's
     * monitor and is serialized per tap, so the listener may freely touch other tables; close the returned
     * handle to detach (in-flight and queued deltas stop). Used to feed a virtual table off a source (or an
     * upstream virtual table's output) without republishing onto the bus.
     */
    public AutoCloseable tap(final RecordDeltaListener listener) {
        Objects.requireNonNull(listener, "listener");
        final Tap tap = new Tap(listener);
        synchronized (this) {
            // Register first (so a concurrent apply queues live deltas AFTER the snapshot), then seed the
            // queue with the current rows as Upserts — the whole ordered stream is drained below.
            taps.add(tap);
            for (final Map.Entry<RecordKey, FieldMap> row : rows.entrySet()) {
                tap.enqueue(new RecordDelta.Upsert(row.getKey(), row.getValue()));
            }
        }
        tap.drain(); // outside the monitor: the snapshot, then any live deltas queued since registration
        return tap;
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

    /** A raw delta listener attached via {@link #tap(RecordDeltaListener)}; delivered off the table monitor. */
    @FunctionalInterface
    public interface RecordDeltaListener {
        void onDelta(RecordDelta delta);
    }

    /**
     * One attached tap. Live deltas are queued under the table monitor (a cheap enqueue) and delivered by
     * {@link #drain()} outside it, serialized by {@code deliveryLock} so the snapshot replay and every
     * subsequent delta reach the listener in order, exactly once. Lock order is always
     * {@code deliveryLock} → table monitor (only {@code drain()} nests them, and {@code apply()} releases
     * the monitor before draining), so there is no deadlock.
     */
    private final class Tap implements AutoCloseable {

        private final RecordDeltaListener listener;
        private final Object deliveryLock = new Object();
        private final Queue<RecordDelta> pending = new ArrayDeque<>(); // guarded by the table monitor
        private boolean closed; // guarded by the table monitor

        private Tap(final RecordDeltaListener recordDeltaListener) {
            this.listener = recordDeltaListener;
        }

        /** Buffer a delta; always called while holding the table monitor. */
        private void enqueue(final RecordDelta delta) {
            pending.add(delta);
        }

        /** Deliver every queued delta in order, outside the table monitor (one drainer at a time per tap). */
        private void drain() {
            synchronized (deliveryLock) {
                while (true) {
                    final RecordDelta delta;
                    synchronized (MaterializedTable.this) {
                        if (closed || pending.isEmpty()) {
                            return;
                        }
                        delta = pending.poll();
                    }
                    listener.onDelta(delta); // outside the table monitor
                }
            }
        }

        @Override
        public void close() {
            synchronized (MaterializedTable.this) {
                closed = true;
                pending.clear();
                taps.remove(this);
            }
        }
    }
}
