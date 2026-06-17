package com.soliscode.webui.view.vtable;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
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

import static com.soliscode.webui.view.vtable.OperatorTestSupport.delete;
import static com.soliscode.webui.view.vtable.OperatorTestSupport.materialize;
import static com.soliscode.webui.view.vtable.OperatorTestSupport.materializeOutputStrict;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Group-by aggregate: incremental sum/count/avg, group migration, empty-group deletion, typed sums. */
class AggregateOperatorTest {

    private static AggregateOperator sumQtyByAccount() {
        return new AggregateOperator(List.of("account"),
                List.of(AggregateSpec.of("qty", AggregateFn.SUM, "qty"), AggregateSpec.count("n")));
    }

    @Test
    void sumsAndCountsWithinEachGroup() {
        final Map<Object, FieldMap> byAccount = byAccount(materializeOutputStrict(sumQtyByAccount(),
                List.of(rec("p1", "A", 10), rec("p2", "A", 5), rec("p3", "B", 7))));
        assertEquals(15L, byAccount.get("A").getLong("qty"));
        assertEquals(2L, byAccount.get("A").getLong("n"));
        assertEquals(7L, byAccount.get("B").getLong("qty"));
        assertEquals(1L, byAccount.get("B").getLong("n"));
    }

    @Test
    void aRowMigratingBetweenGroupsUpdatesBoth() {
        // p1 moves A→B: A's last member leaves (deleted), B gains it.
        final Map<RecordKey, FieldMap> out = materializeOutputStrict(sumQtyByAccount(),
                List.of(rec("p1", "A", 10), rec("p2", "A", 4), rec("p1", "B", 10)));
        final Map<Object, FieldMap> byAccount = byAccount(out);
        assertEquals(4L, byAccount.get("A").getLong("qty"), "A keeps only p2");
        assertEquals(1L, byAccount.get("A").getLong("n"));
        assertEquals(10L, byAccount.get("B").getLong("qty"));
        assertEquals(1L, byAccount.get("B").getLong("n"));
    }

    @Test
    void deletingTheLastMemberRemovesTheGroup() {
        final Map<RecordKey, FieldMap> out =
                materializeOutputStrict(sumQtyByAccount(), List.of(rec("p1", "A", 10), delete("p1")));
        assertTrue(out.isEmpty(), "an emptied group is deleted from the output");
    }

    @Test
    void carriesTheGroupByColumnsOnEachOutputRow() {
        final Map<Object, FieldMap> byAccount =
                byAccount(materializeOutputStrict(sumQtyByAccount(), List.of(rec("p1", "A", 3))));
        assertEquals("A", byAccount.get("A").getString("account"));
    }

    @Test
    void aDecimalSumStaysDecimalAndALongSumStaysLong() {
        final AggregateOperator op = new AggregateOperator(List.of("account"),
                List.of(AggregateSpec.of("d", AggregateFn.SUM, "d"), AggregateSpec.of("l", AggregateFn.SUM, "l")));
        final RecordDelta r = new RecordDelta.Upsert(RecordKey.of("p1"), FieldMap.builder()
                .string("account", "A").decimal("d", new BigDecimal("1.50")).int64("l", 4).build());
        final FieldMap row = byAccount(materializeOutputStrict(op, List.of(r))).get("A");
        assertEquals(new BigDecimal("1.50"), assertInstanceOf(BigDecimal.class, row.get("d")));
        assertEquals(4L, assertInstanceOf(Long.class, row.get("l")));
    }

    @Test
    void averagesOverAGroup() {
        final AggregateOperator op = new AggregateOperator(List.of("account"),
                List.of(AggregateSpec.of("avg", AggregateFn.AVG, "qty")));
        final FieldMap row = byAccount(materializeOutputStrict(op,
                List.of(rec("p1", "A", 10), rec("p2", "A", 20)))).get("A");
        assertEquals(15.0, row.getDouble("avg"));
    }

    @Property
    void sumAndCountMatchTheGroupedNetInput(@ForAll("recordStreams") final List<RecordDelta> inputs) {
        final Map<RecordKey, FieldMap> out = materializeOutputStrict(sumQtyByAccount(), inputs);

        final Map<String, long[]> expected = new LinkedHashMap<>();   // account → {sum, count}
        for (final FieldMap row : materialize(inputs).values()) {
            final long[] agg = expected.computeIfAbsent(row.getString("account"), a -> new long[2]);
            agg[0] += row.getLong("qty");
            agg[1] += 1;
        }
        final Map<Object, FieldMap> byAccount = byAccount(out);
        assertEquals(expected.keySet(), byAccount.keySet());
        expected.forEach((account, agg) -> {
            assertEquals(agg[0], byAccount.get(account).getLong("qty"), "sum for " + account);
            assertEquals(agg[1], byAccount.get(account).getLong("n"), "count for " + account);
        });
    }

    private static Map<Object, FieldMap> byAccount(final Map<RecordKey, FieldMap> output) {
        final Map<Object, FieldMap> byAccount = new LinkedHashMap<>();
        for (final FieldMap row : output.values()) {
            byAccount.put(row.getString("account"), row);
        }
        return byAccount;
    }

    private static RecordDelta rec(final String key, final String account, final long qty) {
        return new RecordDelta.Upsert(RecordKey.of(key),
                FieldMap.builder().string("account", account).int64("qty", qty).build());
    }

    @Provide
    Arbitrary<List<RecordDelta>> recordStreams() {
        final Arbitrary<String> keys = Arbitraries.of("p0", "p1", "p2", "p3");
        final Arbitrary<String> accounts = Arbitraries.of("A", "B", "C");
        final Arbitrary<RecordDelta> upserts = Combinators.combine(keys, accounts,
                Arbitraries.longs().between(-3, 3)).as(AggregateOperatorTest::rec);
        final Arbitrary<RecordDelta> deletes = keys.map(OperatorTestSupport::delete);
        final Arbitrary<RecordDelta> clears = Arbitraries.just(OperatorTestSupport.clear());
        return Arbitraries.frequencyOf(
                Tuple.of(6, upserts),
                Tuple.of(2, deletes),
                Tuple.of(1, clears)).list().ofMaxSize(50);
    }
}
