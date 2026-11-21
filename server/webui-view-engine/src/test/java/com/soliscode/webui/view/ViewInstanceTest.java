/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ViewInstanceTest {

    private MaterializedTable table;
    private WindowModel model;

    private static RecordKey k(final String id) {
        return RecordKey.of(id);
    }

    private static FieldMap row(final long a, final String b) {
        return FieldMap.builder().int64("a", a).string("b", b).build();
    }

    private static void upsert(final MaterializedTable table, final String key, final FieldMap fields) {
        table.apply(new RecordDelta.Upsert(k(key), fields));
    }

    @BeforeEach
    void setUp() {
        table = new MaterializedTable("t");
        model = new WindowModel();
    }

    @Test
    void incrementalInsertsAreOrderedBySortKey() {
        final ViewInstance view = table.createView(RowFilter.all(),
                List.of(SortKey.asc("a")), Viewport.of(0, 10), model);
        upsert(table, "k1", row(3, "x"));
        upsert(table, "k2", row(1, "y"));
        upsert(table, "k3", row(2, "z"));
        assertEquals(List.of(k("k2"), k("k3"), k("k1")), model.keys());
        assertEquals(3, model.total());
        assertEquals(3, view.membershipSize());
    }

    @Test
    void descendingSortReversesOrder() {
        table.createView(RowFilter.all(), List.of(SortKey.desc("a")), Viewport.of(0, 10), model);
        upsert(table, "k1", row(1, "x"));
        upsert(table, "k2", row(2, "y"));
        upsert(table, "k3", row(3, "z"));
        assertEquals(List.of(k("k3"), k("k2"), k("k1")), model.keys());
    }

    @Test
    void filterAdmitsAndEvictsOnPatch() {
        final RowFilter atLeastTwo = (key, r) -> {
            final Long a = r.getLong("a");
            return a != null && a >= 2;
        };
        table.createView(atLeastTwo, List.of(SortKey.asc("a")), Viewport.of(0, 10), model);
        upsert(table, "k1", row(1, "x"));
        assertEquals(0, model.total(), "filtered-out row is not a member");
        assertTrue(model.keys().isEmpty());

        table.apply(new RecordDelta.Patch(k("k1"), FieldMap.builder().int64("a", 5).build()));
        assertEquals(1, model.total());
        assertEquals(List.of(k("k1")), model.keys());

        table.apply(new RecordDelta.Patch(k("k1"), FieldMap.builder().int64("a", 0).build()));
        assertEquals(0, model.total(), "patch below threshold evicts");
        assertTrue(model.keys().isEmpty());
    }

    @Test
    void applyUpdateSetsSortAndFilterAtomically() {
        final ViewInstance view = table.createView(RowFilter.all(),
                List.of(SortKey.asc("a")), Viewport.of(0, 10), model);
        upsert(table, "k1", row(1, "x"));
        upsert(table, "k2", row(2, "y"));
        upsert(table, "k3", row(3, "x"));
        assertEquals(List.of(k("k1"), k("k2"), k("k3")), model.keys());
        assertTrue(view.filtersSupported());
        // A full-state SUBSCRIBE_UPDATE: switch to desc(a) AND keep only b == "x", in one rebuild.
        final RowFilter onlyX = (key, r) -> "x".equals(r.getString("b"));
        view.applyUpdate(List.of(SortKey.desc("a")), onlyX, Set.of());
        assertEquals(List.of(k("k3"), k("k1")), model.keys());
        assertEquals(2, model.total());
    }

    @Test
    void deleteRemovesFromWindow() {
        table.createView(RowFilter.all(), List.of(SortKey.asc("a")), Viewport.of(0, 10), model);
        upsert(table, "k1", row(1, "x"));
        upsert(table, "k2", row(2, "y"));
        table.apply(new RecordDelta.Delete(k("k1")));
        assertEquals(List.of(k("k2")), model.keys());
        assertEquals(1, model.total());
        // Deleting a non-member is a no-op.
        table.apply(new RecordDelta.Delete(k("absent")));
        assertEquals(1, model.total());
    }

    @Test
    void viewportScrollEmitsTheSetDifference() {
        final ViewInstance view = table.createView(RowFilter.all(),
                List.of(SortKey.asc("a")), Viewport.of(0, 2), model);
        for (int i = 0; i < 5; i++) {
            upsert(table, "k" + i, row(i, "x"));
        }
        assertEquals(List.of(k("k0"), k("k1")), model.keys());
        assertEquals(5, model.total());

        view.setViewport(Viewport.of(2, 2));
        assertEquals(List.of(k("k2"), k("k3")), model.keys());
        assertEquals(5, model.total(), "scrolling does not change membership");
    }

    @Test
    void reorderEmitsMoves() {
        final RecordingSink sink = new RecordingSink();
        table.createView(RowFilter.all(), List.of(SortKey.asc("a")), Viewport.of(0, 10), sink);
        upsert(table, "k1", row(1, "x"));
        upsert(table, "k2", row(2, "y"));
        sink.clear();
        // k1 jumps above k2: both move.
        table.apply(new RecordDelta.Patch(k("k1"), FieldMap.builder().int64("a", 9).build()));
        final long moves = sink.deltas().stream().filter(d -> d instanceof ViewDelta.Move).count();
        assertTrue(moves >= 1, "a reorder must emit at least one Move");
    }

    @Test
    void inPlacePatchEmitsOnlyChangedFieldsIncludingBytes() {
        table.createView(RowFilter.all(), List.of(SortKey.asc("a")), Viewport.of(0, 10), model);
        upsert(table, "k1", FieldMap.builder().int64("a", 1).put("data", new byte[] {1, 2}).build());
        // Change only 'a'; 'data' is unchanged and must be excluded from the patch.
        table.apply(new RecordDelta.Patch(k("k1"), FieldMap.builder().int64("a", 2).build()));
        assertEquals(2L, model.fieldsOf(k("k1")).getLong("a"));
        assertArrayEquals(new byte[] {1, 2}, model.fieldsOf(k("k1")).getBytes("data"));
        // Change only the bytes column.
        table.apply(new RecordDelta.Patch(k("k1"),
                FieldMap.builder().put("data", new byte[] {9, 9}).build()));
        assertArrayEquals(new byte[] {9, 9}, model.fieldsOf(k("k1")).getBytes("data"));
    }

    @Test
    void updateFilterAndSortRebuildMembership() {
        for (int i = 0; i < 5; i++) {
            upsert(table, "k" + i, row(i, "x"));
        }
        final ViewInstance view = table.createView((key, r) -> r.getLong("a") >= 2,
                List.of(SortKey.asc("a")), Viewport.of(0, 10), model);
        assertEquals(List.of(k("k2"), k("k3"), k("k4")), model.keys());

        view.updateSort(List.of(SortKey.desc("a")));
        assertEquals(List.of(k("k4"), k("k3"), k("k2")), model.keys());

        view.updateFilter((key, r) -> r.getLong("a") >= 4);
        assertEquals(List.of(k("k4")), model.keys());
    }

    @Test
    void clearEmptiesTheView() {
        final ViewInstance view = table.createView(RowFilter.all(),
                List.of(SortKey.asc("a")), Viewport.of(0, 10), model);
        upsert(table, "k1", row(1, "x"));
        upsert(table, "k2", row(2, "y"));
        table.apply(new RecordDelta.Clear());
        assertTrue(model.keys().isEmpty());
        assertEquals(0, model.total());
        assertEquals(0, view.membershipSize());
    }

    @Test
    void closedViewStopsReceivingUpdates() {
        final ViewInstance view = table.createView(RowFilter.all(),
                List.of(SortKey.asc("a")), Viewport.of(0, 10), model);
        upsert(table, "k1", row(1, "x"));
        view.close();
        upsert(table, "k2", row(2, "y"));
        assertEquals(List.of(k("k1")), model.keys(), "no deltas after close");
    }

    @Test
    void offsetWindowTracksShiftsFromChangesBelowIt() {
        // Window = ranks [2, 4) sorted by 'a' asc — exercises the boundary-only emission with
        // offset > 0 (a change below the window must still shift the visible rows).
        table.createView(RowFilter.all(), List.of(SortKey.asc("a")), Viewport.of(2, 2), model);
        for (int i = 0; i < 6; i++) {
            upsert(table, "k" + i, row(i, "x")); // a = i → ranks 0..5
        }
        assertEquals(List.of(k("k2"), k("k3")), model.keys());

        // Delete below the window (rank 0): everyone shifts up, the window now shows k3, k4.
        table.apply(new RecordDelta.Delete(k("k0")));
        assertEquals(List.of(k("k3"), k("k4")), model.keys());
        assertEquals(5, model.total());

        // Re-insert below the window: the window shifts back to k2, k3.
        upsert(table, "k0", row(0, "x"));
        assertEquals(List.of(k("k2"), k("k3")), model.keys());
    }

    @Test
    void nonFullOffsetWindowGrowsWhenARowAppearsWithinIt() {
        // Window target [2, 4) but only 3 rows → just k2 visible; a row at rank 3 must enter.
        table.createView(RowFilter.all(), List.of(SortKey.asc("a")), Viewport.of(2, 2), model);
        upsert(table, "k0", row(0, "x"));
        upsert(table, "k1", row(1, "x"));
        upsert(table, "k2", row(2, "x"));
        assertEquals(List.of(k("k2")), model.keys());

        upsert(table, "k3", row(3, "x"));
        assertEquals(List.of(k("k2"), k("k3")), model.keys());
        assertEquals(4, model.total());
    }

    @Test
    void zeroLimitViewportReportsTotalButNoRows() {
        table.createView(RowFilter.all(), List.of(SortKey.asc("a")), Viewport.of(0, 0), model);
        upsert(table, "k1", row(1, "x"));
        upsert(table, "k2", row(2, "y"));
        assertTrue(model.keys().isEmpty());
        assertEquals(2, model.total());
    }

    /** A sink that records the raw delta stream for assertions about specific delta kinds. */
    private static final class RecordingSink implements ViewDeltaSink {

        private final List<ViewDelta> deltas = new ArrayList<>();

        @Override
        public void onViewDelta(final ViewDelta delta) {
            deltas.add(delta);
        }

        List<ViewDelta> deltas() {
            return deltas;
        }

        void clear() {
            deltas.clear();
        }
    }
}
