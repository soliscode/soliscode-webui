/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.function.LongSupplier;

/**
 * At most N log lines per window; the rest are counted, and the count rides the next line admitted.
 *
 * <p>For lines anyone can cause (#264): a socket that is refused before its HELLO authenticates costs
 * the attacker one connection and the server one log line, so without a bound the log's volume is the
 * attacker's to choose. The budget is shared by every connection — it bounds the LOG, not a client,
 * since a client can always open another socket. Suppression is never silent: the next admitted line
 * says how many were dropped, so an operator reading a quiet window can still tell it was not empty.
 * A burst that ends is reported by {@code AuthFailureLedger}'s tick, which takes the debt with
 * {@link #takeSuppressed()} within one window (ADR-0044 D4), or by the next admitted line if that comes
 * first — whichever takes it, takes all of it.
 */
final class LogBudget {

    /** {@link #admit()}'s answer for a line that must not be logged. */
    static final long SUPPRESSED = -1L;

    private final int perWindow;
    private final long windowNanos;
    private LongSupplier clock;
    private long windowStart;
    private int used;
    private long suppressed;

    LogBudget(final int linesPerWindow, final long windowLengthNanos, final LongSupplier nanoClock) {
        this.perWindow = linesPerWindow;
        this.windowNanos = windowLengthNanos;
        this.clock = nanoClock;
        this.windowStart = clock.getAsLong();
    }

    /**
     * Whether a line may be logged now. {@link #SUPPRESSED} if not; otherwise how many lines were
     * suppressed since the last one admitted (usually 0), which the caller must put in the line.
     */
    synchronized long admit() {
        final long now = clock.getAsLong();
        if (now - windowStart >= windowNanos) {
            windowStart = now;
            used = 0;
        }
        if (used >= perWindow) {
            suppressed++;
            return SUPPRESSED;
        }
        used++;
        final long dropped = suppressed;
        suppressed = 0;
        return dropped;
    }

    /**
     * Starts a fresh window on {@code nanoClock}, nothing owed — for a test that must END a window on the
     * JVM-wide instance, which runs on the real clock otherwise. Undo with {@code useClock(System::nanoTime)}.
     */
    synchronized void useClock(final LongSupplier nanoClock) {
        clock = nanoClock;
        reset();
    }

    /** The lines suppressed since the last report, which this call now reports: the count is reset. */
    synchronized long takeSuppressed() {
        final long dropped = suppressed;
        suppressed = 0;
        return dropped;
    }

    /** Starts a fresh window with nothing owed — for tests sharing the JVM-wide instance. */
    synchronized void reset() {
        windowStart = clock.getAsLong();
        used = 0;
        suppressed = 0;
    }
}
