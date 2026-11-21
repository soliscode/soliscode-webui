/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Production {@link DeadlineScheduler} backed by a single daemon scheduled thread and
 * {@link System#nanoTime()}. Each task is wrapped so anything it throws is contained and logged with its stack
 * trace: an {@link Error} at ERROR, anything else at WARNING. Nobody reads a task's future, so a throw left
 * to it would vanish without a trace (#335).
 */
public final class SystemDeadlineScheduler implements DeadlineScheduler, AutoCloseable {

    private static final System.Logger LOG = System.getLogger(SystemDeadlineScheduler.class.getName());

    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(runnable -> {
        final Thread thread = new Thread(runnable, "command-deadline");
        thread.setDaemon(true);
        return thread;
    });

    /** A scheduler whose single daemon thread ({@code command-deadline}) is created by the first schedule. */
    public SystemDeadlineScheduler() {
        // the timer is a field initializer; its single thread is created by the first schedule
    }

    @Override
    public long nowNanos() {
        return System.nanoTime();
    }

    @Override
    public Cancellable schedule(final Runnable task, final Duration delay) {
        final Future<?> future;
        try {
            future = timer.schedule(() -> {
                try {
                    task.run();
                } catch (final Throwable t) {   // nobody reads the future: anything left to it is lost unlogged
                    LOG.log(t instanceof Error ? Level.ERROR : Level.WARNING, "command deadline task threw; contained",
                            t);
                }
            }, delay.toNanos(), TimeUnit.NANOSECONDS);
        } catch (final RejectedExecutionException shuttingDown) {
            // close() races a terminal's eviction/deadline scheduling — nothing to run or cancel
            return () -> { };
        }
        return () -> future.cancel(false);
    }

    @Override
    public void close() {
        timer.shutdownNow();
    }
}
