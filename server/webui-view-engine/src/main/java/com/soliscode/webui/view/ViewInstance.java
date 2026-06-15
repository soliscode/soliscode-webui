package com.soliscode.webui.view;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
public final class ViewInstance implements AutoCloseable {

    private final MaterializedTable table;
    private final ViewDeltaSink sink;
    private final Map<RecordKey, FieldMap> members = new HashMap<>();
    private final Map<RecordKey, WinEntry> lastWindow = new HashMap<>();

    private RowFilter filter;
    private List<SortKey> sort;
    private Viewport viewport;
    private OrderStatisticTree<Row> tree;
    private long lastTotal = -1;

    ViewInstance(final MaterializedTable owner, final RowFilter rowFilter, final List<SortKey> sortKeys,
            final Viewport window, final ViewDeltaSink deltaSink) {
        this.table = owner;
        this.filter = Objects.requireNonNull(rowFilter, "rowFilter");
        this.sort = List.copyOf(sortKeys);
        this.viewport = Objects.requireNonNull(window, "window");
        this.sink = Objects.requireNonNull(deltaSink, "deltaSink");
        this.tree = new OrderStatisticTree<>(new RowComparator(this.sort));
    }

    /** Membership size — the view's total row count (C3 accounting). */
    public long membershipSize() {
        synchronized (table) {
            return tree.size();
        }
    }

    /** Replaces the membership filter, rebuilding membership and re-emitting the window. */
    public void updateFilter(final RowFilter newFilter) {
        synchronized (table) {
            this.filter = Objects.requireNonNull(newFilter, "newFilter");
            rebuild();
        }
    }

    /** Replaces the sort, rebuilding the order tree and re-emitting the window. */
    public void updateSort(final List<SortKey> newSort) {
        synchronized (table) {
            this.sort = List.copyOf(newSort);
            rebuild();
        }
    }

    /** Scrolls the viewport; emits exactly the set difference between old and new windows. */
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

    void seed(final Map<RecordKey, FieldMap> rows) {
        for (final Map.Entry<RecordKey, FieldMap> entry : rows.entrySet()) {
            if (filter.test(entry.getKey(), entry.getValue())) {
                insertMember(entry.getKey(), entry.getValue());
            }
        }
        emitWindow();
    }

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

        emitTotalRowsIfChanged();
        // Boundary-only emission: recompute the window slice only when the change touches it. A
        // change entirely below the viewport leaves the visible rows unchanged (the O(log n) rank
        // check replaces an O(window) recompute on the dominant out-of-viewport path — M1 SLO).
        if (oldRank < windowEnd || newRank < windowEnd) {
            recomputeWindow();
        }
    }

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
        emitTotalRowsIfChanged();
        recomputeWindow();
    }

    private void emitTotalRowsIfChanged() {
        final long total = tree.size();
        if (total != lastTotal) {
            sink.onViewDelta(new ViewDelta.TotalRows(total));
            lastTotal = total;
        }
    }

    private void recomputeWindow() {
        final int size = tree.size();
        final int from = Math.min(viewport.offset(), size);
        final int to = (int) Math.min((long) viewport.offset() + viewport.limit(), size);
        final List<Row> window = tree.range(from, to);

        final Set<RecordKey> newKeys = new HashSet<>(window.size() * 2);
        for (final Row row : window) {
            newKeys.add(row.key());
        }
        for (final Map.Entry<RecordKey, WinEntry> entry : lastWindow.entrySet()) {
            if (!newKeys.contains(entry.getKey())) {
                sink.onViewDelta(new ViewDelta.Leave(entry.getValue().rank(), entry.getKey()));
            }
        }
        final Map<RecordKey, WinEntry> next = new HashMap<>(window.size() * 2);
        for (int i = 0; i < window.size(); i++) {
            final Row row = window.get(i);
            final int rank = from + i;
            final WinEntry old = lastWindow.get(row.key());
            if (old == null) {
                sink.onViewDelta(new ViewDelta.Enter(rank, row.key(), row.fields()));
            } else if (!old.fields().columns().equals(row.fields().columns())) {
                // The column set changed (e.g. a shrinking Upsert): a field-diff Patch cannot
                // express removed columns, so re-emit the full row — Enter doubles as an in-place
                // replace and carries the (possibly new) rank.
                sink.onViewDelta(new ViewDelta.Enter(rank, row.key(), row.fields()));
            } else {
                if (old.rank() != rank) {
                    sink.onViewDelta(new ViewDelta.Move(old.rank(), rank, row.key()));
                }
                if (!old.fields().equals(row.fields())) {
                    sink.onViewDelta(new ViewDelta.Patch(rank, row.key(),
                            changedFields(old.fields(), row.fields())));
                }
            }
            next.put(row.key(), new WinEntry(rank, row.fields()));
        }
        lastWindow.clear();
        lastWindow.putAll(next);
    }

    private static FieldMap changedFields(final FieldMap previous, final FieldMap current) {
        final FieldMap.Builder builder = FieldMap.builder();
        for (final String column : current.columns()) {
            if (differs(previous.get(column), current.get(column))) {
                builder.put(column, current.get(column));
            }
        }
        return builder.build();
    }

    private static boolean differs(final Object a, final Object b) {
        if (a instanceof final byte[] ba && b instanceof final byte[] bb) {
            return !Arrays.equals(ba, bb);
        }
        return !Objects.equals(a, b);
    }

    /** The rank and full fields of a row currently emitted in the window. */
    private record WinEntry(int rank, FieldMap fields) {
    }
}
