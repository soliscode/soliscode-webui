/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.audit;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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
 * drainer virtual thread flushes on arrival: it blocks for the first event, then takes whatever else is
 * already buffered, up to {@code maxBatch} events in all, into one delegate write, retrying with backoff;
 * a batch that still fails counts as {@code reason=sink_error}. It never waits to fill a batch: events
 * that arrive while a write is running are buffered, so batches grow with the load and an idle sink adds
 * no latency. The one exception to {@code maxBatch}: when {@link #close} has to interrupt a drainer still
 * busy after its grace period, the remainder (at most the buffer's capacity) is written as one batch.
 *
 * <p>The {@link #writeSync} path bypasses the buffer — security-critical events go straight to the
 * delegate on the caller's (virtual) thread, durable on return, timed as {@code audit.sync_write_latency}.
 */
public final class AsyncAuditSink implements AuditSink, AutoCloseable {

    /** Default bounded buffer (doc 10): pathology bound, not a load bound. */
    public static final int DEFAULT_CAPACITY = 64 * 1024;
    /** Default max events per drained batch. */
    public static final int DEFAULT_MAX_BATCH = 500;
    /**
     * Default time the drainer blocks on an empty buffer before re-checking for close (ms). It bounds how
     * long a graceful close waits for the drainer to notice, not how long an event waits to be flushed.
     */
    public static final long DEFAULT_MAX_WAIT_MS = 200;
    private static final int MAX_FLUSH_RETRIES = 3;
    private static final long BACKOFF_BASE_NANOS = 10_000_000L; // 10ms

    private final AuditSink delegate;
    private final BlockingQueue<AuditEvent> buffer;
    private final int maxBatch;
    private final long maxWaitMs;
    private final Counter droppedOverflow;
    private final Counter droppedSinkError;
    private final Counter droppedShutdown;
    private final Timer batchWriteLatency;
    private final Timer syncWriteLatency;
    private final Thread drainer;
    // Lifecycle gate (Q4). `closed` is flipped by close(); `inFlight` counts write() calls that have
    // joined but not yet finished offering. A writer increments BEFORE re-checking `closed`, so a writer
    // that gets past the check is guaranteed to be observed by the drainer's exit condition — which is why
    // the drainer, not close(), owns quiescence and no spin-wait is needed anywhere.
    private volatile boolean closed;
    private final AtomicInteger inFlight = new AtomicInteger();

    /**
     * Creates a sink with the default buffer capacity, batch size and wait, and starts its drainer.
     *
     * @param durableDelegate the durable sink each drained batch and every {@link #writeSync} event goes to
     * @param registry where the drop counters, latency timers and buffer-depth gauge are registered
     */
    public AsyncAuditSink(final AuditSink durableDelegate, final MeterRegistry registry) {
        this(durableDelegate, registry, DEFAULT_CAPACITY, DEFAULT_MAX_BATCH, DEFAULT_MAX_WAIT_MS);
    }

    /**
     * Creates a sink and starts its drainer virtual thread.
     *
     * @param durableDelegate the durable sink each drained batch and every {@link #writeSync} event goes to
     * @param registry where the drop counters, latency timers and buffer-depth gauge are registered
     * @param capacity the bounded buffer's size in events; an event offered while it is full is dropped
     * @param batchSize the most events the drainer hands the delegate in one write (except the final drain
     *     after an interrupt, which takes everything left)
     * @param waitMs how long, in milliseconds, the drainer blocks on an empty buffer before re-checking for
     *     close; a batch is flushed as soon as an event arrives, with whatever else is already buffered
     * @throws IllegalArgumentException if {@code capacity} or {@code batchSize} is not positive, or
     *     {@code waitMs} is negative
     */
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
        this.droppedShutdown =
                registry.counter(Metrics.AUDIT_DROPPED, Metrics.TAG_REASON, Metrics.REASON_SHUTDOWN);
        this.batchWriteLatency = registry.timer(Metrics.AUDIT_BATCH_WRITE_LATENCY);
        this.syncWriteLatency = registry.timer(Metrics.AUDIT_SYNC_WRITE_LATENCY);
        Gauge.builder(Metrics.AUDIT_BUFFER_DEPTH, buffer, BlockingQueue::size).register(registry);
        this.drainer = Thread.ofVirtual().name("audit-drainer").start(this::drainLoop);
    }

    @Override
    public void write(final List<AuditEvent> batch) {
        if (batch.isEmpty()) {
            return;
        }
        // Register BEFORE re-checking `closed`. That ordering is what makes the gate sound: a writer that
        // passes the re-check is already visible in `inFlight`, so the drainer cannot conclude quiescence
        // and exit while this offer is still to come. Registering once per call (not per event) keeps the
        // hot path to a single increment/decrement pair.
        inFlight.incrementAndGet();
        try {
            if (closed) {
                // The sink is shutting down: there is no longer a drainer to take these. Count them so the
                // loss stays observable (Q4) rather than vanishing into a queue nobody will read.
                droppedShutdown.increment(batch.size());
                return;
            }
            int i = 0;
            for (final AuditEvent event : batch) {
                if (closed) {
                    // Re-checked PER EVENT, not once per call: a large or stalled batch could otherwise
                    // keep offering long after close() — past the drainer's final drain and past its join
                    // timeout — leaving accepted entries neither written nor counted. Stop here and count
                    // the remainder, so the Q4 invariant holds however slow the producer is.
                    droppedShutdown.increment(batch.size() - i);
                    return;
                }
                if (!buffer.offer(event)) {
                    droppedOverflow.increment();
                }
                i += 1;
            }
        } finally {
            inFlight.decrementAndGet();
        }
    }

    @Override
    public void writeSync(final AuditEvent event) {
        syncWriteLatency.record(() -> delegate.writeSync(event));
    }

    /**
     * Stop the drainer and flush whatever remains so a clean shutdown loses nothing. Graceful: setting
     * {@code closed} lets the drainer fall out of its poll within {@code maxWaitMs} and drain the buffer
     * itself — NO interrupt for a healthy drainer (an interrupt mid-write could abort an in-flight batch).
     * Only a drainer still alive after the grace period (stuck in a hung sink write) is interrupted.
     *
     * <p>close() deliberately does NOT wait on {@code inFlight} itself: the drainer's exit condition
     * already covers a writer that raced the close, so there is no spin here. A write that arrives after
     * {@code closed} is set has nowhere durable to go and is counted as
     * {@code audit.dropped{reason=shutdown}} — bounded and observable, never silent.
     */
    @Override
    public void close() {
        closed = true;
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
        // Keep draining until the sink is closed AND no writer is mid-offer AND the buffer is empty.
        // Owning the quiescence condition here (rather than having close() spin on `inFlight`) means a
        // write that raced close is still collected: the loop simply does not exit while it is in flight.
        while (!closed || inFlight.get() > 0 || !buffer.isEmpty()) {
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
        // Shutdown: drain whatever is still buffered (we were closed, or interrupted mid-poll).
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
