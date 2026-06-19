package com.soliscode.webui.monolith.notification;

import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A bounded, single-consumer mailbox for one session: tasks run one at a time, in enqueue order, on a
 * shared executor (conflation-scheduler.md ORDERED semantics — notifications are delivered in order,
 * never reordered). Only one drain runs per mailbox at a time (the {@code draining} latch), so a slow
 * session stalls only its own queue, never the publisher or other sessions. The queue is bounded:
 * overflow drops the newest task and counts it (observable loss) rather than growing without bound —
 * "never drop" and bounded memory can't both hold without a gap/heal path, which is a later phase.
 */
final class SessionMailbox {

    private static final Logger log = LoggerFactory.getLogger(SessionMailbox.class);

    private final Queue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger size = new AtomicInteger();
    private final AtomicBoolean draining = new AtomicBoolean();
    private final AtomicBoolean overflowed = new AtomicBoolean();
    private final Executor executor;
    private final int capacity;
    private final AtomicLong dropped;

    SessionMailbox(final Executor deliveryExecutor, final int depth, final AtomicLong droppedCounter) {
        this.executor = deliveryExecutor;
        this.capacity = depth;
        this.dropped = droppedCounter;
    }

    void enqueue(final Runnable task) {
        // CAS admission so size never exceeds capacity and we never spuriously drop with room to spare.
        int current;
        do {
            current = size.get();
            if (current >= capacity) {
                dropped.incrementAndGet();
                if (overflowed.compareAndSet(false, true)) {
                    // Observable, bounded-memory loss: a slow client's notifications are dropped rather
                    // than queued without bound. Client recovery (recent() backfill / resume healing) is
                    // a later phase; until then this drop is visible, not silent.
                    log.warn("notification mailbox full (capacity {}); dropping for a slow session", capacity);
                }
                return;
            }
        } while (!size.compareAndSet(current, current + 1));
        queue.add(task);
        scheduleDrain();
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
                    log.warn("notification delivery failed", e);
                }
            }
        } finally {
            draining.set(false);
            // A task enqueued during the window between the last poll and clearing the latch must still
            // be drained; re-arm if so (compareAndSet guards against double-scheduling).
            if (!queue.isEmpty()) {
                scheduleDrain();
            }
        }
    }
}
