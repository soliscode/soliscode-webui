/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.time.Duration;

/**
 * A one-shot deadline timer with an injected monotonic clock (command-router.md §dual timeouts). The
 * router arms a per-command deadline and cancels it (best-effort) when a reply wins; correctness never
 * depends on cancellation succeeding. A manual implementation drives deterministic tests.
 */
public interface DeadlineScheduler {

    /** A scheduled deadline that can be cancelled (idempotent, best-effort). */
    interface Cancellable {
        /** Best-effort: stops the deadline from firing if it has not fired yet; calling it again is a no-op. */
        void cancel();
    }

    /**
     * Monotonic nanoseconds (never wall-clock) for latency measurement and ordering.
     *
     * @return the current monotonic time, in nanoseconds from an arbitrary origin
     */
    long nowNanos();

    /**
     * Run {@code task} after {@code delay}; cancel via the returned handle.
     *
     * @param task the work to run once the delay elapses
     * @param delay how long to wait before running {@code task}
     * @return a handle that cancels the task if it has not yet run
     */
    Cancellable schedule(Runnable task, Duration delay);
}
