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

    private static final System.Logger LOG = System.getLogger(MaterializedTable.class.getName());

    private final String tableId;
    private final Map<RecordKey, FieldMap> rows = new HashMap<>();
    private final List<SubscriptionView> views = new ArrayList<>();
    // Raw delta taps (#45): unlike views (which run under the table monitor), a tap is delivered OUTSIDE
    // the monitor, so a downstream consumer that touches another table (e.g. a virtual table's pipeline)
    // can't chain the store's monitor into a cross-table lock. At most one drainer runs per tap (a monitor-
    // guarded flag); a concurrent applier enqueues and returns rather than delivering. Delivery is still
    // inline on the drainer's thread, so a slow listener backpressures that table's ingest — but holds no
    // monitor while it runs (a re-entrant same-table apply from a listener therefore only enqueues).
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
        final List<Tap> toDrain = new ArrayList<>();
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
                if (tap.enqueueAndClaim(delta)) {
                    toDrain.add(tap); // this thread becomes the sole drainer for this tap
                }
            }
        }
        for (final Tap tap : toDrain) {
            tap.drain(); // outside the monitor
        }
    }

    /**
     * Attach a raw delta {@code listener} with a consistent initial snapshot (#45): the current rows are
     * delivered as {@code Upsert}s, immediately followed by every subsequent delta — one ordered, gap-free
     * stream, exactly once across the snapshot boundary. Delivery happens OUTSIDE this table's monitor with
     * at most one drainer per tap, so the listener may freely touch other tables. Close the returned handle
     * to detach: the tap is removed and its queue cleared under the monitor, so no delta enqueued after
     * {@code close()} is ever delivered and none is further dequeued — but a delivery already dequeued when
     * {@code close()} runs may still complete (delivery is off-monitor, so it can't be fenced synchronously).
     * The listener must not call this table's {@code apply} synchronously (a re-entrant apply only enqueues
     * for the active drainer — delivered after the current callback returns, never nested); a listener
     * exception is logged and the delta dropped, so ingest and other taps keep running. Used to feed a
     * virtual table off a source (or an upstream virtual table's output) without republishing onto the bus.
     */
    public AutoCloseable tap(final RecordDeltaListener listener) {
        Objects.requireNonNull(listener, "listener");
        final Tap tap = new Tap(listener);
        final boolean drainHere;
        synchronized (this) {
            // Register first (so a concurrent apply queues live deltas AFTER the snapshot), then seed the
            // queue with the current rows as Upserts — the whole ordered stream is drained below.
            taps.add(tap);
            for (final Map.Entry<RecordKey, FieldMap> row : rows.entrySet()) {
                tap.pending.add(new RecordDelta.Upsert(row.getKey(), row.getValue()));
            }
            drainHere = tap.claimDrain();
        }
        if (drainHere) {
            tap.drain(); // outside the monitor: the snapshot, then any live deltas queued since registration
        }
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
     * One attached tap. Live deltas are queued under the table monitor (a cheap enqueue); exactly one
     * drainer at a time delivers them ({@code draining} guards that, also under the monitor), OUTSIDE the
     * monitor and in FIFO order — so the snapshot replay and every subsequent delta reach the listener once,
     * in order. There is no per-tap delivery lock, so a re-entrant same-table {@code apply} (or fan-out
     * across several taps) can never deadlock: a would-be second drainer just enqueues and the active drainer
     * picks the delta up on its next poll.
     */
    private final class Tap implements AutoCloseable {

        private final RecordDeltaListener listener;
        private final Queue<RecordDelta> pending = new ArrayDeque<>(); // guarded by the table monitor
        private boolean draining; // guarded by the table monitor — one active drainer at a time
        private boolean closed;   // guarded by the table monitor

        private Tap(final RecordDeltaListener recordDeltaListener) {
            this.listener = recordDeltaListener;
        }

        /** Buffer a delta and claim the drainer role if none is active; always called under the monitor. */
        private boolean enqueueAndClaim(final RecordDelta delta) {
            pending.add(delta);
            return claimDrain();
        }

        /** Become the sole drainer iff none is active and the tap is open; always called under the monitor. */
        private boolean claimDrain() {
            if (draining || closed) {
                return false;
            }
            draining = true;
            return true;
        }

        /** Deliver every queued delta in FIFO order, outside the monitor, until the queue drains. */
        private void drain() {
            while (true) {
                final RecordDelta delta;
                synchronized (MaterializedTable.this) {
                    if (closed || pending.isEmpty()) {
                        draining = false; // release the drainer role; a later apply re-claims it
                        return;
                    }
                    delta = pending.poll();
                }
                try {
                    listener.onDelta(delta); // outside the table monitor
                } catch (final RuntimeException e) {
                    // A misbehaving listener must not strand the drainer role (leaving the tap wedged) nor
                    // break ingest / other taps: log, drop the delta, and keep draining.
                    LOG.log(System.Logger.Level.WARNING,
                            "tap listener failed on a delta; dropping it and continuing", e);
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
