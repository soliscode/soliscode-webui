/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * Diffs a freshly-computed viewport window against the last one emitted, producing the minimal
 * {@link ViewDelta} stream — {@code TotalRows} when the count changes, and Enter/Leave/Move/Patch for
 * the window. Shared by the flat {@link ViewInstance} and the {@link TreeViewInstance} so both emit
 * identical observable output. Not thread-safe: the caller serializes (under the table monitor).
 */
final class WindowDiffer {

    private final ViewDeltaSink sink;
    private final Map<RecordKey, WinEntry> lastWindow = new HashMap<>();
    private long lastTotal = -1;
    /** Open brackets: only the outermost opens and closes the sink's, so a sink sees no nesting (#306). */
    private int batchDepth;

    WindowDiffer(final ViewDeltaSink deltaSink) {
        this.sink = Objects.requireNonNull(deltaSink, "deltaSink");
    }

    /**
     * Open an atomic batch: everything emitted until the matching {@link #endBatch()} reaches a client in
     * one frame. Brackets nest (a reseed wraps each view's per-operation brackets); only the outermost
     * reaches the sink.
     */
    void beginBatch() {
        if (batchDepth++ == 0) {
            sink.beginBatch();
        }
    }

    /** Close a batch; closing the outermost hands the buffered deltas to the sink as one batch. */
    void endBatch() {
        if (batchDepth <= 0) {
            throw new IllegalStateException("endBatch without beginBatch");
        }
        if (--batchDepth == 0) {
            sink.endBatch();
        }
    }

    /** Emit a {@code TotalRows} delta only when the membership count changed since the last emit. */
    void emitTotalIfChanged(final long total) {
        if (total != lastTotal) {
            sink.onViewDelta(new ViewDelta.TotalRows(total));
            lastTotal = total;
        }
    }

    /**
     * Diff the window {@code [from, from + window.size())} (full rows in rank order) against the last
     * emitted window, emitting Leave for departed keys, Enter for new keys (and column-set changes),
     * Move for rank shifts, and Patch for changed fields.
     */
    void emitWindow(final int from, final List<Row> window) {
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
                // The column set changed (e.g. a shrinking Upsert): a field-diff Patch cannot express
                // removed columns, so re-emit the full row — Enter doubles as an in-place replace and
                // carries the (possibly new) rank.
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
            final Object value = Objects.requireNonNull(current.get(column),
                    "a FieldMap holds no null values, and column comes from its own columns()");
            if (differs(previous.get(column), value)) {
                builder.put(column, value);
            }
        }
        return builder.build();
    }

    private static boolean differs(final @Nullable Object a, final Object b) {
        if (a instanceof final byte[] ba && b instanceof final byte[] bb) {
            return !Arrays.equals(ba, bb);
        }
        return !Objects.equals(a, b);
    }

    /** The rank and full fields of a row currently emitted in the window. */
    private record WinEntry(int rank, FieldMap fields) {
    }
}
