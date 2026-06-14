package com.soliscode.webui.datasource.spi.support;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;

/**
 * Reference {@link Scheduler} for the monolith and the plugin TCK until the Plugin Host owns
 * scheduling (M4). One-shot {@link #execute} work runs on virtual threads; periodic work runs on a
 * small scheduled pool that guarantees a given periodic task's runs never overlap (plugin-spi.md).
 * Every task is wrapped so an escaping {@link Throwable} is contained and logged, never killing a
 * pool thread.
 */
public final class VirtualThreadScheduler implements Scheduler, AutoCloseable {

    private static final Logger LOG = System.getLogger(VirtualThreadScheduler.class.getName());

    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledThreadPoolExecutor timer;

    public VirtualThreadScheduler() {
        this(2);
    }

    public VirtualThreadScheduler(final int timerThreads) {
        final AtomicInteger seq = new AtomicInteger();
        final ThreadFactory factory = runnable -> {
            final Thread thread = new Thread(runnable, "plugin-sched-" + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.timer = new ScheduledThreadPoolExecutor(timerThreads, factory);
        this.timer.setRemoveOnCancelPolicy(true);
    }

    @Override
    public void execute(final Runnable task) {
        workers.execute(contained(task));
    }

    @Override
    public ScheduledHandle schedule(final Runnable task, final Duration delay) {
        final Future<?> future = timer.schedule(contained(task), delay.toNanos(), TimeUnit.NANOSECONDS);
        return new FutureHandle(future);
    }

    @Override
    public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
            final Duration period) {
        final Future<?> future = timer.scheduleAtFixedRate(contained(task),
                initialDelay.toNanos(), period.toNanos(), TimeUnit.NANOSECONDS);
        return new FutureHandle(future);
    }

    @Override
    public void close() {
        // Cancel pending periodic/scheduled work and interrupt in-flight one-shot tasks so close
        // drains rather than leaking running virtual threads.
        timer.shutdownNow();
        workers.shutdownNow();
    }

    private static Runnable contained(final Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (final Throwable t) {
                LOG.log(Level.WARNING, "plugin scheduler task threw; contained", t);
            }
        };
    }

    /** {@link ScheduledHandle} backed by a {@link Future}. */
    private static final class FutureHandle implements ScheduledHandle {

        private final Future<?> future;

        private FutureHandle(final Future<?> delegate) {
            this.future = delegate;
        }

        @Override
        public void cancel() {
            future.cancel(false);
        }

        @Override
        public boolean isCancelled() {
            return future.isCancelled();
        }
    }
}
