/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.supervise;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Restart decision for one supervised source (plugin-host.md §Supervision): exponential backoff
 * (base → ×2 each consecutive failure, capped), jittered, bounded by a sliding-window failure budget.
 * After {@code budget} restarts within {@code budgetWindow} the next failure gives up — the supervisor
 * parks the source in {@code FAILED} rather than hot-looping. A healthy interval resets the backoff
 * escalation but not the window (a source that flaps healthy between crashes still exhausts its budget;
 * a genuinely stable source ages its restarts out of the window).
 *
 * <p>Stateful and not thread-safe: one instance per source, driven from the supervisor's single
 * scheduling thread.
 */
public final class RestartPolicy {

    /** Jitter adds up to this fraction on top of the capped backoff, spreading retries. */
    private static final double JITTER_RATIO = 0.2;

    private final long baseMillis;
    private final long maxMillis;
    private final int budget;
    private final Duration budgetWindow;
    private final DoubleSupplier jitter;

    private final Deque<Instant> restarts = new ArrayDeque<>();
    private int consecutiveFailures;

    /**
     * A policy with no restarts recorded yet.
     *
     * @param baseBackoff   the backoff before the first restart of a run of failures; positive
     * @param maxBackoff    the cap the doubling stops at, before jitter; at least {@code baseBackoff}
     * @param restartBudget how many restarts the window allows before the next failure gives up; at least 1
     * @param window        the sliding window the budget counts restarts in; positive
     * @param jitterSource  a value in [0, 1] (clamped) per backoff; the jitter adds up to 20% of the capped
     *                      backoff on top
     * @throws IllegalArgumentException when a duration is not positive, {@code maxBackoff} is below
     *                                  {@code baseBackoff}, or {@code restartBudget} is below 1
     */
    public RestartPolicy(final Duration baseBackoff, final Duration maxBackoff, final int restartBudget,
            final Duration window, final DoubleSupplier jitterSource) {
        this.baseMillis = positive(baseBackoff, "baseBackoff");
        this.maxMillis = positive(maxBackoff, "maxBackoff");
        if (maxMillis < baseMillis) {
            throw new IllegalArgumentException("maxBackoff must be ≥ baseBackoff");
        }
        if (restartBudget < 1) {
            throw new IllegalArgumentException("budget must be ≥ 1");
        }
        this.budget = restartBudget;
        this.budgetWindow = Objects.requireNonNull(window, "budgetWindow");
        if (window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("budgetWindow must be positive");
        }
        this.jitter = Objects.requireNonNull(jitterSource, "jitter");
    }

    /**
     * Production defaults: 1 s → 60 s backoff, 5 restarts per 10 minutes, random jitter.
     *
     * @return a fresh policy; each source needs its own, as the policy is stateful
     */
    public static RestartPolicy defaults() {
        return new RestartPolicy(Duration.ofSeconds(1), Duration.ofSeconds(60), 5,
                Duration.ofMinutes(10), () -> ThreadLocalRandom.current().nextDouble());
    }

    /**
     * Deterministic variant for tests: no jitter (backoff is exactly the capped exponential).
     *
     * @param baseBackoff  the backoff before the first restart of a run of failures; positive
     * @param maxBackoff   the cap the doubling stops at; at least {@code baseBackoff}
     * @param budget       how many restarts the window allows before the next failure gives up; at least 1
     * @param budgetWindow the sliding window the budget counts restarts in; positive
     * @return a fresh policy with no restarts recorded
     * @throws IllegalArgumentException as
     *         {@link #RestartPolicy(Duration, Duration, int, Duration, DoubleSupplier) the constructor} does
     */
    public static RestartPolicy withoutJitter(final Duration baseBackoff, final Duration maxBackoff,
            final int budget, final Duration budgetWindow) {
        return new RestartPolicy(baseBackoff, maxBackoff, budget, budgetWindow, () -> 0.0);
    }

    /**
     * Record a failure at {@code now} and decide: restart after a backoff, or give up because the
     * budget is spent. Evicts restarts older than the window first, so the budget is a true sliding
     * window.
     *
     * @param now when the failure happened, by the supervisor's clock
     * @return restart after the backoff for this run of failures, or give up when the window's budget is spent
     */
    public Decision onFailure(final Instant now) {
        Objects.requireNonNull(now, "now");
        evictBefore(now.minus(budgetWindow));
        if (restarts.size() >= budget) {
            return Decision.giveUp();
        }
        restarts.addLast(now);
        consecutiveFailures++;
        return Decision.restartAfter(backoffFor(consecutiveFailures));
    }

    /** A healthy poll: reset the backoff escalation (the next failure starts at the base again). */
    public void onHealthy() {
        consecutiveFailures = 0;
    }

    /** The capped, jittered backoff for the n-th consecutive failure (n ≥ 1). */
    Duration backoffFor(final int consecutive) {
        final int exponent = Math.min(Math.max(consecutive, 1) - 1, 30);
        final long capped = Math.min(maxMillis, baseMillis * (1L << exponent));
        final long jittered = capped + (long) (capped * JITTER_RATIO * clampUnit(jitter.getAsDouble()));
        return Duration.ofMillis(jittered);
    }

    private void evictBefore(final Instant cutoff) {
        while (!restarts.isEmpty() && restarts.peekFirst().isBefore(cutoff)) {
            restarts.removeFirst();
        }
    }

    private static double clampUnit(final double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static long positive(final Duration d, final String name) {
        Objects.requireNonNull(d, name);
        if (d.isNegative() || d.isZero()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return d.toMillis();
    }

    /**
     * The outcome of {@link #onFailure}: restart after {@link #backoff()}, or give up ({@code FAILED}).
     *
     * @param shouldRestart true to restart, false to give up and park the source {@code FAILED}
     * @param backoff       how long to wait before the restart; {@link Duration#ZERO} when giving up
     */
    public record Decision(boolean shouldRestart, Duration backoff) {

        static Decision restartAfter(final Duration backoff) {
            return new Decision(true, backoff);
        }

        static Decision giveUp() {
            return new Decision(false, Duration.ZERO);
        }
    }
}
