/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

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

import static com.soliscode.webui.view.vtable.OperatorTestSupport.delete;
import static com.soliscode.webui.view.vtable.OperatorTestSupport.materialize;
import static com.soliscode.webui.view.vtable.OperatorTestSupport.materializeOutputStrict;
import static com.soliscode.webui.view.vtable.OperatorTestSupport.upsert;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Filter operator: rows enter as upserts, leave as deletes, and the net output equals the filtered input. */
class FilterOperatorTest {

    private static FilterOperator nonZeroQty() {
        return new FilterOperator(row -> row.getLong("qty") != null && row.getLong("qty") != 0);
    }

    @Test
    void emitsUpsertWhenARowEntersTheSetAndDeleteWhenItLeaves() {
        final List<RecordDelta> out = capture(List.of(
                upsert("a", 5),     // enters → upsert
                upsert("a", 7),     // still passing → upsert (full row)
                upsert("a", 0),     // leaves → delete
                upsert("a", 0)));   // still failing → nothing
        assertEquals(List.of(
                new RecordDelta.Upsert(RecordKey.of("a"), FieldMap.builder().int64("qty", 5).build()),
                new RecordDelta.Upsert(RecordKey.of("a"), FieldMap.builder().int64("qty", 7).build()),
                new RecordDelta.Delete(RecordKey.of("a"))), out);
    }

    @Test
    void aNeverPassingRowEmitsNothing() {
        assertEquals(List.of(), capture(List.of(upsert("a", 0), delete("a"))));
    }

    @Test
    void deletingAPassingRowEmitsDelete() {
        assertEquals(List.of(
                new RecordDelta.Upsert(RecordKey.of("a"), FieldMap.builder().int64("qty", 3).build()),
                new RecordDelta.Delete(RecordKey.of("a"))),
                capture(List.of(upsert("a", 3), delete("a"))));
    }

    @Test
    void clearResetsMembershipAndForwardsClear() {
        final FilterOperator filter = nonZeroQty();
        final List<RecordDelta> out = new ArrayList<>();
        final OperatorSink sink = out::add;
        filter.apply(upsert("a", 3), sink);
        filter.apply(new RecordDelta.Clear(), sink);
        // After Clear, deleting the previously-passing key emits nothing (membership was reset).
        filter.apply(delete("a"), sink);
        assertEquals(List.of(
                new RecordDelta.Upsert(RecordKey.of("a"), FieldMap.builder().int64("qty", 3).build()),
                new RecordDelta.Clear()), out);
    }

    @Property
    void netOutputEqualsTheFilteredNetInput(@ForAll("deltaStreams") final List<RecordDelta> inputs) {
        // Strict materialization also fails on any spurious Delete (a Delete for a key never emitted) or an
        // unexpected downstream Patch, so this checks the emitted stream, not just the final state.
        final Map<RecordKey, FieldMap> output = materializeOutputStrict(nonZeroQty(), inputs);
        final Map<RecordKey, FieldMap> expected = materialize(inputs).entrySet().stream()
                .filter(e -> e.getValue().getLong("qty") != null && e.getValue().getLong("qty") != 0)
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        assertEquals(expected, output);
    }

    private static List<RecordDelta> capture(final List<RecordDelta> inputs) {
        final List<RecordDelta> out = new ArrayList<>();
        final FilterOperator filter = nonZeroQty();
        final OperatorSink sink = out::add;
        for (final RecordDelta input : inputs) {
            filter.apply(input, sink);
        }
        return out;
    }

    @Provide
    Arbitrary<List<RecordDelta>> deltaStreams() {
        final Arbitrary<String> keys = Arbitraries.of("k0", "k1", "k2", "k3");
        final Arbitrary<RecordDelta> upserts =
                Combinators.combine(keys, Arbitraries.longs().between(-2, 2)).as(OperatorTestSupport::upsert);
        final Arbitrary<RecordDelta> patches =
                Combinators.combine(keys, Arbitraries.longs().between(-2, 2)).as(OperatorTestSupport::patch);
        // Deletes (incl. of never-seen keys, since the key space is small) and the occasional Clear; bias
        // toward upserts/patches so rows exist to be filtered/deleted.
        final Arbitrary<RecordDelta> deletes = keys.map(OperatorTestSupport::delete);
        final Arbitrary<RecordDelta> clears = Arbitraries.just(OperatorTestSupport.clear());
        return Arbitraries.frequencyOf(
                Tuple.of(5, upserts),
                Tuple.of(3, patches),
                Tuple.of(2, deletes),
                Tuple.of(1, clears)).list().ofMaxSize(40);
    }
}
