/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith.notification;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A bounded, single-consumer mailbox for one session: tasks run one at a time, in enqueue order, on a
 * shared executor (conflation-scheduler.md ORDERED semantics — notifications are delivered in order,
 * never reordered). Only one drain runs per mailbox at a time (the {@code draining} latch), so a slow
 * session stalls only its own queue, never the publisher or other sessions. The queue is bounded:
 * overflow drops the newest task and counts it (observable loss) rather than growing without bound.
 *
 * <p>Overflow episodes (#51): the FIRST drop of an episode fires {@code onGap} once (with the mailbox's
 * cumulative drop count) so the session can be told to heal via {@code NOTIFICATION_GAP} → recent()
 * backfill; the episode {@link #rearm re-arms} when the queue fully drains or when a served
 * {@code NOTIFICATIONS_GET} consumed the signal (healServed), whichever comes first — so a persistently
 * slow session gets one signal per heal round-trip, not one per drop.
 */
final class SessionMailbox {

    private static final Logger LOG = LoggerFactory.getLogger(SessionMailbox.class);

    private final Queue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger size = new AtomicInteger();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final AtomicBoolean overflowed = new AtomicBoolean();
    private final AtomicLong droppedLocal = new AtomicLong();
    private final Executor executor;
    private final int capacity;
    private final AtomicLong dropped;
    private final LongConsumer onGap;

    SessionMailbox(final Executor deliveryExecutor, final int depth, final AtomicLong droppedCounter) {
        this(deliveryExecutor, depth, droppedCounter, count -> { });
    }

    SessionMailbox(final Executor deliveryExecutor, final int depth, final AtomicLong droppedCounter,
            final LongConsumer gapSignal) {
        this.executor = deliveryExecutor;
        this.capacity = depth;
        this.dropped = droppedCounter;
        this.onGap = gapSignal;
    }

    void enqueue(final Runnable task) {
        // CAS admission so size never exceeds capacity and we never spuriously drop with room to spare.
        int current;
        do {
            current = size.get();
            if (current >= capacity) {
                dropped.incrementAndGet();
                final long total = droppedLocal.incrementAndGet();
                if (overflowed.compareAndSet(false, true)) {
                    // Observable, bounded-memory loss: a slow client's notifications are dropped rather
                    // than queued without bound. The gap signal starts the client's heal (#51); it fires
                    // once per episode, on the episode's first drop.
                    LOG.warn("notification mailbox full (capacity {}); dropping for a slow session", capacity);
                    onGap.accept(total);
                }
                return;
            }
        } while (!size.compareAndSet(current, current + 1));
        queue.add(task);
        scheduleDrain();
    }

    /** Ends the current overflow episode (full drain / healServed): the next drop signals a new gap. */
    void rearm() {
        overflowed.set(false);
    }

    /** Cumulative deliveries this mailbox has dropped (the NOTIFICATION_GAP diagnostic payload). */
    long droppedCount() {
        return droppedLocal.get();
    }

    private void scheduleDrain() {
        if (draining.compareAndSet(false, true)) {
            try {
                executor.execute(this::drain);
            } catch (final RejectedExecutionException e) {
                // Executor shut down: clear the latch so a later enqueue can retry rather than wedging.
                draining.set(false);
            }
        }
    }

    private void drain() {
        try {
            Runnable task;
            while ((task = queue.poll()) != null) {
                size.decrementAndGet();
                try {
                    task.run();
                } catch (final RuntimeException e) {
                    LOG.warn("notification delivery failed", e);
                }
            }
        } finally {
            draining.set(false);
            // A task enqueued during the window between the last poll and clearing the latch must still
            // be drained; re-schedule if so (compareAndSet guards against double-scheduling). A fully
            // drained queue ends the overflow episode (#51): the client caught up, so a later drop is a
            // NEW gap worth signaling. The drop-count guard narrows the stale-rearm race (empty observed,
            // then a producer refills and drops before rearm() — clearing THAT new episode would emit a
            // duplicate gap). The guard is not airtight, and does not need to be: a rare duplicate gap
            // costs one extra idempotent heal; the signal is at-least-once per loss window, never missed
            // (rearm can only enable signaling, never suppress it).
            final long droppedBefore = droppedLocal.get();
            if (!queue.isEmpty()) {
                scheduleDrain();
            } else if (droppedLocal.get() == droppedBefore) {
                rearm();
            }
        }
    }
}
