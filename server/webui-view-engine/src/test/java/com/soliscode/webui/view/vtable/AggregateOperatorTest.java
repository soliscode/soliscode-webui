/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
import com.soliscode.webui.common.field.FieldType;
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

    // ---- Indexed aggregates (#135): last / min / max -----------------------------------------

    /** The #136 shape: a per-sample history reduced to one current row per group, ordered by time. */
    private static AggregateOperator lastByTime() {
        return new AggregateOperator(List.of("core"),
                List.of(AggregateSpec.indexed("pct", AggregateFn.LAST, "pct", "t", FieldType.FLOAT64)));
    }

    private static RecordDelta sample(final String key, final String core, final long t,
            final Double pct) {
        final FieldMap.Builder row = FieldMap.builder().string("core", core).int64("t", t);
        if (pct != null) {
            row.float64("pct", pct);
        }
        return new RecordDelta.Upsert(RecordKey.of(key), row.build());
    }

    private static Map<Object, FieldMap> byCore(final Map<RecordKey, FieldMap> output) {
        final Map<Object, FieldMap> byCore = new LinkedHashMap<>();
        for (final FieldMap row : output.values()) {
            byCore.put(row.getString("core"), row);
        }
        return byCore;
    }

    @Test
    void lastByColumnTakesTheGreatestOrderingValueRegardlessOfArrivalOrder() {
        // Out-of-order arrival is the whole reason `by` exists: t=3 wins even though t=2 arrived last.
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(lastByTime(),
                List.of(sample("s1", "cpu0", 1, 10.0), sample("s3", "cpu0", 3, 30.0),
                        sample("s2", "cpu0", 2, 20.0), sample("s4", "cpu1", 9, 90.0))));
        assertEquals(30.0, out.get("cpu0").getDouble("pct"));
        assertEquals(90.0, out.get("cpu1").getDouble("pct"));
    }

    @Test
    void deletingTheWinnerFallsBackToTheNextGreatest() {
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(lastByTime(),
                List.of(sample("s1", "cpu0", 1, 10.0), sample("s2", "cpu0", 2, 20.0), delete("s2"))));
        assertEquals(10.0, out.get("cpu0").getDouble("pct"), "the index retracts and re-ranks");
    }

    @Test
    void aPatchThatMovesTheOrderingValueDOWNWARDReRanks() {
        // The discriminating case for the retained ordering value: s1 leads, then a real PATCH moves
        // its own t BELOW s2's. Retracting with the post-merge row value would leave the stale
        // (t=5) entry in the index and s1 would still win — moving it upward would pass either way.
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(lastByTime(),
                List.of(sample("s1", "cpu0", 5, 50.0), sample("s2", "cpu0", 2, 20.0),
                        new RecordDelta.Patch(RecordKey.of("s1"),
                                FieldMap.builder().int64("t", 1).float64("pct", 10.0).build()))));
        assertEquals(20.0, out.get("cpu0").getDouble("pct"), "s2 now holds the greatest 'by'");
    }

    @Test
    void aTieOnByIsBrokenByArrivalSequence() {
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(lastByTime(),
                List.of(sample("s1", "cpu0", 7, 10.0), sample("s2", "cpu0", 7, 20.0))));
        assertEquals(20.0, out.get("cpu0").getDouble("pct"), "same 'by' ⇒ the later arrival wins");
    }

    @Test
    void negativeInfinityIsARankableOrderingValue() {
        final AggregateOperator op = new AggregateOperator(List.of("core"),
                List.of(AggregateSpec.indexed("pct", AggregateFn.LAST, "pct", "t", FieldType.FLOAT64)));
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(op, List.of(
                new RecordDelta.Upsert(RecordKey.of("s1"), FieldMap.builder().string("core", "cpu0")
                        .float64("t", Double.NEGATIVE_INFINITY).float64("pct", 1.0).build()),
                new RecordDelta.Upsert(RecordKey.of("s2"), FieldMap.builder().string("core", "cpu0")
                        .float64("t", -1e308).float64("pct", 2.0).build()))));
        assertEquals(2.0, out.get("cpu0").getDouble("pct"), "-Infinity ranks BELOW any finite value");
    }

    @Test
    void onClearDropsTheIndexWithItsGroups() {
        final Map<RecordKey, FieldMap> out = materializeOutputStrict(lastByTime(),
                List.of(sample("s1", "cpu0", 1, 10.0), new RecordDelta.Clear(),
                        sample("s2", "cpu1", 2, 20.0)));
        assertEquals(1, out.size(), "only the post-clear group survives");
        assertEquals(20.0, byCore(out).get("cpu1").getDouble("pct"));
    }

    @Test
    void anUnrankableOrderingValueIsNotACandidate() {
        // NaN and a missing `by` are non-values: they never win, even arriving last.
        final AggregateOperator op = lastByTime();
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(op, List.of(
                sample("s1", "cpu0", 1, 10.0),
                new RecordDelta.Upsert(RecordKey.of("s2"), FieldMap.builder().string("core", "cpu0")
                        .float64("t", Double.NaN).float64("pct", 99.0).build()),
                new RecordDelta.Upsert(RecordKey.of("s3"), FieldMap.builder().string("core", "cpu0")
                        .float64("pct", 98.0).build()))));
        assertEquals(10.0, out.get("cpu0").getDouble("pct"));
    }

    @Test
    void aGroupWithNoEligibleMemberEmitsNoValueButKeepsItsGroupRow() {
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(lastByTime(),
                List.of(new RecordDelta.Upsert(RecordKey.of("s1"),
                        FieldMap.builder().string("core", "cpu0").float64("pct", 5.0).build()))));
        assertTrue(out.containsKey("cpu0"), "the group still exists (it has a member)");
        assertTrue(out.get("cpu0").get("pct") == null, "but no value — the all-null AVG rule");
    }

    @Test
    void theWinnersOwnValueMayBeMissingAndTheColumnIsThenOmitted() {
        // s2 is the most recent sample and simply has no pct: the answer is "no value", NOT the
        // older row's value — the operator must not fall through to the next candidate.
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(lastByTime(),
                List.of(sample("s1", "cpu0", 1, 10.0), sample("s2", "cpu0", 2, null))));
        assertTrue(out.get("cpu0").get("pct") == null);
    }

    @Test
    void lastWithoutAByOrdersByArrivalAndReStampsOnEveryUpsert() {
        final AggregateOperator op = new AggregateOperator(List.of("core"),
                List.of(AggregateSpec.indexed("pct", AggregateFn.LAST, "pct", null, FieldType.FLOAT64)));
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(op,
                List.of(sample("s1", "cpu0", 1, 10.0), sample("s2", "cpu0", 2, 20.0),
                        sample("s1", "cpu0", 3, 11.0))));
        assertEquals(11.0, out.get("cpu0").getDouble("pct"), "s1 was re-stamped by its own update");
    }

    @Test
    void minAndMaxOrderByTheirOwnColumnAndInfinityRanksAsAValue() {
        final AggregateOperator op = new AggregateOperator(List.of("core"),
                List.of(AggregateSpec.indexed("lo", AggregateFn.MIN, "pct", null, FieldType.FLOAT64),
                        AggregateSpec.indexed("hi", AggregateFn.MAX, "pct", null, FieldType.FLOAT64)));
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(op,
                List.of(sample("s1", "cpu0", 1, 10.0), sample("s2", "cpu0", 2, 30.0),
                        sample("s3", "cpu0", 3, Double.POSITIVE_INFINITY))));
        assertEquals(10.0, out.get("cpu0").getDouble("lo"));
        assertEquals(Double.POSITIVE_INFINITY, out.get("cpu0").getDouble("hi"),
                "an infinity IS a value and ranks at the extreme");
    }

    @Test
    void indexedAggregatesPassNonNumericValuesThroughUnchanged() {
        final AggregateOperator op = new AggregateOperator(List.of("core"),
                List.of(AggregateSpec.indexed("status", AggregateFn.LAST, "status", "t",
                        FieldType.STRING)));
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(op, List.of(
                new RecordDelta.Upsert(RecordKey.of("s1"), FieldMap.builder().string("core", "cpu0")
                        .int64("t", 1).string("status", "warming").build()),
                new RecordDelta.Upsert(RecordKey.of("s2"), FieldMap.builder().string("core", "cpu0")
                        .int64("t", 2).string("status", "steady").build()))));
        assertEquals("steady", out.get("cpu0").getString("status"));
    }

    @Test
    void aCarrierThatDisagreesWithTheDeclaredTypeFailsLoudly() {
        // Pass-through converts nothing, so without this check a String would ride out under a
        // column declared FLOAT64 (#135).
        final AggregateOperator op = new AggregateOperator(List.of("core"),
                List.of(AggregateSpec.indexed("pct", AggregateFn.LAST, "pct", "t", FieldType.FLOAT64)));
        // Checked where the row ARRIVES, so a bad carrier fails even when that row would never win
        // (here s2 is older than s1) — not later, when the winner happens to change.
        assertThrows(IllegalArgumentException.class, () -> materializeOutputStrict(op, List.of(
                sample("s1", "cpu0", 9, 90.0),
                new RecordDelta.Upsert(RecordKey.of("s2"), FieldMap.builder().string("core", "cpu0")
                        .int64("t", 1).string("pct", "hot").build()))));
    }

    @Test
    void aMemberMigratingGroupsCarriesItsIndexEntryWithIt() {
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(lastByTime(),
                List.of(sample("s1", "cpu0", 5, 50.0), sample("s2", "cpu0", 1, 10.0),
                        sample("s1", "cpu1", 5, 50.0))));
        assertEquals(10.0, out.get("cpu0").getDouble("pct"), "cpu0 falls back to its remaining row");
        assertEquals(50.0, out.get("cpu1").getDouble("pct"));
    }

    @Test
    void everyDeclaredCarrierTypePassesThroughItsOwnValue() {
        // Pass-through has to accept EVERY carrier, not just the numeric ones the additive fns take.
        final AggregateOperator op = new AggregateOperator(List.of("core"), List.of(
                AggregateSpec.indexed("s", AggregateFn.LAST, "s", "t", FieldType.STRING),
                AggregateSpec.indexed("i", AggregateFn.LAST, "i", "t", FieldType.INT64),
                AggregateSpec.indexed("ts", AggregateFn.LAST, "ts", "t", FieldType.TIMESTAMP),
                AggregateSpec.indexed("d", AggregateFn.LAST, "d", "t", FieldType.DECIMAL),
                AggregateSpec.indexed("b", AggregateFn.LAST, "b", "t", FieldType.BOOL),
                AggregateSpec.indexed("by", AggregateFn.LAST, "by", "t", FieldType.BYTES)));
        final Map<Object, FieldMap> out = byCore(materializeOutputStrict(op, List.of(
                new RecordDelta.Upsert(RecordKey.of("r1"), FieldMap.builder()
                        .string("core", "cpu0").int64("t", 1)
                        .string("s", "up").int64("i", 7L).int64("ts", 1_700_000L)
                        .decimal("d", new BigDecimal("1.25")).bool("b", true)
                        .put("by", new byte[] {9}).build()))));
        final FieldMap row = out.get("cpu0");
        assertEquals("up", row.getString("s"));
        assertEquals(7L, row.getLong("i"));
        assertEquals(1_700_000L, row.getLong("ts"));
        assertEquals(new BigDecimal("1.25"), row.get("d"));
        assertEquals(Boolean.TRUE, row.get("b"));
        assertEquals(9, ((byte[]) row.get("by"))[0]);
    }

    @Test
    void anAggregateWithNoGroupByOrNoAggregatesIsRejected() {
        final List<AggregateSpec> one = List.of(AggregateSpec.count("n"));
        assertThrows(IllegalArgumentException.class, () -> new AggregateOperator(List.of(), one));
        assertThrows(IllegalArgumentException.class,
                () -> new AggregateOperator(List.of("account"), List.of()));
    }

    @Test
    void aggregateSpecRejectsMalformedDeclarations() {
        assertThrows(IllegalArgumentException.class,
                () -> AggregateSpec.of(" ", AggregateFn.SUM, "q", AggregateType.LONG), "blank id");
        assertThrows(IllegalArgumentException.class,
                () -> AggregateSpec.of("v", AggregateFn.SUM, "", AggregateType.LONG), "missing 'of'");
        assertThrows(IllegalArgumentException.class,
                () -> AggregateSpec.indexed("v", AggregateFn.MIN, "q", "t", FieldType.INT64),
                "'by' is accepted only with last");
        assertThrows(NullPointerException.class,
                () -> AggregateSpec.indexed("v", AggregateFn.LAST, "q", null, null),
                "an indexed aggregate must carry the input column's type");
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
