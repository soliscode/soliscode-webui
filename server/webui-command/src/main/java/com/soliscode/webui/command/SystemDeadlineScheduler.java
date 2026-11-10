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
 * {@link System#nanoTime()}. Each task is wrapped so an escaping {@link RuntimeException} is contained and
 * logged; an {@link Error} is not caught, and ends unlogged in the task's unread future.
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
                } catch (final RuntimeException e) {
                    LOG.log(Level.WARNING, () -> "command deadline task threw; contained: " + e.getMessage());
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
