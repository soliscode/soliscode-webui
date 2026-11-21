/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.List;
import java.util.Map;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;

import static com.soliscode.webui.view.vtable.OperatorTestSupport.materialize;
import static com.soliscode.webui.view.vtable.OperatorTestSupport.materializeOutput;
import static com.soliscode.webui.view.vtable.OperatorTestSupport.materializeOutputStrict;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Project operator: narrows rows to selected columns, keeps every row, and passes deletes through. */
class ProjectOperatorTest {

    @Test
    void narrowsRowsToTheSelectedColumns() {
        final Map<RecordKey, FieldMap> out = materializeOutput(new ProjectOperator(List.of("a", "c")),
                List.of(new RecordDelta.Upsert(RecordKey.of("k"),
                        FieldMap.builder().int64("a", 1).int64("b", 2).int64("c", 3).build())));
        assertEquals(Map.of(RecordKey.of("k"), FieldMap.builder().int64("a", 1).int64("c", 3).build()), out);
    }

    @Test
    void omitsSelectedColumnsAbsentFromTheRow() {
        final Map<RecordKey, FieldMap> out = materializeOutput(new ProjectOperator(List.of("a", "missing")),
                List.of(new RecordDelta.Upsert(RecordKey.of("k"), FieldMap.builder().int64("a", 1).build())));
        assertEquals(Map.of(RecordKey.of("k"), FieldMap.builder().int64("a", 1).build()), out);
    }

    @Test
    void passesDeletesThrough() {
        final Map<RecordKey, FieldMap> out = materializeOutput(new ProjectOperator(List.of("a")),
                List.of(new RecordDelta.Upsert(RecordKey.of("k"), FieldMap.builder().int64("a", 1).build()),
                        new RecordDelta.Delete(RecordKey.of("k"))));
        assertEquals(Map.of(), out);
    }

    @Test
    void rejectsAnEmptyColumnList() {
        assertThrows(IllegalArgumentException.class, () -> new ProjectOperator(List.of()));
    }

    @Property
    void keepsEveryRowAndOnlyTheSelectedColumns(@ForAll("rowStreams") final List<RecordDelta> inputs) {
        final List<String> selected = List.of("a", "b");
        // Strict materialization fails on any spurious Delete or unexpected downstream Patch.
        final Map<RecordKey, FieldMap> output = materializeOutputStrict(new ProjectOperator(selected), inputs);
        final Map<RecordKey, FieldMap> input = materialize(inputs);

        assertEquals(input.keySet(), output.keySet(), "project keeps every row");
        for (final Map.Entry<RecordKey, FieldMap> row : input.entrySet()) {
            // Each output row carries exactly the selected columns present in the input row, with the
            // input's values (not just the same column names).
            final FieldMap.Builder expected = FieldMap.builder();
            for (final String column : selected) {
                final Object value = row.getValue().get(column);
                if (value != null) {
                    expected.put(column, value);
                }
            }
            assertEquals(expected.build(), output.get(row.getKey()),
                    "output is the input row projected to the selected columns");
        }
    }

    @Provide
    Arbitrary<List<RecordDelta>> rowStreams() {
        final Arbitrary<String> keys = Arbitraries.of("k0", "k1", "k2");
        final Arbitrary<RecordDelta> upserts = Combinators.combine(keys,
                Arbitraries.longs().between(0, 5), Arbitraries.longs().between(0, 5),
                Arbitraries.longs().between(0, 5)).as(ProjectOperatorTest::row);
        // A patch touching only a selected column, to exercise patch-merge through the materialization.
        final Arbitrary<RecordDelta> patches =
                Combinators.combine(keys, Arbitraries.longs().between(0, 5)).as(ProjectOperatorTest::patchA);
        final Arbitrary<RecordDelta> deletes = keys.map(OperatorTestSupport::delete);
        final Arbitrary<RecordDelta> clears = Arbitraries.just(OperatorTestSupport.clear());
        return Arbitraries.frequencyOf(
                Tuple.of(5, upserts),
                Tuple.of(3, patches),
                Tuple.of(2, deletes),
                Tuple.of(1, clears)).list().ofMaxSize(30);
    }

    /** A row carrying columns a, b, c (so projecting [a, b] drops c). */
    private static RecordDelta row(final String key, final long a, final long b, final long c) {
        return new RecordDelta.Upsert(RecordKey.of(key),
                FieldMap.builder().int64("a", a).int64("b", b).int64("c", c).build());
    }

    /** A patch setting only column a (a selected column). */
    private static RecordDelta patchA(final String key, final long a) {
        return new RecordDelta.Patch(RecordKey.of(key), FieldMap.builder().int64("a", a).build());
    }
}
