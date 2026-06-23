package com.soliscode.webui.audit;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import com.soliscode.webui.observability.Metrics;
import com.soliscode.webui.repository.AuditEvent;
import com.soliscode.webui.repository.AuditSink;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * The async batching {@link AuditSink} (repository-and-audit.md §Async batching path). Wraps a durable
 * delegate (e.g. {@link SqlAuditSink}). The {@link #write} path enqueues into a bounded MPSC buffer and
 * returns immediately — it NEVER backpressures the data path; when the buffer is full, events are counted
 * into {@code audit.dropped{reason=overflow}} and lost (Q4: bounded, observable, never silent). A single
 * drainer virtual thread batches (≤ {@code maxBatch} events or ≤ {@code maxWaitMs}, whichever first) into
 * one delegate write, retrying with backoff; a batch that still fails counts as {@code reason=sink_error}.
 *
 * <p>The {@link #writeSync} path bypasses the buffer — security-critical events go straight to the
 * delegate on the caller's (virtual) thread, durable on return, timed as {@code audit.sync_write_latency}.
 */
public final class AsyncAuditSink implements AuditSink, AutoCloseable {

    /** Default bounded buffer (doc 10): pathology bound, not a load bound. */
    public static final int DEFAULT_CAPACITY = 64 * 1024;
    /** Default max events per drained batch. */
    public static final int DEFAULT_MAX_BATCH = 500;
    /** Default max wait before flushing a partial batch (ms). */
    public static final long DEFAULT_MAX_WAIT_MS = 200;
    private static final int MAX_FLUSH_RETRIES = 3;
    private static final long BACKOFF_BASE_NANOS = 10_000_000L; // 10ms

    private final AuditSink delegate;
    private final BlockingQueue<AuditEvent> buffer;
    private final int maxBatch;
    private final long maxWaitMs;
    private final Counter droppedOverflow;
    private final Counter droppedSinkError;
    private final Timer batchWriteLatency;
    private final Timer syncWriteLatency;
    private final Thread drainer;
    private volatile boolean running = true;

    public AsyncAuditSink(final AuditSink durableDelegate, final MeterRegistry registry) {
        this(durableDelegate, registry, DEFAULT_CAPACITY, DEFAULT_MAX_BATCH, DEFAULT_MAX_WAIT_MS);
    }

    public AsyncAuditSink(
            final AuditSink durableDelegate,
            final MeterRegistry registry,
            final int capacity,
            final int batchSize,
            final long waitMs) {
        if (capacity <= 0 || batchSize <= 0 || waitMs < 0) {
            throw new IllegalArgumentException(
                    "capacity/batchSize must be > 0 and waitMs >= 0; got "
                            + capacity + "/" + batchSize + "/" + waitMs);
        }
        this.delegate = durableDelegate;
        this.buffer = new ArrayBlockingQueue<>(capacity);
        this.maxBatch = batchSize;
        this.maxWaitMs = waitMs;
        this.droppedOverflow =
                registry.counter(Metrics.AUDIT_DROPPED, Metrics.TAG_REASON, Metrics.REASON_OVERFLOW);
        this.droppedSinkError =
                registry.counter(Metrics.AUDIT_DROPPED, Metrics.TAG_REASON, Metrics.REASON_SINK_ERROR);
        this.batchWriteLatency = registry.timer(Metrics.AUDIT_BATCH_WRITE_LATENCY);
        this.syncWriteLatency = registry.timer(Metrics.AUDIT_SYNC_WRITE_LATENCY);
        Gauge.builder(Metrics.AUDIT_BUFFER_DEPTH, buffer, BlockingQueue::size).register(registry);
        this.drainer = Thread.ofVirtual().name("audit-drainer").start(this::drainLoop);
    }

    @Override
    public void write(final List<AuditEvent> batch) {
        for (final AuditEvent event : batch) {
            if (!buffer.offer(event)) {
                droppedOverflow.increment();
            }
        }
    }

    @Override
    public void writeSync(final AuditEvent event) {
        syncWriteLatency.record(() -> delegate.writeSync(event));
    }

    /**
     * Stop the drainer and flush whatever remains so a clean shutdown loses nothing. Graceful: clearing
     * {@code running} lets the drainer fall out of its poll within {@code maxWaitMs} and drain the buffer
     * itself — NO interrupt for a healthy drainer (an interrupt mid-write could abort an in-flight batch).
     * Only a drainer still alive after the grace period (stuck in a hung sink write) is interrupted.
     */
    @Override
    public void close() {
        running = false;
        try {
            drainer.join(Duration.ofSeconds(5));
            if (drainer.isAlive()) {
                drainer.interrupt();
                drainer.join(Duration.ofSeconds(1));
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void drainLoop() {
        final List<AuditEvent> batch = new ArrayList<>(maxBatch);
        while (running) {
            try {
                final AuditEvent first = buffer.poll(maxWaitMs, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.add(first);
                buffer.drainTo(batch, maxBatch - 1);
                flush(batch);
                batch.clear();
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (final RuntimeException e) {
                // The drainer must never die silently and stop all draining: count the in-hand batch
                // (preserving the Q4 invariant — written + dropped == offered) and keep going. flush()
                // already absorbs delegate failures; this is the backstop for anything else.
                droppedSinkError.increment(batch.size());
                batch.clear();
            }
        }
        // Shutdown: drain whatever is still buffered (running went false, or we were interrupted).
        buffer.drainTo(batch);
        if (!batch.isEmpty()) {
            flush(batch);
        }
    }

    /** Write a batch through the delegate, retrying with backoff; a batch that never lands is drop-counted. */
    private void flush(final List<AuditEvent> batch) {
        for (int attempt = 0; ; attempt++) {
            try {
                final long start = System.nanoTime();
                delegate.write(batch);
                batchWriteLatency.record(Duration.ofNanos(System.nanoTime() - start));
                return;
            } catch (final RuntimeException ex) {
                if (attempt >= MAX_FLUSH_RETRIES) {
                    droppedSinkError.increment(batch.size());
                    return;
                }
                LockSupport.parkNanos(BACKOFF_BASE_NANOS << attempt);
            }
        }
    }
}
