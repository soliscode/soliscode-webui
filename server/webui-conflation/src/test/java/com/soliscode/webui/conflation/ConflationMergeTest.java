/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.conflation;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.view.ViewDelta;
import com.soliscode.webui.view.ViewDeltaSink;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConflationMergeTest {

    private static final RecordKey K = RecordKey.of("k");

    private final Capturing capturing = new Capturing();
    private final ConflationScheduler scheduler = new ConflationScheduler(capturing);
    private final ViewDeltaSink sink = scheduler.register(1);

    private static <T extends ViewDelta> List<T> of(final List<ViewDelta> batch, final Class<T> type) {
        return batch.stream().filter(type::isInstance).map(type::cast).toList();
    }

    @Test
    void enterThenPatchCoalescesToOneEnterWithMergedFields() {
        sink.onViewDelta(new ViewDelta.TotalRows(1));
        sink.onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 1).string("b", "x").build()));
        sink.onViewDelta(new ViewDelta.Patch(0, K, FieldMap.builder().int64("a", 2).build()));
        scheduler.flush(1);

        final List<ViewDelta.Enter> enters = of(capturing.last, ViewDelta.Enter.class);
        assertEquals(1, enters.size());
        assertEquals(2L, enters.get(0).fields().getLong("a"));
        assertEquals("x", enters.get(0).fields().getString("b"));
        assertTrue(of(capturing.last, ViewDelta.Patch.class).isEmpty());
        assertEquals(1L, of(capturing.last, ViewDelta.TotalRows.class).get(0).total());
    }

    @Test
    void enterThenLeaveWithinOneIntervalEmitsNothingForKey() {
        sink.onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 1).build()));
        sink.onViewDelta(new ViewDelta.Leave(0, K));
        scheduler.flush(1);

        assertTrue(of(capturing.last, ViewDelta.Enter.class).isEmpty(), "transient row must not surface");
        assertTrue(of(capturing.last, ViewDelta.Leave.class).isEmpty());
    }

    @Test
    void patchesAcrossIntervalsCoalesceToOnePatchWithLatestValue() {
        seedKeyOnClient();
        sink.onViewDelta(new ViewDelta.Patch(0, K, FieldMap.builder().int64("a", 2).build()));
        sink.onViewDelta(new ViewDelta.Patch(0, K, FieldMap.builder().int64("a", 3).build()));
        scheduler.flush(1);

        final List<ViewDelta.Patch> patches = of(capturing.last, ViewDelta.Patch.class);
        assertEquals(1, patches.size());
        assertEquals(3L, patches.get(0).changed().getLong("a"), "latest value wins");
    }

    @Test
    void leaveAfterClientHasKeyEmitsLeave() {
        seedKeyOnClient();
        sink.onViewDelta(new ViewDelta.TotalRows(0));
        sink.onViewDelta(new ViewDelta.Leave(0, K));
        scheduler.flush(1);
        assertEquals(1, of(capturing.last, ViewDelta.Leave.class).size());
    }

    @Test
    void movesCoalesceToNetMove() {
        seedKeyOnClient();
        sink.onViewDelta(new ViewDelta.Move(0, 1, K));
        sink.onViewDelta(new ViewDelta.Move(1, 2, K));
        scheduler.flush(1);

        final List<ViewDelta.Move> moves = of(capturing.last, ViewDelta.Move.class);
        assertEquals(1, moves.size());
        assertEquals(0, moves.get(0).fromRank());
        assertEquals(2, moves.get(0).toRank());
    }

    @Test
    void patchThenLeaveWithinIntervalEmitsOnlyLeave() {
        seedKeyOnClient();
        sink.onViewDelta(new ViewDelta.Patch(0, K, FieldMap.builder().int64("a", 9).build()));
        sink.onViewDelta(new ViewDelta.Leave(0, K));
        scheduler.flush(1);

        assertEquals(1, of(capturing.last, ViewDelta.Leave.class).size());
        assertTrue(of(capturing.last, ViewDelta.Patch.class).isEmpty());
    }

    @Test
    void reshapingUpsertEmitsReplaceEnterNotPatch() {
        sink.onViewDelta(new ViewDelta.TotalRows(1));
        sink.onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 1).string("b", "x").build()));
        scheduler.flush(1);
        // Re-enter with a smaller column set (no "b").
        sink.onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 2).build()));
        scheduler.flush(1);

        final List<ViewDelta.Enter> enters = of(capturing.last, ViewDelta.Enter.class);
        assertEquals(1, enters.size());
        assertEquals(1, enters.get(0).fields().size(), "replace carries only the new column set");
        assertTrue(of(capturing.last, ViewDelta.Patch.class).isEmpty());
    }

    @Test
    void emptyDirtySetProducesNoFlush() {
        seedKeyOnClient();
        capturing.all.clear();
        // No deltas since the last flush.
        scheduler.flush(1);
        assertTrue(capturing.all.isEmpty(), "an idle subscription costs no frame");
    }

    private void seedKeyOnClient() {
        sink.onViewDelta(new ViewDelta.TotalRows(1));
        sink.onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 1).build()));
        scheduler.flush(1);
    }

    /** Collects flushed batches. */
    private static final class Capturing implements FlushSink {

        private final List<ViewDelta> all = new ArrayList<>();
        private List<ViewDelta> last = List.of();

        @Override
        public void onFlush(final int subId, final List<ViewDelta> deltas) {
            last = deltas;
            all.addAll(deltas);
        }
    }
}
