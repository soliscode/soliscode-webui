/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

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
import static com.soliscode.webui.view.vtable.OperatorTestSupport.materializeOutputStrict;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Derive operator: adds computed columns to each row; null expressions are omitted; deletes pass through. */
class DeriveOperatorTest {

    /** mktValue = qty * last, or null if either is absent. */
    private static final Function<FieldMap, Object> MKT_VALUE = row -> {
        final Long qty = row.getLong("qty");
        final Long last = row.getLong("last");
        return qty != null && last != null ? qty * last : null;
    };

    private static DeriveOperator mktValueDerive() {
        return new DeriveOperator(List.of(new DerivedColumn("mktValue", MKT_VALUE)));
    }

    @Test
    void addsTheComputedColumn() {
        final FieldMap row = only(materializeOutputStrict(mktValueDerive(), List.of(
                new RecordDelta.Upsert(RecordKey.of("p1"),
                        FieldMap.builder().int64("qty", 4).int64("last", 25).build()))));
        assertEquals(100L, row.getLong("mktValue"));
        assertEquals(4L, row.getLong("qty"), "input columns are preserved");
    }

    @Test
    void omitsADerivedColumnWhoseExpressionIsNull() {
        final FieldMap row = only(materializeOutputStrict(mktValueDerive(), List.of(
                new RecordDelta.Upsert(RecordKey.of("p1"), FieldMap.builder().int64("qty", 4).build()))));
        assertFalse(row.has("mktValue"), "no value when a referenced column is absent");
    }

    @Test
    void aDerivedColumnOverridesAnInputColumnOfTheSameId() {
        final DeriveOperator op = new DeriveOperator(List.of(
                new DerivedColumn("qty", row -> row.getLong("qty") * 2)));
        final FieldMap row = only(materializeOutputStrict(op, List.of(
                new RecordDelta.Upsert(RecordKey.of("p1"), FieldMap.builder().int64("qty", 5).build()))));
        assertEquals(10L, row.getLong("qty"));
    }

    @Test
    void aNullOverrideOmitsTheShadowedInputColumn() {
        final DeriveOperator op = new DeriveOperator(List.of(new DerivedColumn("qty", row -> null)));
        final FieldMap row = only(materializeOutputStrict(op, List.of(new RecordDelta.Upsert(RecordKey.of("p1"),
                FieldMap.builder().int64("qty", 5).int64("other", 9).build()))));
        assertFalse(row.has("qty"), "a null override removes the shadowed input column (no stale value)");
        assertEquals(9L, row.getLong("other"), "non-shadowed input columns are preserved");
    }

    @Test
    void passesDeletesThrough() {
        final Map<RecordKey, FieldMap> out = materializeOutputStrict(mktValueDerive(), List.of(
                new RecordDelta.Upsert(RecordKey.of("p1"), FieldMap.builder().int64("qty", 4).int64("last", 2).build()),
                new RecordDelta.Delete(RecordKey.of("p1"))));
        assertEquals(Map.of(), out);
    }

    @Test
    void rejectsAnEmptyColumnList() {
        assertThrows(IllegalArgumentException.class, () -> new DeriveOperator(List.of()));
    }

    @Property
    void outputIsTheInputWithDerivedColumnsApplied(@ForAll("rowStreams") final List<RecordDelta> inputs) {
        final Map<RecordKey, FieldMap> output = materializeOutputStrict(mktValueDerive(), inputs);
        final Map<RecordKey, FieldMap> expected = new LinkedHashMap<>();
        materialize(inputs).forEach((key, row) -> {
            final FieldMap.Builder derived = FieldMap.builder();
            row.columns().forEach(c -> derived.put(c, row.get(c)));
            final Object value = MKT_VALUE.apply(row);
            if (value != null) {
                derived.put("mktValue", value);
            }
            expected.put(key, derived.build());
        });
        assertEquals(expected, output);
    }

    private static FieldMap only(final Map<RecordKey, FieldMap> output) {
        assertEquals(1, output.size());
        return output.values().iterator().next();
    }

    private static RecordDelta upsert(final String key, final long qty, final long last) {
        return new RecordDelta.Upsert(RecordKey.of(key),
                FieldMap.builder().int64("qty", qty).int64("last", last).build());
    }

    private static RecordDelta patchLast(final String key, final long last) {
        return new RecordDelta.Patch(RecordKey.of(key), FieldMap.builder().int64("last", last).build());
    }

    @Provide
    Arbitrary<List<RecordDelta>> rowStreams() {
        final Arbitrary<String> keys = Arbitraries.of("p0", "p1", "p2");
        final Arbitrary<RecordDelta> upserts = Combinators.combine(keys,
                Arbitraries.longs().between(0, 9), Arbitraries.longs().between(0, 9)).as(DeriveOperatorTest::upsert);
        // Patches of only `last` exercise rows where mktValue becomes computable (or not) incrementally.
        final Arbitrary<RecordDelta> patches =
                Combinators.combine(keys, Arbitraries.longs().between(0, 9)).as(DeriveOperatorTest::patchLast);
        final Arbitrary<RecordDelta> deletes = keys.map(OperatorTestSupport::delete);
        final Arbitrary<RecordDelta> clears = Arbitraries.just(OperatorTestSupport.clear());
        return Arbitraries.frequencyOf(
                Tuple.of(5, upserts),
                Tuple.of(3, patches),
                Tuple.of(2, deletes),
                Tuple.of(1, clears)).list().ofMaxSize(40);
    }
}
