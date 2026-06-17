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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Group-by aggregate: incremental sum/count/avg, group migration, empty-group deletion, typed sums. */
class AggregateOperatorTest {

    private static AggregateOperator sumQtyByAccount() {
        return new AggregateOperator(List.of("account"),
                List.of(AggregateSpec.of("qty", AggregateFn.SUM, "qty", AggregateType.LONG),
                        AggregateSpec.count("n")));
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
        final Map<Object, FieldMap> byAccount = byAccount(materializeOutputStrict(sumQtyByAccount(),
                List.of(rec("p1", "A", 10), rec("p2", "A", 4), rec("p1", "B", 10))));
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
    void emitsEachSumInItsDeclaredType() {
        final AggregateOperator op = new AggregateOperator(List.of("account"),
                List.of(AggregateSpec.of("d", AggregateFn.SUM, "d", AggregateType.DECIMAL),
                        AggregateSpec.of("l", AggregateFn.SUM, "l", AggregateType.LONG)));
        final RecordDelta r = new RecordDelta.Upsert(RecordKey.of("p1"), FieldMap.builder()
                .string("account", "A").decimal("d", new BigDecimal("1.50")).int64("l", 4).build());
        final FieldMap row = byAccount(materializeOutputStrict(op, List.of(r))).get("A");
        assertEquals(new BigDecimal("1.50"), assertInstanceOf(BigDecimal.class, row.get("d")));
        assertEquals(4L, assertInstanceOf(Long.class, row.get("l")));
    }

    @Test
    void averageIgnoresMissingValuesButCountsMembers() {
        final AggregateOperator op = new AggregateOperator(List.of("account"),
                List.of(AggregateSpec.of("avg", AggregateFn.AVG, "qty", AggregateType.DOUBLE),
                        AggregateSpec.count("n")));
        final RecordDelta withQty = rec("p1", "A", 10);
        final RecordDelta noQty = new RecordDelta.Upsert(RecordKey.of("p2"),
                FieldMap.builder().string("account", "A").build());   // qty absent (null)
        final FieldMap row = byAccount(materializeOutputStrict(op, List.of(withQty, noQty))).get("A");
        assertEquals(10.0, row.getDouble("avg"), "avg divides by non-null count, not member count");
        assertEquals(2L, row.getLong("n"), "count counts members regardless of nulls");
    }

    @Test
    void injectiveGroupKeysDoNotCollide() {
        // Under a naive separator-less concat, {A,BC} and {AB,C} would map to the same key "ABC".
        final AggregateOperator op =
                new AggregateOperator(List.of("account", "symbol"), List.of(AggregateSpec.count("n")));
        final Map<RecordKey, FieldMap> out = materializeOutputStrict(op,
                List.of(rec2("p1", "A", "BC"), rec2("p2", "AB", "C")));
        assertEquals(2, out.size(), "distinct group-by tuples must not collide into one group");
    }

    @Test
    void groupsByColumnsOfEveryCarrierType() {
        // Exercises the injective key encoding across long/double/bool/bytes/decimal/string carriers.
        final AggregateOperator op = new AggregateOperator(
                List.of("l", "d", "b", "bytes", "m", "account"), List.of(AggregateSpec.count("n")));
        final RecordDelta row1 = new RecordDelta.Upsert(RecordKey.of("k1"), FieldMap.builder()
                .int64("l", 1).float64("d", 1.5).bool("b", true).put("bytes", new byte[] {1, 2})
                .decimal("m", new BigDecimal("9.9")).string("account", "A").build());
        final RecordDelta row2 = new RecordDelta.Upsert(RecordKey.of("k2"), FieldMap.builder()
                .int64("l", 2).float64("d", 2.5).bool("b", false).put("bytes", new byte[] {3})
                .decimal("m", new BigDecimal("8.8")).string("account", "B").build());
        assertEquals(2, materializeOutputStrict(op, List.of(row1, row2)).size());
    }

    @Test
    void coercesSumAndAverageToEachDeclaredType() {
        final AggregateOperator op = new AggregateOperator(List.of("account"), List.of(
                AggregateSpec.of("dsum", AggregateFn.SUM, "d", AggregateType.DOUBLE),
                AggregateSpec.of("mavg", AggregateFn.AVG, "m", AggregateType.DECIMAL),
                AggregateSpec.of("qavg", AggregateFn.AVG, "q", AggregateType.LONG)));
        final RecordDelta r1 = new RecordDelta.Upsert(RecordKey.of("p1"), FieldMap.builder()
                .string("account", "A").float64("d", 1.5).decimal("m", new BigDecimal("2.00")).int64("q", 10).build());
        final RecordDelta r2 = new RecordDelta.Upsert(RecordKey.of("p2"), FieldMap.builder()
                .string("account", "A").float64("d", 2.5).decimal("m", new BigDecimal("4.00")).int64("q", 20).build());
        final FieldMap row = byAccount(materializeOutputStrict(op, List.of(r1, r2))).get("A");
        assertEquals(4.0, row.getDouble("dsum"));
        assertEquals(0, new BigDecimal("3").compareTo(assertInstanceOf(BigDecimal.class, row.get("mavg"))));
        assertEquals(15L, row.getLong("qavg"));
    }

    @Test
    void rejectsAggregatingANonNumericColumn() {
        final AggregateOperator op = new AggregateOperator(List.of("account"),
                List.of(AggregateSpec.of("s", AggregateFn.SUM, "s", AggregateType.DECIMAL)));
        final RecordDelta row = new RecordDelta.Upsert(RecordKey.of("p1"),
                FieldMap.builder().string("account", "A").string("s", "not-a-number").build());
        assertThrows(IllegalArgumentException.class, () -> materializeOutputStrict(op, List.of(row)));
    }

    @Property
    void sumAndCountMatchTheGroupedNetInput(@ForAll("recordStreams") final List<RecordDelta> inputs) {
        final Map<RecordKey, FieldMap> out = materializeOutputStrict(sumQtyByAccount(), inputs);

        final Map<Object, long[]> expected = new LinkedHashMap<>();   // account → {sum, count}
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

    private static RecordDelta rec2(final String key, final String account, final String symbol) {
        return new RecordDelta.Upsert(RecordKey.of(key),
                FieldMap.builder().string("account", account).string("symbol", symbol).build());
    }

    /** A patch that updates only qty (account, if any, is preserved by the materialization). */
    private static RecordDelta patchQty(final String key, final long qty) {
        return new RecordDelta.Patch(RecordKey.of(key), FieldMap.builder().int64("qty", qty).build());
    }

    @Provide
    Arbitrary<List<RecordDelta>> recordStreams() {
        final Arbitrary<String> keys = Arbitraries.of("p0", "p1", "p2", "p3");
        final Arbitrary<String> accounts = Arbitraries.of("A", "B", "C");
        final Arbitrary<RecordDelta> upserts = Combinators.combine(keys, accounts,
                Arbitraries.longs().between(-3, 3)).as(AggregateOperatorTest::rec);
        final Arbitrary<RecordDelta> patches =
                Combinators.combine(keys, Arbitraries.longs().between(-3, 3)).as(AggregateOperatorTest::patchQty);
        final Arbitrary<RecordDelta> deletes = keys.map(OperatorTestSupport::delete);
        final Arbitrary<RecordDelta> clears = Arbitraries.just(OperatorTestSupport.clear());
        return Arbitraries.frequencyOf(
                Tuple.of(6, upserts),
                Tuple.of(3, patches),
                Tuple.of(2, deletes),
                Tuple.of(1, clears)).list().ofMaxSize(50);
    }
}
