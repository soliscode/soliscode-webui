/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Keyed stream-table left join: left rows enriched with a matching right row, both sides incremental. */
class JoinOperatorTest {

    private enum Side { LEFT, RIGHT }

    private record Event(Side side, RecordDelta delta) {
    }

    private static JoinOperator symbolJoin() {
        return new JoinOperator(List.of(new JoinOn("symbol", "symbol")), Map.of("last", "last"));
    }

    @Test
    void enrichesLeftRowsWhenARightMatchArrives() {
        final Map<RecordKey, FieldMap> out = run(symbolJoin(),
                left("p1", "X", 5), right("q1", "X", 100));
        final FieldMap row = out.get(RecordKey.of("p1"));
        assertEquals(5L, row.getLong("qty"));
        assertEquals(100L, row.getLong("last"), "the right match enriches the left row");
    }

    @Test
    void emitsTheLeftRowEvenWithNoRightMatch() {
        final Map<RecordKey, FieldMap> out = run(symbolJoin(), left("p1", "X", 5));
        final FieldMap row = out.get(RecordKey.of("p1"));
        assertEquals(5L, row.getLong("qty"));
        assertFalse(row.has("last"), "left-outer: the row is emitted without the right columns");
    }

    @Test
    void aRightUpdateReEmitsEveryMatchingLeftRow() {
        final Map<RecordKey, FieldMap> out = run(symbolJoin(),
                left("p1", "X", 5), left("p2", "X", 6), right("q1", "X", 100), right("q1", "X", 200));
        assertEquals(200L, out.get(RecordKey.of("p1")).getLong("last"));
        assertEquals(200L, out.get(RecordKey.of("p2")).getLong("last"));
    }

    @Test
    void aRightDeleteDropsTheEnrichment() {
        final Map<RecordKey, FieldMap> out = run(symbolJoin(),
                left("p1", "X", 5), right("q1", "X", 100), rightDelete("q1"));
        assertFalse(out.get(RecordKey.of("p1")).has("last"), "the left row loses the right columns");
    }

    @Test
    void aLeftDeleteRemovesTheRow() {
        final Map<RecordKey, FieldMap> out = run(symbolJoin(), left("p1", "X", 5), leftDelete("p1"));
        assertTrue(out.isEmpty());
    }

    @Test
    void aLeftKeyChangingItsJoinValueRematches() {
        final Map<RecordKey, FieldMap> out = run(symbolJoin(),
                right("q1", "X", 100), right("q2", "Y", 200), left("p1", "X", 5), left("p1", "Y", 5));
        assertEquals(200L, out.get(RecordKey.of("p1")).getLong("last"), "re-matched to Y");
    }

    @Test
    void supportsACompositeJoinKey() {
        final JoinOperator join = new JoinOperator(
                List.of(new JoinOn("acct", "acct"), new JoinOn("sym", "sym")), Map.of("px", "px"));
        final Map<RecordKey, FieldMap> out = run(join,
                new Event(Side.RIGHT, new RecordDelta.Upsert(RecordKey.of("r"),
                        FieldMap.builder().string("acct", "A").string("sym", "X").int64("px", 9).build())),
                new Event(Side.LEFT, new RecordDelta.Upsert(RecordKey.of("p"),
                        FieldMap.builder().string("acct", "A").string("sym", "X").int64("qty", 1).build())));
        assertEquals(9L, out.get(RecordKey.of("p")).getLong("px"));
    }

    @Test
    void deletingADuplicateRightRowPromotesTheSurvivingMatch() {
        // q1 and q2 both have symbol X (a duplicate join value): the latest wins, but deleting it must
        // promote the survivor rather than clear the match.
        final Map<RecordKey, FieldMap> out = run(symbolJoin(),
                left("p1", "X", 5), right("q1", "X", 100), right("q2", "X", 200), rightDelete("q2"));
        assertEquals(100L, out.get(RecordKey.of("p1")).getLong("last"),
                "deleting the winning duplicate promotes the surviving right row");
    }

    @Property
    void outputIsTheLeftStreamLeftJoinedWithTheRightTable(@ForAll("eventStreams") final List<Event> events) {
        final Map<RecordKey, FieldMap> out = run(symbolJoin(), events.toArray(Event[]::new));

        // Reference: net left rows, each enriched with the net right row sharing its symbol.
        final Map<RecordKey, FieldMap> leftNet = net(events, Side.LEFT);
        final Map<RecordKey, FieldMap> rightNet = net(events, Side.RIGHT);
        final Map<String, FieldMap> rightBySymbol = new LinkedHashMap<>();
        rightNet.values().forEach(r -> rightBySymbol.put(r.getString("symbol"), r));

        final Map<RecordKey, FieldMap> expected = new LinkedHashMap<>();
        leftNet.forEach((key, leftRow) -> {
            final FieldMap.Builder row = FieldMap.builder();
            leftRow.columns().forEach(c -> row.put(c, leftRow.get(c)));
            final FieldMap match = rightBySymbol.get(leftRow.getString("symbol"));
            if (match != null && match.get("last") != null) {
                row.put("last", match.get("last"));
            }
            expected.put(key, row.build());
        });
        assertEquals(expected, out);
    }

    private static Map<RecordKey, FieldMap> net(final List<Event> events, final Side side) {
        final Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
        events.stream().filter(e -> e.side() == side).forEach(e -> OperatorTestSupport.apply(rows, e.delta()));
        return rows;
    }

    private static Map<RecordKey, FieldMap> run(final JoinOperator join, final Event... events) {
        final Map<RecordKey, FieldMap> output = new LinkedHashMap<>();
        final OperatorSink sink = delta -> {
            switch (delta) {
                case RecordDelta.Upsert upsert -> output.put(upsert.key(), upsert.fields());
                case RecordDelta.Delete deleteDelta -> {
                    if (output.remove(deleteDelta.key()) == null) {
                        throw new AssertionError("spurious Delete for " + deleteDelta.key());
                    }
                }
                case RecordDelta.Clear ignored -> output.clear();
                case RecordDelta.Patch patch -> throw new AssertionError("join emitted a Patch: " + patch);
            }
        };
        for (final Event event : events) {
            if (event.side() == Side.LEFT) {
                join.applyLeft(event.delta(), sink);
            } else {
                join.applyRight(event.delta(), sink);
            }
        }
        return output;
    }

    private static Event left(final String key, final String symbol, final long qty) {
        return new Event(Side.LEFT, new RecordDelta.Upsert(RecordKey.of(key),
                FieldMap.builder().string("symbol", symbol).int64("qty", qty).build()));
    }

    private static Event right(final String key, final String symbol, final long last) {
        return new Event(Side.RIGHT, new RecordDelta.Upsert(RecordKey.of(key),
                FieldMap.builder().string("symbol", symbol).int64("last", last).build()));
    }

    private static Event leftDelete(final String key) {
        return new Event(Side.LEFT, new RecordDelta.Delete(RecordKey.of(key)));
    }

    private static Event rightDelete(final String key) {
        return new Event(Side.RIGHT, new RecordDelta.Delete(RecordKey.of(key)));
    }

    @Provide
    Arbitrary<List<Event>> eventStreams() {
        // Right keys carry a symbol equal to the key, so each right key has a unique join value (a clean
        // table lookup); left rows reference a symbol from the same small space.
        final Arbitrary<String> symbols = Arbitraries.of("X", "Y", "Z");
        final Arbitrary<Event> leftUpserts = Combinators.combine(Arbitraries.of("p0", "p1", "p2"),
                symbols, Arbitraries.longs().between(0, 5)).as(JoinOperatorTest::left);
        final Arbitrary<Event> leftDeletes = Arbitraries.of("p0", "p1", "p2").map(JoinOperatorTest::leftDelete);
        final Arbitrary<Event> rightUpserts = Combinators.combine(symbols, Arbitraries.longs().between(0, 9))
                .as((symbol, last) -> right(symbol, symbol, last));
        final Arbitrary<Event> rightDeletes = symbols.map(JoinOperatorTest::rightDelete);
        return Arbitraries.frequencyOf(
                Tuple.of(5, leftUpserts),
                Tuple.of(2, rightUpserts),
                Tuple.of(1, leftDeletes),
                Tuple.of(1, rightDeletes)).list().ofMaxSize(50);
    }
}
