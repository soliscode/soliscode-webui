/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

/** Handle to a task submitted to the {@link Scheduler}; cancel to stop future runs. */
public interface ScheduledHandle {

    /**
     * Cancels future executions; a run already in flight completes (cancel is non-interrupting).
     * Idempotent. This is why {@link DataSourcePlugin#stop()} / {@link Subscription#close()} cease
     * delivery promptly but not instantly — a strict cutoff requires fencing the listener, not cancel().
     */
    void cancel();

    /**
     * Whether {@link #cancel()} took effect before the task completed (an in-flight run still finishes). A
     * one-shot task that had already completed when cancel was called is not cancelled (the reference
     * scheduler follows {@link java.util.concurrent.Future#isCancelled}).
     *
     * @return {@code true} if the task was cancelled before it completed
     */
    boolean isCancelled();
}
