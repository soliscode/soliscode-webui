package com.soliscode.webui.audit;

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
                UUID.randomUUID(), i, i, "u", "s", "app", "action", AuditSeverity.INFO, "");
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
    void overflowIsBoundedAndCounted_neverSilent_Q4() {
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
}
