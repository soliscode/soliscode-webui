/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.time.Duration;

/**
 * The only way a plugin runs work (plugin-spi.md §threading contract). Host-owned and
 * virtual-thread backed, instrumented, and drained at {@code stop} — plugins never create raw
 * threads, executors, or timers. Tasks escaping with an exception are contained by the host.
 *
 * <p><strong>Implementors: a task runs under the context class loader its SUBMITTER had</strong>
 * (ADR-0038 §3). Stated here rather than only in the shipped implementation because the rest are test
 * doubles, and a property that lives only in the reference implementation is invisible to every test
 * driven by one. It is what lets a plugin's own work — a poll, a periodic refresh — resolve a class out
 * of the plugin's jar by name: a virtual thread inherits its submitter's loader already, but a pooled
 * thread keeps whatever the thread that created it had, so a pooled implementation has to carry the
 * loader with the task.
 */
public interface Scheduler {

    /**
     * Runs a task once, asynchronously.
     *
     * @param task the work to run
     */
    void execute(Runnable task);

    /**
     * Runs a task once after {@code delay}.
     *
     * @param task  the work to run
     * @param delay how long to wait before running it
     * @return a handle that cancels the run if it has not started
     */
    ScheduledHandle schedule(Runnable task, Duration delay);

    /**
     * Runs a task repeatedly at a fixed rate; runs never overlap for a given handle.
     *
     * @param task         the work to run
     * @param initialDelay how long to wait before the first run
     * @param period       the time between the starts of successive runs
     * @return a handle that stops future runs
     */
    ScheduledHandle scheduleAtFixedRate(Runnable task, Duration initialDelay, Duration period);
}
