/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.conflation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.view.ViewDelta;
import com.soliscode.webui.view.ViewDeltaSink;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConflationLifecycleTest {

    private static final RecordKey K = RecordKey.of("k");

    @Test
    void startRejectsNonPositiveCadenceAndCloseIsSafeWithoutTimer() {
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> { });
        assertThrows(IllegalArgumentException.class, () -> scheduler.start(0));
        scheduler.close();
    }

    @Test
    void timerFlushesDirtySubscriptions() throws InterruptedException {
        final CountDownLatch flushed = new CountDownLatch(1);
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> flushed.countDown());
        final ViewDeltaSink sink = scheduler.register(1);
        sink.onViewDelta(new ViewDelta.TotalRows(1));
        sink.onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 1).build()));
        scheduler.start(20);
        try {
            assertTrue(flushed.await(2, TimeUnit.SECONDS), "timer should flush the dirty subscription");
        } finally {
            scheduler.close();
        }
    }

    @Test
    void flushOfUnknownSubscriptionIsANoOp() {
        final ConflationScheduler scheduler = new ConflationScheduler(
                (subId, batch) -> { throw new AssertionError("must not flush"); });
        scheduler.flush(99);
        scheduler.flushAll();
    }

    @Test
    void deregisterStopsFlushing() {
        final AtomicInteger flushes = new AtomicInteger();
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> flushes.incrementAndGet());
        final ViewDeltaSink sink = scheduler.register(1);
        sink.onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 1).build()));
        scheduler.deregister(1);
        scheduler.flush(1);
        scheduler.flushAll();
        assertEquals(0, flushes.get());
    }

    @Test
    void downstreamFailureIsContained() {
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            throw new IllegalStateException("induced downstream failure");
        });
        final ViewDeltaSink sink = scheduler.register(1);
        sink.onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 1).build()));
        // Must not propagate.
        scheduler.flush(1);
    }

    @Test
    void aFailedFlushResendsTheLatestValueOnTheNextFlush() {
        final AtomicInteger calls = new AtomicInteger();
        final List<ViewDelta> delivered = new ArrayList<>();
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            if (calls.getAndIncrement() == 0) {
                throw new IllegalStateException("first delivery fails");
            }
            delivered.addAll(batch);
        });
        final ViewDeltaSink sink = scheduler.register(1);
        sink.onViewDelta(new ViewDelta.TotalRows(1));
        sink.onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 1).build()));
        scheduler.flush(1);
        assertTrue(delivered.isEmpty(), "nothing delivered when the flush fails");
        // The dirty state was retained, so the retry resends the latest value (D2).
        scheduler.flush(1);
        assertTrue(delivered.stream().anyMatch(d -> d instanceof ViewDelta.Enter),
                "latest value must be resent after a failed flush");
    }

    /**
     * #257: the cadence timer's task must never throw — a periodic task that throws is cancelled for
     * good, and the session silently stops flushing. Mutation: remove the per-subscription catch in
     * {@code flushAll} → the first Error cancels the timer → the latch never opens → red.
     */
    @Test
    void theTimerOutlivesAnErrorFromTheSink() throws InterruptedException {
        final AtomicInteger calls = new AtomicInteger();
        final CountDownLatch deliveredAfterTheError = new CountDownLatch(1);
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            if (calls.getAndIncrement() == 0) {
                throw new AssertionError("induced Error on the timer thread");
            }
            deliveredAfterTheError.countDown();
        });
        scheduler.register(1).onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 1).build()));
        scheduler.start(20);
        try {
            assertTrue(deliveredAfterTheError.await(5, TimeUnit.SECONDS),
                    "the timer must keep flushing after a sink Error");
        } finally {
            scheduler.close();
        }
    }

    /** One subscription's failure does not stop the others in the same pass. Mutation: as above → red. */
    @Test
    void flushAllIsolatesEachSubscription() {
        final List<Integer> delivered = new ArrayList<>();
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            if (subId == 1) {
                throw new AssertionError("sub 1 always fails");
            }
            delivered.add(subId);
        });
        scheduler.register(1).onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 1).build()));
        scheduler.register(2).onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 2).build()));
        scheduler.flushAll();
        assertEquals(List.of(2), delivered);
        assertTrue(scheduler.failing(1));
        assertFalse(scheduler.failing(2));
    }

    /** The streak that keys the log-once policy: set on failure, cleared by success and by deregister. */
    @Test
    void aFailureStreakIsClearedBySuccessAndByDeregister() {
        final AtomicInteger calls = new AtomicInteger();
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            if (calls.getAndIncrement() < 2) {
                throw new IllegalStateException("fails twice");
            }
        });
        scheduler.register(1).onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 1).build()));
        scheduler.flushAll();
        scheduler.flushAll();
        assertTrue(scheduler.failing(1), "still failing after two attempts");
        scheduler.flushAll();
        assertFalse(scheduler.failing(1), "a delivery ends the streak");

        final ConflationScheduler always = new ConflationScheduler((subId, batch) -> {
            throw new IllegalStateException("always");
        });
        always.register(3).onViewDelta(new ViewDelta.Enter(0, K, FieldMap.builder().int64("a", 1).build()));
        always.flushAll();
        assertTrue(always.failing(3));
        always.deregister(3);
        assertFalse(always.failing(3), "deregister forgets the streak");
    }

    @Test
    void acceptAllIngestsABatchAtomicallyAndIgnoresUnknownOrInactiveSubs() {
        final List<ViewDelta> delivered = new ArrayList<>();
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> delivered.addAll(batch));
        scheduler.register(1);
        scheduler.acceptAll(1, List.of(
                new ViewDelta.TotalRows(2),
                new ViewDelta.Enter(0, RecordKey.of("a"), FieldMap.builder().int64("v", 1).build()),
                new ViewDelta.Enter(1, RecordKey.of("b"), FieldMap.builder().int64("v", 2).build())));
        scheduler.flush(1);
        assertEquals(2, delivered.stream().filter(d -> d instanceof ViewDelta.Enter).count());

        // Unknown and deregistered subscriptions are no-ops.
        scheduler.acceptAll(99, List.of(new ViewDelta.TotalRows(1)));
        scheduler.deregister(1);
        scheduler.acceptAll(1, List.of(new ViewDelta.Enter(2, RecordKey.of("c"), FieldMap.empty())));
    }

    @Test
    void startTwiceIsRejected() {
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> { });
        scheduler.start(50);
        try {
            assertThrows(IllegalStateException.class, () -> scheduler.start(50));
        } finally {
            scheduler.close();
        }
    }

    @Test
    void flushAllFlushesEverySubscription() {
        final List<Integer> flushedSubs = new ArrayList<>();
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> flushedSubs.add(subId));
        final ViewDeltaSink a = scheduler.register(1);
        final ViewDeltaSink b = scheduler.register(2);
        a.onViewDelta(new ViewDelta.Enter(0, RecordKey.of("a"), FieldMap.builder().int64("v", 1).build()));
        b.onViewDelta(new ViewDelta.Enter(0, RecordKey.of("b"), FieldMap.builder().int64("v", 2).build()));
        scheduler.flushAll();
        assertEquals(2, flushedSubs.size());
        assertTrue(flushedSubs.containsAll(List.of(1, 2)));
    }

    @Test
    void byteArrayFieldChangesAreDiffedExactly() {
        final List<ViewDelta> last = new ArrayList<>();
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            last.clear();
            last.addAll(batch);
        });
        final ViewDeltaSink sink = scheduler.register(1);
        sink.onViewDelta(new ViewDelta.TotalRows(1));
        sink.onViewDelta(new ViewDelta.Enter(0, K,
                FieldMap.builder().int64("a", 1).put("data", new byte[] {1, 2}).build()));
        scheduler.flush(1);

        // Change only the bytes column.
        sink.onViewDelta(new ViewDelta.Patch(0, K, FieldMap.builder().put("data", new byte[] {9, 9}).build()));
        scheduler.flush(1);
        ViewDelta.Patch patch = onlyPatch(last);
        assertArrayEquals(new byte[] {9, 9}, patch.changed().getBytes("data"));

        // Change only 'a'; the unchanged bytes column must be excluded from the diff.
        sink.onViewDelta(new ViewDelta.Patch(0, K, FieldMap.builder().int64("a", 2).build()));
        scheduler.flush(1);
        patch = onlyPatch(last);
        assertEquals(2L, patch.changed().getLong("a"));
        assertFalse(patch.changed().has("data"), "unchanged bytes column excluded from patch");
    }

    private static ViewDelta.Patch onlyPatch(final List<ViewDelta> batch) {
        return batch.stream()
                .filter(ViewDelta.Patch.class::isInstance)
                .map(ViewDelta.Patch.class::cast)
                .findFirst()
                .orElseThrow();
    }
}
