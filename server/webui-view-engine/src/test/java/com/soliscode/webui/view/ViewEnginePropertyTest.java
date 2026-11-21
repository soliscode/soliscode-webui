/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The M1.5 acceptance property: a {@link ViewInstance} maintained incrementally from a random delta
 * stream yields exactly the same membership, order, window, and field state as recomputing the view
 * from scratch over the final table state (view-engine.md §Testing — the golden oracle).
 */
class ViewEnginePropertyTest {

    @Property(tries = 400)
    void incrementalEqualsBatchRecompute(
            @ForAll("ops") final List<Op> ops,
            @ForAll("filters") final int filterChoice,
            @ForAll("sorts") final List<SortKey> sort,
            @ForAll("viewports") final Viewport viewport) {
        final RowFilter filter = filterFor(filterChoice);
        final MaterializedTable table = new MaterializedTable("t");
        final WindowModel model = new WindowModel();
        final ViewInstance view = table.createView(filter, sort, viewport, model);

        final Map<RecordKey, FieldMap> state = new HashMap<>();
        for (final Op op : ops) {
            applyOp(table, state, op);
        }
        assertView(state, filter, sort, viewport, model, view);
    }

    @Property(tries = 300)
    void mutatorsConvergeToOracle(
            @ForAll("ops") final List<Op> ops,
            @ForAll("filters") final int filter1,
            @ForAll("sorts") final List<SortKey> sort1,
            @ForAll("viewports") final Viewport viewport1,
            @ForAll("filters") final int filter2,
            @ForAll("sorts") final List<SortKey> sort2,
            @ForAll("viewports") final Viewport viewport2) {
        final MaterializedTable table = new MaterializedTable("t");
        final WindowModel model = new WindowModel();
        final ViewInstance view = table.createView(filterFor(filter1), sort1, viewport1, model);

        final Map<RecordKey, FieldMap> state = new HashMap<>();
        for (final Op op : ops) {
            applyOp(table, state, op);
        }
        view.updateFilter(filterFor(filter2));
        view.updateSort(sort2);
        view.setViewport(viewport2);
        assertView(state, filterFor(filter2), sort2, viewport2, model, view);
    }

    private static void applyOp(final MaterializedTable table, final Map<RecordKey, FieldMap> state,
            final Op op) {
        switch (op.kind()) {
            case 0, 3 -> {
                // 0 = full-row upsert, 3 = shrinking upsert (fewer columns) — both replace the row.
                table.apply(new RecordDelta.Upsert(op.key(), op.fields()));
                state.put(op.key(), op.fields());
            }
            case 1 -> {
                table.apply(new RecordDelta.Patch(op.key(), op.fields()));
                state.merge(op.key(), op.fields(), FieldMap::merge);
            }
            default -> {
                table.apply(new RecordDelta.Delete(op.key()));
                state.remove(op.key());
            }
        }
    }

    private static void assertView(final Map<RecordKey, FieldMap> state, final RowFilter filter,
            final List<SortKey> sort, final Viewport viewport, final WindowModel model,
            final ViewInstance view) {
        final List<Row> sorted = state.entrySet().stream()
                .filter(e -> filter.test(e.getKey(), e.getValue()))
                .map(e -> new Row(e.getKey(), e.getValue()))
                .sorted(new RowComparator(sort))
                .collect(Collectors.toList());
        final int from = Math.min(viewport.offset(), sorted.size());
        final int to = (int) Math.min((long) viewport.offset() + viewport.limit(), sorted.size());
        final List<Row> expected = sorted.subList(from, to);

        assertEquals(sorted.size(), model.total(), "total rows");
        assertEquals(sorted.size(), view.membershipSize(), "membership size");
        assertEquals(expected.stream().map(Row::key).collect(Collectors.toList()), model.keys(),
                "window order");
        for (final Row row : expected) {
            assertEquals(row.fields(), model.fieldsOf(row.key()), "fields for " + row.key());
        }
    }

    private static RowFilter filterFor(final int choice) {
        return switch (choice) {
            case 1 -> (key, r) -> {
                final Long a = r.getLong("a");
                return a != null && a >= 3;
            };
            case 2 -> (key, r) -> {
                final String b = r.getString("b");
                return "x".equals(b) || "y".equals(b);
            };
            case 3 -> (key, r) -> {
                final Double c = r.getDouble("c");
                return c != null && c < 2.0;
            };
            default -> RowFilter.all();
        };
    }

    @Provide
    Arbitrary<List<Op>> ops() {
        final Arbitrary<RecordKey> key = Arbitraries.integers().between(0, 11)
                .map(i -> RecordKey.of("k" + i));
        final Arbitrary<Long> a = Arbitraries.longs().between(0, 6);
        final Arbitrary<String> b = Arbitraries.of("x", "y", "z", "w");
        final Arbitrary<Double> c = Arbitraries.doubles().between(0.0, 4.0).ofScale(1);
        final Arbitrary<Integer> kind = Arbitraries.integers().between(0, 3);
        final Arbitrary<Op> op = Combinators.combine(kind, key, a, b, c).as((kd, ky, av, bv, cv) -> {
            if (kd == 2) {
                return new Op(2, ky, FieldMap.empty());
            }
            if (kd == 1) {
                return new Op(1, ky, FieldMap.builder().int64("a", av).float64("c", cv).build());
            }
            if (kd == 3) {
                // Shrinking upsert: omits column "b" so an in-window row's column set can change.
                return new Op(3, ky, FieldMap.builder().int64("a", av).float64("c", cv).build());
            }
            return new Op(0, ky,
                    FieldMap.builder().int64("a", av).string("b", bv).float64("c", cv).build());
        });
        return op.list().ofMaxSize(80);
    }

    @Provide
    Arbitrary<Integer> filters() {
        return Arbitraries.integers().between(0, 3);
    }

    @Provide
    Arbitrary<List<SortKey>> sorts() {
        final Arbitrary<SortKey> sortKey = Combinators.combine(
                Arbitraries.of("a", "b", "c"),
                Arbitraries.of(SortKey.Direction.ASC, SortKey.Direction.DESC)).as(SortKey::new);
        return sortKey.list().ofMinSize(1).ofMaxSize(2);
    }

    @Provide
    Arbitrary<Viewport> viewports() {
        return Combinators.combine(
                Arbitraries.integers().between(0, 12),
                Arbitraries.integers().between(0, 8)).as(Viewport::new);
    }

    /** A generated table operation: kind 0 = upsert (full row), 1 = patch (partial), 2 = delete. */
    private record Op(int kind, RecordKey key, FieldMap fields) {
    }
}
