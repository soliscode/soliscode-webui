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
        void cancel();
    }

    /** Monotonic nanoseconds (never wall-clock) for latency measurement and ordering. */
    long nowNanos();

    /** Run {@code task} after {@code delay}; cancel via the returned handle. */
    Cancellable schedule(Runnable task, Duration delay);
}
