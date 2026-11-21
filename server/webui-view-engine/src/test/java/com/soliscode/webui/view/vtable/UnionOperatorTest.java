/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

import java.util.ArrayList;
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

/** Schema-aligned union: N precedence-ordered inputs merged so the lowest input index wins per key. */
class UnionOperatorTest {

    private static final int INPUTS = 3;

    private record Event(int input, RecordDelta delta) {
    }

    @Test
    void aWinningInputUpsertEmitsItsRow() {
        final Map<RecordKey, FieldMap> out = run(up(0, "k", 1));
        assertEquals(1L, out.get(RecordKey.of("k")).getLong("n"));
    }

    @Test
    void aLowerPrecedenceInputDoesNotOverrideAHigherOne() {
        final Map<RecordKey, FieldMap> out = run(up(0, "k", 1), up(1, "k", 99));
        assertEquals(1L, out.get(RecordKey.of("k")).getLong("n"), "input 0 (higher precedence) wins");
    }

    @Test
    void aHigherPrecedenceInputArrivingLaterTakesOver() {
        final Map<RecordKey, FieldMap> out = run(up(1, "k", 99), up(0, "k", 1));
        assertEquals(1L, out.get(RecordKey.of("k")).getLong("n"), "input 0 overrides the earlier input 1");
    }

    @Test
    void deletingTheWinnerFallsBackToTheNextInput() {
        final Map<RecordKey, FieldMap> out = run(up(1, "k", 99), up(0, "k", 1), del(0, "k"));
        assertEquals(99L, out.get(RecordKey.of("k")).getLong("n"), "fell back to input 1");
    }

    @Test
    void deletingTheLastContributorRemovesTheKey() {
        final Map<RecordKey, FieldMap> out = run(up(0, "k", 1), del(0, "k"));
        assertTrue(out.isEmpty());
    }

    @Test
    void deletingAKeyAnInputNeverHadIsANoOp() {
        final Map<RecordKey, FieldMap> out = run(up(0, "k", 1), del(1, "k"));
        assertEquals(1L, out.get(RecordKey.of("k")).getLong("n"), "the winner is unaffected");
    }

    @Test
    void aPatchOnTheWinnerReEmitsAndANonWinnerPatchIsHidden() {
        final Map<RecordKey, FieldMap> out = run(
                up(0, "k", 1), up(1, "k", 99), patch(1, "k", 88), patch(0, "k", 7));
        assertEquals(7L, out.get(RecordKey.of("k")).getLong("n"),
                "the winner's patch shows; the lower-precedence input's patch stays hidden");
    }

    @Test
    void aPerInputClearFallsBackForSharedKeysAndDeletesInputOnlyKeys() {
        final Map<RecordKey, FieldMap> out = run(
                up(0, "a", 1), up(1, "a", 99), up(0, "b", 2), clear(0));
        assertEquals(99L, out.get(RecordKey.of("a")).getLong("n"), "'a' falls back to input 1");
        assertFalse(out.containsKey(RecordKey.of("b")), "'b' had only input 0 → removed");
    }

    @Test
    void aNonWinningInputChangeEmitsNothing() {
        // The contract: a non-winner's upsert/delete produces NO output delta (not caught by a final-state
        // oracle, since it leaves the winner unchanged) — assert on the emitted stream directly.
        final List<RecordDelta> emitted = new ArrayList<>();
        final UnionOperator union = new UnionOperator();
        union.applyInput(0, up(0, "k", 1).delta(), emitted::add); // input 0 wins → emits
        emitted.clear();
        union.applyInput(1, up(1, "k", 99).delta(), emitted::add);    // non-winner upsert → nothing
        union.applyInput(1, up(1, "k", 88).delta(), emitted::add);    // non-winner update → nothing
        union.applyInput(1, patch(1, "k", 77).delta(), emitted::add); // non-winner patch → nothing
        union.applyInput(1, del(1, "k").delta(), emitted::add);       // non-winner delete → nothing
        assertTrue(emitted.isEmpty(), "a non-winning input's upsert/patch/delete emits nothing");
    }

    @Property
    void outputIsTheLowestPrecedenceInputPerKey(@ForAll("eventStreams") final List<Event> events) {
        final Map<RecordKey, FieldMap> out = run(events.toArray(Event[]::new));

        // Golden oracle: net each input independently, then per key pick the lowest input index that holds it.
        final List<Map<RecordKey, FieldMap>> perInput = new ArrayList<>();
        for (int i = 0; i < INPUTS; i++) {
            final int input = i;
            final Map<RecordKey, FieldMap> rows = new LinkedHashMap<>();
            events.stream().filter(e -> e.input() == input)
                    .forEach(e -> OperatorTestSupport.apply(rows, e.delta()));
            perInput.add(rows);
        }
        final Map<RecordKey, FieldMap> expected = new LinkedHashMap<>();
        for (final Map<RecordKey, FieldMap> rows : perInput) {
            rows.forEach(expected::putIfAbsent); // earlier (lower-index) input wins a key
        }
        assertEquals(expected, out);
    }

    private static Map<RecordKey, FieldMap> run(final Event... events) {
        final UnionOperator union = new UnionOperator();
        final Map<RecordKey, FieldMap> output = new LinkedHashMap<>();
        final OperatorSink sink = delta -> {
            switch (delta) {
                case RecordDelta.Upsert upsert -> output.put(upsert.key(), upsert.fields());
                case RecordDelta.Delete deleteDelta -> {
                    if (output.remove(deleteDelta.key()) == null) {
                        throw new AssertionError("spurious Delete for " + deleteDelta.key());
                    }
                }
                case RecordDelta.Patch patch -> throw new AssertionError("union emitted a Patch: " + patch);
                case RecordDelta.Clear ignored -> throw new AssertionError("union emitted a Clear");
            }
        };
        for (final Event event : events) {
            union.applyInput(event.input(), event.delta(), sink);
        }
        return output;
    }

    private static Event up(final int input, final String key, final long n) {
        return new Event(input, new RecordDelta.Upsert(RecordKey.of(key), FieldMap.builder().int64("n", n).build()));
    }

    private static Event patch(final int input, final String key, final long n) {
        return new Event(input, new RecordDelta.Patch(RecordKey.of(key), FieldMap.builder().int64("n", n).build()));
    }

    private static Event del(final int input, final String key) {
        return new Event(input, new RecordDelta.Delete(RecordKey.of(key)));
    }

    private static Event clear(final int input) {
        return new Event(input, new RecordDelta.Clear());
    }

    @Provide
    Arbitrary<List<Event>> eventStreams() {
        final Arbitrary<Integer> inputs = Arbitraries.integers().between(0, INPUTS - 1);
        final Arbitrary<String> keys = Arbitraries.of("a", "b", "c");
        final Arbitrary<Long> values = Arbitraries.longs().between(0, 5);
        final Arbitrary<Event> upserts = Combinators.combine(inputs, keys, values).as(UnionOperatorTest::up);
        final Arbitrary<Event> patches = Combinators.combine(inputs, keys, values).as(UnionOperatorTest::patch);
        final Arbitrary<Event> deletes = Combinators.combine(inputs, keys).as(UnionOperatorTest::del);
        final Arbitrary<Event> clears = inputs.map(UnionOperatorTest::clear);
        return Arbitraries.frequencyOf(
                Tuple.of(6, upserts),
                Tuple.of(2, patches),
                Tuple.of(2, deletes),
                Tuple.of(1, clears)).list().ofMaxSize(60);
    }
}
