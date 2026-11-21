/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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

    /** A scheduler whose periodic and delayed work runs on two timer threads. */
    public VirtualThreadScheduler() {
        this(2);
    }

    /**
     * A scheduler with a chosen number of timer threads for periodic and delayed work.
     *
     * @param timerThreads the core size of the timer pool (daemon threads); one-shot work does not use it
     * @throws IllegalArgumentException if {@code timerThreads} is negative
     */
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

    /**
     * Containment, plus the rule that <strong>a task runs under the context class loader its SUBMITTER
     * had</strong> (#221).
     *
     * <p>Measured, not assumed, and the two executors differ: a virtual thread from
     * {@code newVirtualThreadPerTaskExecutor} inherits its submitter's context loader, so one-shot work
     * was already right; a {@code ScheduledThreadPoolExecutor} thread inherits the loader of whichever
     * thread happened to grow the pool and then keeps it for every later task, whoever submitted it. So
     * a plugin's periodic work — a status refresh, a poll — ran under a loader decided by an accident of
     * timing, and a plugin that resolves a class by name from one of those tasks would fail or not
     * depending on who scheduled first.
     *
     * <p>Capturing at submit time rather than asking who the submitter IS keeps this ignorant of plugins:
     * host work submitted by host code keeps the host's loader, plugin work submitted from inside a
     * plugin call keeps the plugin's, and the same per-source scheduler carries both.
     *
     * <p>The loader is restored afterwards because the pooled thread outlives the task.
     */
    private static Runnable contained(final Runnable task) {
        final ClassLoader submitter = Thread.currentThread().getContextClassLoader();
        return () -> {
            final Thread current = Thread.currentThread();
            final ClassLoader running = current.getContextClassLoader();
            // `submitter != running`, not a null check on the submitter: null IS a legal context loader
            // (the bootstrap one), so skipping it would run the task under the POOL thread's loader
            // rather than the submitter's — the contract this method exists to keep. Found by the Codex
            // MR review, alongside the same conflation in PluginCall.
            // Identity is the comparison meant: the swap is skipped only when the very loader is installed.
            @SuppressWarnings("ReferenceEquality")
            final boolean swap = submitter != running;
            if (swap) {
                current.setContextClassLoader(submitter);
            }
            try {
                task.run();
            } catch (final Throwable t) {
                LOG.log(Level.WARNING, "plugin scheduler task threw; contained", t);
            } finally {
                if (swap) {
                    current.setContextClassLoader(running);
                }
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
