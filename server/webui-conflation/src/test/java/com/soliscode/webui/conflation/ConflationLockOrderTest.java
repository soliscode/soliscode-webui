/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.conflation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.view.ViewDelta;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The scheduler's lock order (#245): a subscription's state lock is a LEAF — not held while the
 * downstream sink runs — and {@code flushLock} takes over the one guarantee holding it used to give,
 * that {@code deregister} waits out an in-flight delivery. Each test names the mutation it catches.
 */
class ConflationLockOrderTest {

    private static final RecordKey K = RecordKey.of("k");
    private static final long WAIT_SECONDS = 5;

    private static FieldMap a(final long value) {
        return FieldMap.builder().int64("a", value).build();
    }

    /**
     * The view engine feeds {@code acceptAll} holding a TABLE monitor, so if delivery held the state
     * lock, a slow or blocked sink would stall that table's ingest — and a sink taking a session lock
     * closed a cycle through it. Cross-thread on purpose: on the delivering thread a monitor is
     * reentrant and would hide that it is held. Mutation: deliver inside {@code synchronized (state)}
     * → the accept blocks until the latch is released → red.
     */
    @Test
    void anAcceptForTheSameSubscriptionDoesNotWaitForADeliveryInFlight() throws Exception {
        final CountDownLatch inSink = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            inSink.countDown();
            await(release);
        });
        scheduler.register(1).onViewDelta(new ViewDelta.Enter(0, K, a(1)));
        final CompletableFuture<Void> flushing = CompletableFuture.runAsync(() -> scheduler.flush(1));
        try {
            assertTrue(inSink.await(WAIT_SECONDS, TimeUnit.SECONDS), "the flush never reached the sink");
            CompletableFuture.runAsync(() -> scheduler.acceptAll(1, List.of(new ViewDelta.Patch(0, K, a(2)))))
                    .get(WAIT_SECONDS, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
        flushing.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * D2 across the in-flight window. The change is accepted from INSIDE the sink, on the delivering
     * thread, so the interleaving is exact. Mutation: settle the client mirror to the CURRENT rows
     * (the pre-#245 {@code commit}) → the mid-delivery value is recorded as sent, the next flush is
     * empty → red. (Under the old locking this same test is red too: the monitor is reentrant.)
     */
    @Test
    void aValueAcceptedDuringDeliveryIsSentByTheNextFlush() {
        final List<List<ViewDelta>> delivered = new ArrayList<>();
        final ConflationScheduler[] ref = new ConflationScheduler[1];
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            if (delivered.isEmpty()) {
                ref[0].acceptAll(1, List.of(new ViewDelta.Patch(0, K, a(2)), new ViewDelta.TotalRows(5)));
            }
            delivered.add(List.copyOf(batch));
        });
        ref[0] = scheduler;
        scheduler.register(1).onViewDelta(new ViewDelta.Enter(0, K, a(1)));
        scheduler.flush(1);
        scheduler.flush(1);

        assertEquals(2, delivered.size(), "the mid-delivery change must produce a second batch");
        final List<ViewDelta> second = delivered.get(1);
        assertTrue(second.contains(new ViewDelta.TotalRows(5)), "the mid-delivery total: " + second);
        final ViewDelta.Patch patch = second.stream().filter(ViewDelta.Patch.class::isInstance)
                .map(ViewDelta.Patch.class::cast).findFirst().orElseThrow();
        assertEquals(2L, patch.changed().getLong("a"));
        scheduler.flush(1);
        assertEquals(2, delivered.size(), "and then nothing is left to send");
    }

    /**
     * An Error from the sink must not lose the claimed keys: they were taken out of the dirty set to be
     * sent, and were not. Mutation: restore only in {@code catch (RuntimeException)} → the keys are
     * neither sent nor dirty, the retry is empty → red.
     */
    @Test
    void anErrorFromTheSinkKeepsTheClaimedKeysForTheNextFlush() {
        final AtomicInteger calls = new AtomicInteger();
        final List<ViewDelta> delivered = new ArrayList<>();
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            if (calls.getAndIncrement() == 0) {
                throw new AssertionError("induced Error");
            }
            delivered.addAll(batch);
        });
        scheduler.register(1).onViewDelta(new ViewDelta.Enter(0, K, a(1)));
        assertThrows(AssertionError.class, () -> scheduler.flush(1));
        scheduler.flush(1);
        assertTrue(delivered.contains(new ViewDelta.Enter(0, K, a(1))), "resent after an Error: " + delivered);
    }

    /**
     * The guarantee a session relies on (re-SUBSCRIBE, a resume's gapped drop): once deregister returns,
     * nothing more is delivered for that subscription. The deregistering thread is observed BLOCKED
     * before the delivery is let go, and the order is read from one recorded list — so this is not a
     * race against the scheduler. Mutation: drop {@code flushLock} from {@code deregister} → it returns
     * while the delivery is still in the sink → the order flips → red.
     */
    @Test
    void deregisterWaitsForTheDeliveryInFlightAndNothingFollowsIt() throws Exception {
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final CountDownLatch inSink = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger deliveries = new AtomicInteger();
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            deliveries.incrementAndGet();
            inSink.countDown();
            await(release);
            events.add("delivery-ended");
        });
        final var sink = scheduler.register(1);
        sink.onViewDelta(new ViewDelta.Enter(0, K, a(1)));
        final CompletableFuture<Void> flushing = CompletableFuture.runAsync(() -> scheduler.flush(1));
        assertTrue(inSink.await(WAIT_SECONDS, TimeUnit.SECONDS), "the flush never reached the sink");

        final Thread deregistering = new Thread(() -> {
            scheduler.deregister(1);
            events.add("deregister-returned");
        }, "deregister");
        deregistering.start();
        try {
            awaitBlockedOrDone(deregistering);
        } finally {
            release.countDown();
        }
        deregistering.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        flushing.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertEquals(List.of("delivery-ended", "deregister-returned"), events);
        sink.onViewDelta(new ViewDelta.Patch(0, K, a(2)));
        scheduler.flush(1);
        scheduler.flushAll();
        assertEquals(1, deliveries.get(), "nothing is delivered after deregister returns");
    }

    /** The accessor callers use to assert their own order, and that the sink runs inside flushLock. */
    @Test
    void theSinkRunsHoldingFlushLockAndExcludingFlushesHoldsIt() {
        final List<Boolean> heldInSink = new ArrayList<>();
        final ConflationScheduler[] ref = new ConflationScheduler[1];
        final ConflationScheduler scheduler = new ConflationScheduler(
                (subId, batch) -> heldInSink.add(ref[0].flushesHeldByCurrentThread()));
        ref[0] = scheduler;
        scheduler.register(1).onViewDelta(new ViewDelta.Enter(0, K, a(1)));
        scheduler.flush(1);
        assertEquals(List.of(true), heldInSink);

        assertFalse(scheduler.flushesHeldByCurrentThread());
        final boolean[] inside = {false};
        scheduler.excludingFlushes(() -> inside[0] = scheduler.flushesHeldByCurrentThread());
        assertTrue(inside[0]);
    }

    /**
     * flushLock is reentrant for {@code deregister}, not for a nested flush: one run from inside the
     * sink would settle out of order. The sink nests ONCE (a depth flag), so the mutation — drop the
     * guard — is red on the refusal assertion, not on a runaway recursion.
     */
    @Test
    void aFlushFromInsideADeliveryIsRefusedButDeregisterIsNot() {
        final ConflationScheduler[] ref = new ConflationScheduler[1];
        final List<Throwable> nested = new ArrayList<>();
        final boolean[] nesting = {false};
        final ConflationScheduler scheduler = new ConflationScheduler((subId, batch) -> {
            if (nesting[0]) {
                return;
            }
            nesting[0] = true;
            try {
                ref[0].flush(subId);
            } catch (final IllegalStateException e) {
                nested.add(e);
            }
            ref[0].deregister(subId);   // allowed: reentrant by design
        });
        ref[0] = scheduler;
        scheduler.register(1).onViewDelta(new ViewDelta.Enter(0, K, a(1)));
        scheduler.flush(1);
        assertEquals(1, nested.size(), "the nested flush must be refused");
        assertTrue(nested.get(0).getMessage().contains("re-entered"));
    }

    private static void await(final CountDownLatch latch) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new AssertionError("latch not released");
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    /** Spin (no sleep) until {@code t} is parked on a monitor or has finished. */
    private static void awaitBlockedOrDone(final Thread t) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (t.getState() != Thread.State.BLOCKED && t.isAlive()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("deregister neither blocked nor finished: " + t.getState());
            }
            Thread.onSpinWait();
        }
    }
}
