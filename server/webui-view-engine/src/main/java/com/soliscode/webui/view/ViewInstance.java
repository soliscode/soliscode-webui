/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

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

    /**
     * Full-table type-ahead locate (#53). The rows whose primary-sort-column value case-sensitively starts
     * with {@code prefix} form a CONTIGUOUS block {@code [lo, hi)} in the current sorted order (the order
     * tree sorts by that raw value). Two direction-aware binary searches (O(log&sup2; n)) find the block,
     * then the cycle picks the match at/after {@code fromIndex} (INCLUSIVE), wrapping to the block edge in
     * the search direction. Answerable only for the primary sort column when it is string-typed (nulls sort
     * to one end — ASC first, DESC last — so a probe of the non-null end proves the type); anything else
     * returns {@code notFound} and the client keeps its loaded-window scan.
     */
    @Override
    public LocateResult locatePrefix(final String column, final String prefix, final int fromIndex,
            final boolean forward) {
        synchronized (table) {
            final int n = (int) Math.min(tree.size(), Integer.MAX_VALUE);
            if (n == 0 || prefix.isEmpty() || sort.isEmpty() || !sort.get(0).column().equals(column)) {
                return LocateResult.notFound();
            }
            final boolean desc = sort.get(0).direction() == SortKey.Direction.DESC;
            // The column must be string-typed: probe the non-null end (nulls sort first ASC / last DESC).
            if (!(tree.select(desc ? 0 : n - 1).fields().get(column) instanceof String)) {
                return LocateResult.notFound();
            }
            final int lo = blockStart(column, prefix, desc, n);
            if (lo >= n || !startsWith(sortValue(column, lo), prefix)) {
                return LocateResult.notFound(); // the prefix matches no row
            }
            final int hi = blockEnd(column, prefix, lo, n);
            // Cycle: the match at/after fromIndex (inclusive); else wrap to the block edge in the direction.
            final boolean inBlock = fromIndex >= lo && fromIndex < hi;
            final int target = inBlock ? fromIndex : (forward ? lo : hi - 1);
            return LocateResult.at(target, tree.select(target).key().value());
        }
    }

    /**
     * Range keys for a Shift-selection across an unloaded anchor (#53 slice 2): resolve both anchor keys to
     * their ranks in the order tree (via the membership map), then return the keys in {@code [lo, hi]}
     * inclusive in sorted order. Fails closed — an anchor absent from the view (deleted / filtered) is
     * {@link RangeResult#unresolved}; a span over {@code maxKeys} rows or {@code maxKeyBytes} of summed
     * UTF-8 key bytes is {@link RangeResult#truncated} (no keys), so a too-large range is never silently
     * partial-selected.
     */
    @Override
    public RangeResult range(final String anchorKey, final String targetKey, final int maxKeys,
            final long maxKeyBytes) {
        synchronized (table) {
            final int anchorIndex = indexOfKey(anchorKey);
            final int targetIndex = indexOfKey(targetKey);
            if (anchorIndex < 0 || targetIndex < 0) {
                return RangeResult.unresolved();
            }
            final int lo = Math.min(anchorIndex, targetIndex);
            final int hi = Math.max(anchorIndex, targetIndex);
            final int spanCount = hi - lo + 1;
            if (spanCount > maxKeys) {
                return RangeResult.truncated(spanCount);
            }
            final List<String> keys = new ArrayList<>(spanCount);
            long bytes = 0;
            for (final Row row : tree.range(lo, hi + 1)) {
                final String key = row.key().value();
                bytes += key.getBytes(StandardCharsets.UTF_8).length;
                if (bytes > maxKeyBytes) {
                    return RangeResult.truncated(spanCount);
                }
                keys.add(key);
            }
            return RangeResult.of(keys, spanCount);
        }
    }

    /** The rank of {@code key} in the order tree, or {@code -1} if it is not a member of this view. */
    private int indexOfKey(final String key) {
        final RecordKey recordKey = RecordKey.of(key);
        final FieldMap fields = members.get(recordKey);
        return fields == null ? -1 : tree.rank(new Row(recordKey, fields));
    }

    private @Nullable String sortValue(final String column, final int index) {
        return tree.select(index).fields().get(column) instanceof final String s ? s : null;
    }

    private static boolean startsWith(final @Nullable String value, final String prefix) {
        return value != null && value.startsWith(prefix);
    }

    /** First index NOT before the prefix block (binary search; {@code beforeBlock} is a monotone prefix). */
    private int blockStart(final String column, final String prefix, final boolean desc, final int n) {
        int lo = 0;
        int hi = n;
        while (lo < hi) {
            final int mid = (lo + hi) >>> 1;
            if (beforeBlock(sortValue(column, mid), prefix, desc)) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** Whether a row's sort value sorts strictly BEFORE the prefix block in the current order. */
    private static boolean beforeBlock(final @Nullable String value, final String prefix, final boolean desc) {
        if (value != null && value.startsWith(prefix)) {
            return false; // in the block
        }
        if (value == null) {
            return !desc; // nulls sort first ASC (before) / last DESC (after)
        }
        final int c = value.compareTo(prefix);
        return desc ? c > 0 : c < 0;
    }

    /** First index at/after {@code lo} that no longer starts with the prefix (block end, exclusive). */
    private int blockEnd(final String column, final String prefix, final int lo, final int n) {
        int a = lo;
        int b = n;
        while (a < b) {
            final int mid = (a + b) >>> 1;
            if (startsWith(sortValue(column, mid), prefix)) {
                a = mid + 1;
            } else {
                b = mid;
            }
        }
        return a;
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
    void onRowChange(final RecordKey key, final @Nullable FieldMap previous,
            final @Nullable FieldMap current) {
        // `members` holds no null values (insertMember is its only writer), so a held row is membership.
        final FieldMap held = members.get(key);
        final FieldMap admitted = current != null && filter.test(key, current) ? current : null;
        // The rank the visible slice extends to (the target window end, so a non-full window that
        // grows is still caught). A change is window-relevant only if its old or new rank is < this.
        final long windowEnd = (long) viewport.offset() + viewport.limit();
        final long oldRank = held != null ? tree.rank(new Row(key, held)) : Long.MAX_VALUE;

        if (held != null) {
            // Leaving, or still a member whose position and/or fields may have changed — in which case
            // it is reinserted at the new rank below.
            removeMember(key, held);
        }
        if (admitted != null) {
            insertMember(key, admitted);
        }
        final long newRank = admitted != null ? tree.rank(new Row(key, admitted)) : Long.MAX_VALUE;

        // Boundary-only emission: recompute the window slice only when the change touches it. A
        // change entirely below the viewport leaves the visible rows unchanged (the O(log n) rank
        // check replaces an O(window) recompute on the dominant out-of-viewport path — M1 SLO). That
        // path emits at most TotalRows, one delta, so it needs no bracket (#306).
        if (oldRank < windowEnd || newRank < windowEnd) {
            emitWindow();
        } else {
            differ.emitTotalIfChanged(tree.size());
        }
    }

    @Override
    void onClear() {
        tree = new OrderStatisticTree<>(new RowComparator(sort));
        members.clear();
        emitWindow();
    }

    @Override
    void beginBatch() {
        differ.beginBatch();
    }

    @Override
    void endBatch() {
        differ.endBatch();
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

    private void removeMember(final RecordKey key, final FieldMap fields) {
        members.remove(key);
        tree.delete(new Row(key, fields));
    }

    /** The total and the window as ONE batch, so no flush can show one without the other (#306). */
    private void emitWindow() {
        differ.beginBatch();
        try {
            differ.emitTotalIfChanged(tree.size());
            final int size = tree.size();
            final int from = Math.min(viewport.offset(), size);
            final int to = (int) Math.min((long) viewport.offset() + viewport.limit(), size);
            differ.emitWindow(from, tree.range(from, to));
        } finally {
            differ.endBatch();
        }
    }
}
