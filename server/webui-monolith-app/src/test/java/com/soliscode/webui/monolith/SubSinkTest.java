/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.conflation.ConflationScheduler;
import com.soliscode.webui.view.ViewDelta;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SubSink hands a whole virtual-table reseed to the scheduler as one atomic batch — no partial frame (#45). */
class SubSinkTest {

    private static final int SUB = 1;

    private final List<List<ViewDelta>> flushes = new ArrayList<>();
    private final ConflationScheduler scheduler = new ConflationScheduler((subId, deltas) -> flushes.add(deltas));

    private static ViewDelta enter(final int rank, final String key) {
        return new ViewDelta.Enter(rank, RecordKey.of(key), FieldMap.builder().int64("n", rank).build());
    }

    private List<String> lastFlushEnterKeys() {
        return flushes.get(flushes.size() - 1).stream()
                .filter(ViewDelta.Enter.class::isInstance)
                .map(d -> ((ViewDelta.Enter) d).key().value()).sorted().toList();
    }

    @Test
    void aReseedBatchFlushesAtomicallyNotPartiallyWhileTheBatchIsOpen() {
        final SubSink sink = new SubSink(scheduler, SUB);
        sink.activate(scheduler.register(SUB)); // live

        sink.beginBatch();
        sink.onViewDelta(enter(0, "a"));
        sink.onViewDelta(enter(1, "b"));
        // A flush timer firing MID-batch sees only what the scheduler has already accepted — the reseed rows
        // are isolated in the sink, so it can only carry the prior (empty) state, never a partial reseed row.
        scheduler.flush(SUB);
        assertTrue(flushes.stream().flatMap(List::stream).noneMatch(ViewDelta.Enter.class::isInstance),
                "no reseed row is flushed while the batch is open");

        sink.endBatch(); // hands the whole reseed to the scheduler via acceptAll
        scheduler.flush(SUB);
        assertEquals(List.of("a", "b"), lastFlushEnterKeys(), "the whole reseed lands in one flushed frame");
    }

    @Test
    void aReseedStraddlingActivationIsNeverSplitByAFlush() {
        final SubSink sink = new SubSink(scheduler, SUB);
        sink.onViewDelta(enter(0, "seed")); // pre-activation view seed → the seed buffer

        sink.beginBatch();
        sink.onViewDelta(enter(1, "reseed")); // a reseed delta while NOT yet live → isolated in the batch buffer
        sink.activate(scheduler.register(SUB)); // flushes the SEED via acceptAll; the reseed stays isolated

        // A flush right after activation, still mid-batch: it must carry the seed, never a partial reseed.
        scheduler.flush(SUB);
        assertEquals(List.of("seed"), lastFlushEnterKeys(), "activation flushes the seed, not the open reseed");

        sink.endBatch(); // now live → the reseed lands via acceptAll as its own atomic frame
        scheduler.flush(SUB);
        assertEquals(List.of("reseed"), lastFlushEnterKeys(), "then the reseed lands atomically");
    }

    @Test
    void aReseedCompletingBeforeActivationFoldsIntoTheSeedFrame() {
        // endBatch BEFORE activate: the reseed isn't dropped — it folds into the seed buffer so activate()
        // flushes seed + reseed as ONE acceptAll. (Guards against a regression that dropped the batch buffer.)
        final SubSink sink = new SubSink(scheduler, SUB);
        sink.onViewDelta(enter(0, "seed")); // pre-activation seed → buffer

        sink.beginBatch();
        sink.onViewDelta(enter(1, "reseed")); // reseed while not live → the batch buffer
        sink.endBatch(); // not live yet → folds the batch into the seed buffer

        sink.activate(scheduler.register(SUB)); // one acceptAll of seed + reseed
        scheduler.flush(SUB);
        assertEquals(List.of("reseed", "seed"), lastFlushEnterKeys(),
                "a reseed completing before activation folds into the seed and lands atomically on activate");
    }
}
