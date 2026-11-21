/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.audit;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.observability.Metrics;
import com.soliscode.webui.repository.AuditEvent;
import com.soliscode.webui.repository.AuditSeverity;
import com.soliscode.webui.repository.AuditSink;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class AsyncAuditSinkTest {

    /** A delegate that records writes; its async-write path can be gated to back the buffer up. */
    private static final class RecordingSink implements AuditSink {
        private final List<AuditEvent> written = new CopyOnWriteArrayList<>();
        private final AtomicInteger syncWrites = new AtomicInteger();
        private volatile CountDownLatch gate;
        private volatile boolean failWrites;

        @Override
        public void write(final List<AuditEvent> batch) {
            if (failWrites) {
                throw new IllegalStateException("sink unavailable");
            }
            final CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            written.addAll(batch);
        }

        @Override
        public void writeSync(final AuditEvent event) {
            syncWrites.incrementAndGet();
            written.add(event);
        }
    }

    private static AuditEvent event(final int i) {
        return new AuditEvent(
                UUID.randomUUID(), i, i, "u", "s", "", "app", "action", AuditSeverity.INFO, "");
    }

    private static void awaitUntil(final BooleanSupplier condition, final long timeoutMs) {
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                fail("condition not met within " + timeoutMs + "ms");
            }
            LockSupport.parkNanos(1_000_000L);
        }
    }

    private static double dropped(final SimpleMeterRegistry registry) {
        return registry.counter(Metrics.AUDIT_DROPPED, Metrics.TAG_REASON, Metrics.REASON_OVERFLOW).count()
                + registry.counter(Metrics.AUDIT_DROPPED, Metrics.TAG_REASON, Metrics.REASON_SINK_ERROR)
                        .count()
                + registry.counter(Metrics.AUDIT_DROPPED, Metrics.TAG_REASON, Metrics.REASON_SHUTDOWN)
                        .count();
    }

    @Test
    void batchesAsyncWritesThroughToTheDelegate() {
        final RecordingSink delegate = new RecordingSink();
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (AsyncAuditSink sink = new AsyncAuditSink(delegate, registry)) {
            sink.write(IntStream.range(0, 50).mapToObj(AsyncAuditSinkTest::event).toList());
            awaitUntil(() -> delegate.written.size() == 50, 5_000);
        }
        assertEquals(50, delegate.written.size());
    }

    /**
     * The drainer flushes on arrival (#337): a lone event reaches the delegate without waiting for a full
     * batch or for the poll timeout. With a 3s timeout and a 500-event batch, a size-or-time drainer
     * would hold this event for the full 3s. The test takes about 3s: close() waits out the drainer's poll.
     */
    @Test
    void flushesALoneEventOnArrivalWithoutWaitingToFillABatch() {
        final RecordingSink delegate = new RecordingSink();
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final long waitMs = 3_000;
        try (AsyncAuditSink sink = new AsyncAuditSink(delegate, registry, 64, 500, waitMs)) {
            sink.write(List.of(event(1)));
            awaitUntil(() -> delegate.written.size() == 1, waitMs - 500);
        }
        assertEquals(1, delegate.written.size());
    }

    @Test
    void writeSyncBypassesTheBufferAndIsTimed() {
        final RecordingSink delegate = new RecordingSink();
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (AsyncAuditSink sink = new AsyncAuditSink(delegate, registry)) {
            sink.writeSync(event(1));
            // Synchronous: already durable on return, not buffered.
            assertEquals(1, delegate.syncWrites.get());
            assertTrue(registry.timer(Metrics.AUDIT_SYNC_WRITE_LATENCY).count() >= 1);
        }
    }

    @Test
    void overflowIsBoundedAndCountedNeverSilentQ4() {
        final RecordingSink delegate = new RecordingSink();
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final CountDownLatch gate = new CountDownLatch(1);
        delegate.gate = gate; // the drainer's first write blocks, so the small buffer backs up
        final int total = 2_000;
        try (AsyncAuditSink sink = new AsyncAuditSink(delegate, registry, 8, 500, 20)) {
            sink.write(IntStream.range(0, total).mapToObj(AsyncAuditSinkTest::event).toList());
            awaitUntil(() -> dropped(registry) > 0, 5_000); // overflow occurred (bounded buffer)
            gate.countDown(); // release the drainer so it flushes what it buffered
            // Let the pipeline settle before close so nothing is in flight: every offered event is now
            // either durably written or drop-counted. No silent loss (the Q4 invariant).
            awaitUntil(() -> delegate.written.size() + (int) dropped(registry) == total, 5_000);
        }
        assertTrue(dropped(registry) > 0, "expected bounded overflow drops");
        assertEquals(
                total,
                delegate.written.size() + (int) dropped(registry),
                "Q4: written + dropped must equal offered");
    }

    @Test
    void countsSinkErrorsAfterRetriesAndNeverLosesSilently() {
        final RecordingSink delegate = new RecordingSink();
        delegate.failWrites = true; // every async write throws — exhaust retries, then drop-count
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final int total = 20;
        try (AsyncAuditSink sink = new AsyncAuditSink(delegate, registry)) {
            sink.write(IntStream.range(0, total).mapToObj(AsyncAuditSinkTest::event).toList());
            awaitUntil(() -> dropped(registry) >= total, 5_000);
        }
        assertEquals(0, delegate.written.size());
        assertEquals(
                total,
                delegate.written.size() + (int) dropped(registry),
                "Q4: a permanently-failing sink drop-counts, never silently loses");
    }

    @Test
    void rejectsInvalidConfiguration() {
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        assertThrows(
                IllegalArgumentException.class,
                () -> new AsyncAuditSink(new RecordingSink(), registry, 0, 500, 200));
    }

    // ── #82: close() must not strand an event that raced it ──────────────────────────────────────

    /**
     * A writer racing close() must never leave an event stranded in the buffer: previously `write()`
     * offered regardless of lifecycle, so an offer landing after the drainer's final pass was neither
     * written nor drop-counted — offered, and then silently gone. The drainer now owns the quiescence
     * condition, so an in-flight write is still collected.
     */
    @Test
    void doesNotStrandEventsOfferedWhileCloseIsRunningQ4() throws Exception {
        for (int attempt = 0; attempt < 25; attempt++) {   // repeat: this is a timing race
            final RecordingSink delegate = new RecordingSink();
            final SimpleMeterRegistry registry = new SimpleMeterRegistry();
            final int perWriter = 20;
            final int writers = 4;
            final CountDownLatch start = new CountDownLatch(1);
            final AtomicInteger offered = new AtomicInteger();
            final List<Thread> threads = new ArrayList<>();
            final AsyncAuditSink sink = new AsyncAuditSink(delegate, registry, 4096, 64, 5);
            for (int w = 0; w < writers; w++) {
                final Thread t = Thread.ofVirtual().unstarted(() -> {
                    try {
                        start.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < perWriter; i++) {
                        sink.write(List.of(event(i)));
                        offered.incrementAndGet();
                    }
                });
                threads.add(t);
                t.start();
            }
            start.countDown();
            Thread.ofVirtual().start(sink::close).join();   // close concurrently with the writers
            for (final Thread t : threads) {
                t.join();
            }
            assertEquals(offered.get(), delegate.written.size() + (int) dropped(registry),
                    "Q4: every offered event must be either written or drop-counted, attempt " + attempt);
        }
    }

    /** A write that arrives after close is counted as a shutdown drop, not silently swallowed. */
    @Test
    void countsAWriteThatArrivesAfterCloseAsAShutdownDrop() {
        final RecordingSink delegate = new RecordingSink();
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final AsyncAuditSink sink = new AsyncAuditSink(delegate, registry, 64, 8, 5);
        sink.close();

        sink.write(List.of(event(1), event(2)));

        assertEquals(2.0,
                registry.counter(Metrics.AUDIT_DROPPED, Metrics.TAG_REASON, Metrics.REASON_SHUTDOWN).count(),
                "a post-close write is dropped, and counted so the loss is observable");
        assertTrue(delegate.written.isEmpty(), "nothing reaches the delegate after close");
    }

    /** Everything buffered before close is still flushed — close stays graceful, not lossy. */
    @Test
    void flushesEverythingBufferedBeforeClose() {
        final RecordingSink delegate = new RecordingSink();
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final int total = 500;
        try (AsyncAuditSink sink = new AsyncAuditSink(delegate, registry, 4096, 64, 5)) {
            sink.write(IntStream.range(0, total).mapToObj(AsyncAuditSinkTest::event).toList());
        }   // close() drains
        assertEquals(total, delegate.written.size(), "a graceful close loses nothing");
        assertEquals(0.0, dropped(registry), "and drops nothing");
    }

    /**
     * A large batch racing close() still satisfies the Q4 invariant.
     *
     * <p><strong>What this does NOT prove:</strong> the per-event {@code closed} re-check in
     * {@code write()}. That check guards a narrower case — a writer holding {@code inFlight} past
     * close()'s 5s join, after which the drainer is interrupted and later offers could strand. Here the
     * writer holds {@code inFlight} for the whole batch, so the drainer keeps draining until it finishes
     * and the invariant holds with or without the re-check (verified by disabling it: this test still
     * passes). Reproducing the real edge needs a producer stalled beyond the join timeout, which is not
     * worth a >5s test; the re-check is defence in depth, correct by inspection, not pinned here.
     */
    @Test
    void aLargeBatchStopsOfferingOnceClosedQ4() throws Exception {
        final RecordingSink delegate = new RecordingSink();
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final int total = 200_000;                       // big enough to still be looping when close lands
        final AsyncAuditSink sink = new AsyncAuditSink(delegate, registry, 4096, 64, 5);
        final List<AuditEvent> big = IntStream.range(0, total).mapToObj(AsyncAuditSinkTest::event).toList();

        final Thread writer = Thread.ofVirtual().start(() -> sink.write(big));
        // Wait until the batch is genuinely IN PROGRESS before closing. Without this the close wins the
        // race outright, every event is shutdown-dropped, and the invariant holds vacuously (0 written +
        // 200k dropped) — which would exercise nothing the simple post-close test does not already cover.
        awaitUntil(() -> !delegate.written.isEmpty(), 5_000);
        sink.close();                                    // now lands mid-batch
        writer.join();

        assertTrue(delegate.written.size() > 0, "precondition: close landed mid-batch, not before it");
        assertTrue(delegate.written.size() < total, "precondition: close did cut the batch short");
        assertEquals(total, delegate.written.size() + (int) dropped(registry),
                "Q4: every event in the batch is either written or drop-counted");
    }
}
