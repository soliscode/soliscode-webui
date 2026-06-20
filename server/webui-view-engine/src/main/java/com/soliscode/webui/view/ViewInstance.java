package com.soliscode.webui.view;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * One client subscription's view over a {@link MaterializedTable}: a filtered membership, a
 * server-side sort (via an {@link OrderStatisticTree}), and a viewport window, emitting only
 * viewport-relevant {@link ViewDelta}s (view-engine.md §ViewInstance).
 *
 * <p>M1.5 maintains membership and order incrementally in O(log n) per record and recomputes the
 * (small) window slice on each change, diffing it against the last emitted window so the observable
 * output is exactly the viewport-relevant deltas. The full design's boundary-only rank arithmetic
 * and shared sort trees are a later performance optimization — the contract is unchanged.
 *
 * <p>All operations run under the owning table's monitor; the table serializes the per-record path.
 */
public final class ViewInstance extends SubscriptionView {

    private final MaterializedTable table;
    private final WindowDiffer differ;
    private final Map<RecordKey, FieldMap> members = new HashMap<>();

    private RowFilter filter;
    private List<SortKey> sort;
    private Viewport viewport;
    private OrderStatisticTree<Row> tree;

    ViewInstance(final MaterializedTable owner, final RowFilter rowFilter, final List<SortKey> sortKeys,
            final Viewport window, final ViewDeltaSink deltaSink) {
        this.table = owner;
        this.filter = Objects.requireNonNull(rowFilter, "rowFilter");
        this.sort = List.copyOf(sortKeys);
        this.viewport = Objects.requireNonNull(window, "window");
        this.differ = new WindowDiffer(Objects.requireNonNull(deltaSink, "deltaSink"));
        this.tree = new OrderStatisticTree<>(new RowComparator(this.sort));
    }

    /** Membership size — the view's total row count (C3 accounting). */
    @Override
    public long membershipSize() {
        synchronized (table) {
            return tree.size();
        }
    }

    /** Replaces the membership filter, rebuilding membership and re-emitting the window. */
    @Override
    public void updateFilter(final RowFilter newFilter) {
        synchronized (table) {
            this.filter = Objects.requireNonNull(newFilter, "newFilter");
            rebuild();
        }
    }

    @Override
    public boolean filtersSupported() {
        return true;
    }

    /** Sets sort + filter under one critical section so a full-state update rebuilds membership once. */
    @Override
    public void applyUpdate(final List<SortKey> newSort, final RowFilter newFilter,
            final java.util.Set<RecordKey> ignoredExpanded) {
        synchronized (table) {
            this.sort = List.copyOf(newSort);
            this.filter = Objects.requireNonNull(newFilter, "newFilter");
            rebuild();
        }
    }

    /** Replaces the sort, rebuilding the order tree and re-emitting the window. */
    @Override
    public void updateSort(final List<SortKey> newSort) {
        synchronized (table) {
            this.sort = List.copyOf(newSort);
            rebuild();
        }
    }

    /** Scrolls the viewport; emits exactly the set difference between old and new windows. */
    @Override
    public void setViewport(final Viewport newViewport) {
        synchronized (table) {
            this.viewport = Objects.requireNonNull(newViewport, "newViewport");
            emitWindow();
        }
    }

    @Override
    public void close() {
        synchronized (table) {
            table.removeView(this);
        }
    }

    @Override
    void seed(final Map<RecordKey, FieldMap> rows) {
        for (final Map.Entry<RecordKey, FieldMap> entry : rows.entrySet()) {
            if (filter.test(entry.getKey(), entry.getValue())) {
                insertMember(entry.getKey(), entry.getValue());
            }
        }
        emitWindow();
    }

    @Override
    void onRowChange(final RecordKey key, final FieldMap previous, final FieldMap current) {
        final boolean wasMember = members.containsKey(key);
        final boolean isMember = current != null && filter.test(key, current);
        // The rank the visible slice extends to (the target window end, so a non-full window that
        // grows is still caught). A change is window-relevant only if its old or new rank is < this.
        final long windowEnd = (long) viewport.offset() + viewport.limit();
        final long oldRank = wasMember ? tree.rank(new Row(key, members.get(key))) : Long.MAX_VALUE;

        if (wasMember && !isMember) {
            removeMember(key);
        } else if (!wasMember && isMember) {
            insertMember(key, current);
        } else if (wasMember) {
            // Still a member: position and/or fields may have changed — reinsert at the new rank.
            removeMember(key);
            insertMember(key, current);
        }
        final long newRank = isMember ? tree.rank(new Row(key, current)) : Long.MAX_VALUE;

        differ.emitTotalIfChanged(tree.size());
        // Boundary-only emission: recompute the window slice only when the change touches it. A
        // change entirely below the viewport leaves the visible rows unchanged (the O(log n) rank
        // check replaces an O(window) recompute on the dominant out-of-viewport path — M1 SLO).
        if (oldRank < windowEnd || newRank < windowEnd) {
            recomputeWindow();
        }
    }

    @Override
    void onClear() {
        tree = new OrderStatisticTree<>(new RowComparator(sort));
        members.clear();
        emitWindow();
    }

    private void rebuild() {
        tree = new OrderStatisticTree<>(new RowComparator(sort));
        members.clear();
        for (final Map.Entry<RecordKey, FieldMap> entry : table.snapshotRows().entrySet()) {
            if (filter.test(entry.getKey(), entry.getValue())) {
                insertMember(entry.getKey(), entry.getValue());
            }
        }
        emitWindow();
    }

    private void insertMember(final RecordKey key, final FieldMap fields) {
        tree.insert(new Row(key, fields));
        members.put(key, fields);
    }

    private void removeMember(final RecordKey key) {
        final FieldMap fields = members.remove(key);
        tree.delete(new Row(key, fields));
    }

    private void emitWindow() {
        differ.emitTotalIfChanged(tree.size());
        recomputeWindow();
    }

    private void recomputeWindow() {
        final int size = tree.size();
        final int from = Math.min(viewport.offset(), size);
        final int to = (int) Math.min((long) viewport.offset() + viewport.limit(), size);
        differ.emitWindow(from, tree.range(from, to));
    }
}
