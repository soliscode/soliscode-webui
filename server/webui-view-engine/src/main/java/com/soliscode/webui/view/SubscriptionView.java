/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * One client subscription's view over a {@link MaterializedTable}: a flat {@link ViewInstance} or a
 * {@link TreeViewInstance}. The table-facing callbacks ({@link #seed}/{@link #onRowChange}/
 * {@link #onClear}) are kept package-private — only the owning table (which serializes them under its
 * monitor) may call them — while the control surface (sort/viewport/expansion/size/close) is public
 * so a subscription holder (e.g. the session) can drive either view type through this common base.
 */
public abstract class SubscriptionView implements AutoCloseable {

    /** For the two concrete views; the package-private callbacks keep subclasses inside this package. */
    public SubscriptionView() {
    }

    /** Seed initial membership from the table's current rows and emit the first window. */
    abstract void seed(Map<RecordKey, FieldMap> rows);

    /** Apply one record change (insert/update/delete via null {@code current}) and emit any deltas. */
    abstract void onRowChange(RecordKey key, @Nullable FieldMap previous, @Nullable FieldMap current);

    /** The table was cleared; drop membership and re-emit. */
    abstract void onClear();

    /**
     * Begin an atomic reseed batch: the owning table brackets a {@link MaterializedTable#beginReseed reseed}'s
     * {@link #onRowChange} calls with {@code beginBatch()}/{@link #endBatch()} so the view's whole reseed diff
     * is delivered to the sink as one atomic (conflated) batch — a downstream flush can't see a partial frame.
     */
    abstract void beginBatch();

    /** End the atomic reseed batch — the sink delivers the buffered diff as one batch. */
    abstract void endBatch();

    /**
     * Membership size — the view's total visible row count (collapsed subtrees excluded for trees).
     *
     * @return the number of rows in the view's membership, not just in its viewport
     */
    public abstract long membershipSize();

    /**
     * Replace the sort and re-emit.
     *
     * @param sort the new sort keys, in priority order
     */
    public abstract void updateSort(List<SortKey> sort);

    /**
     * Scroll the viewport and emit the window difference.
     *
     * @param viewport the new window of ranks
     */
    public abstract void setViewport(Viewport viewport);

    /**
     * Replace the expanded-key set (tree views); a flat view ignores it.
     *
     * @param expanded the keys of the rows whose children are shown
     */
    public void updateExpanded(final Set<RecordKey> expanded) {
        // flat views have no hierarchy
    }

    /**
     * Replace the membership filter (flat views, tables.md T8); a tree view ignores it.
     *
     * @param filter the new membership predicate
     */
    public void updateFilter(final RowFilter filter) {
        // only a flat ViewInstance filters membership; see filtersSupported()
    }

    /**
     * Whether this view honours a user filter (a flat view does; a tree view does not — MVP).
     *
     * @return {@code true} if {@link #updateFilter} changes the membership; this default returns {@code false}
     */
    public boolean filtersSupported() {
        return false;
    }

    /**
     * Locate the first row whose {@code column} value case-sensitively starts with {@code prefix}, in this
     * view's current sorted order, for full-table type-ahead (#53). Answerable only when {@code column} is
     * the primary sort column AND that column is string-typed (the order tree indexes raw values); the cycle
     * starts at {@code fromIndex} and wraps, {@code forward} down the sorted order (else the reverse cycle).
     * The default is unanswerable (a tree view has no order tree) — the client keeps its loaded-window scan.
     *
     * @param column the column to match on; answerable only when it is the view's primary sort column
     * @param prefix the case-sensitive prefix to match
     * @param fromIndex the 0-based rank the cycle starts at (inclusive)
     * @param forward {@code true} to cycle down the sorted order, {@code false} to cycle up it
     * @return the matching row's rank and key, or {@link LocateResult#notFound()} when unanswerable or unmatched
     */
    public LocateResult locatePrefix(final String column, final String prefix, final int fromIndex,
            final boolean forward) {
        return LocateResult.notFound();
    }

    /**
     * The row keys of a contiguous selection range between the two anchor keys, in this view's current
     * sorted order (#53 slice 2) — used when a Shift range's anchor has scrolled out of the client's loaded
     * window. Bounded by {@code maxKeys} (row count) and {@code maxKeyBytes} (summed UTF-8 key bytes, a
     * conservative transport-frame budget); a larger span returns {@link RangeResult#truncated}. The default
     * is unanswerable (a tree view has no order tree) — the client keeps its viewport-scoped range.
     *
     * @param anchorKey the record key of one end of the range (either end; the range is inclusive)
     * @param targetKey the record key of the other end
     * @param maxKeys the most rows the range may span
     * @param maxKeyBytes the most summed UTF-8 key bytes the range may carry
     * @return the keys between the two anchors inclusive, or an unresolved or truncated result
     */
    public RangeResult range(final String anchorKey, final String targetKey, final int maxKeys,
            final long maxKeyBytes) {
        return RangeResult.unresolved();
    }

    /**
     * Applies a full-state SUBSCRIBE_UPDATE (doc 08 T19) — sort, the membership filter, and the expand
     * set together — as one atomic change emitting a single window diff. The default applies them
     * sequentially; the concrete views override it to do their relevant pair under one monitor with a
     * single rebuild/re-flatten, so the conflation timer can never observe an intermediate window.
     *
     * @param sort the new sort keys, in priority order
     * @param filter the new membership predicate (ignored by a tree view)
     * @param expanded the new expanded-key set (ignored by a flat view)
     */
    public void applyUpdate(final List<SortKey> sort, final RowFilter filter, final Set<RecordKey> expanded) {
        updateSort(sort);
        updateFilter(filter);
        updateExpanded(expanded);
    }

    @Override
    public abstract void close();
}
