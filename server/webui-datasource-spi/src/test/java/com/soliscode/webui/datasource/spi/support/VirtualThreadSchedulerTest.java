/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi.support;

import java.net.URL;
import java.net.URLClassLoader;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.soliscode.webui.datasource.spi.ScheduledHandle;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The scheduler every plugin's work runs on.
 *
 * <p>Written because #214 exposed that it had no test at all: every line of it was covered
 * <em>incidentally</em>, through the {@code SimplePluginContext} the plugin TCK constructs — so moving the
 * TCK into its own module took the coverage of a <strong>production</strong> class with it and dropped this
 * module from 0.85 to 0.74. A support class shipped to plugin authors should not depend on a test kit for
 * its coverage, and the kit leaving is what made that visible rather than anything changing here.
 *
 * <p>No sleeping: Checkstyle's {@code NoThreadSleepInTests} bans it here, and a scheduler test
 * is the archetypal place someone reaches for one. Latches with timeouts throughout, and cancellation is
 * asserted through {@link ScheduledHandle#isCancelled()} rather than by waiting to observe a task NOT
 * running — which cannot be proved by waiting and is flaky for the same reason.
 */
class VirtualThreadSchedulerTest {

    private static final Duration AWAIT = Duration.ofSeconds(5);

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void executeRunsTheTask() throws InterruptedException {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler(1)) {
            final CountDownLatch ran = new CountDownLatch(1);
            scheduler.execute(ran::countDown);
            assertTrue(ran.await(AWAIT.toSeconds(), TimeUnit.SECONDS), "execute must run the task");
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void scheduleRunsTheTaskAfterTheDelay() throws InterruptedException {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler(1)) {
            final CountDownLatch ran = new CountDownLatch(1);
            final ScheduledHandle handle = scheduler.schedule(ran::countDown, Duration.ofMillis(1));
            assertTrue(ran.await(AWAIT.toSeconds(), TimeUnit.SECONDS), "schedule must run the task");
            assertFalse(handle.isCancelled(), "a task that ran was not cancelled");
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void scheduleAtFixedRateRunsRepeatedly() throws InterruptedException {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler(1)) {
            final CountDownLatch thrice = new CountDownLatch(3);
            final ScheduledHandle handle = scheduler.scheduleAtFixedRate(
                    thrice::countDown, Duration.ZERO, Duration.ofMillis(1));
            assertTrue(thrice.await(AWAIT.toSeconds(), TimeUnit.SECONDS), "a periodic task must repeat");
            handle.cancel();
        }
    }

    /**
     * {@code cancel} is non-interrupting ({@code future.cancel(false)}), so a run already in flight
     * finishes. Asserted on the handle rather than on the absence of further runs, per the class javadoc.
     */
    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void cancelMarksTheHandleCancelled() throws InterruptedException {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler(1)) {
            final ScheduledHandle handle = scheduler.schedule(() -> { }, Duration.ofHours(1));
            assertFalse(handle.isCancelled(), "not cancelled before cancel()");
            handle.cancel();
            assertTrue(handle.isCancelled(), "cancel() must mark the handle cancelled");
        }
    }

    /**
     * A PERIODIC task that throws keeps running — containment.
     *
     * <p>Deliberately the periodic path, and the first version of this case got that wrong. It used
     * {@code execute}, which hands every task its own virtual thread: an escaping throwable kills that one
     * thread and nothing else, so "a later task still runs" is true whether or not
     * {@code contained(...)} exists. Mutation-verified — deleting containment entirely left that version
     * green.
     *
     * <p>{@code ScheduledThreadPoolExecutor} is where it is observable: it SUPPRESSES all subsequent runs
     * of a periodic task that throws. So a plugin whose poll throws once would go silent forever, which is
     * the property the whole ingest path rests on and the reason {@code contained} exists.
     */
    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void aThrowingPeriodicTaskKeepsRunning() throws InterruptedException {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler(1)) {
            final CountDownLatch twice = new CountDownLatch(2);
            final ScheduledHandle handle = scheduler.scheduleAtFixedRate(() -> {
                twice.countDown();
                throw new IllegalStateException("induced: the scheduler must contain this");
            }, Duration.ZERO, Duration.ofMillis(1));
            assertTrue(twice.await(AWAIT.toSeconds(), TimeUnit.SECONDS),
                    "a periodic task that throws must keep running — without containment the executor "
                            + "suppresses every later run and the source goes silent");
            handle.cancel();
        }
    }

    /**
     * A task runs under the context class loader its SUBMITTER had (#221) — on the POOLED executor, which
     * is where it was not true.
     *
     * <p>The second submission is the whole test. By then the pool thread exists and carries the loader
     * the first submission gave it, so a reused thread reports the FIRST loader for the second task
     * unless the loader travels with the task. Asserting only the first submission would pass against the
     * defect, since a fresh pool thread inherits its creator's loader anyway.
     */
    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void aScheduledTaskRunsUnderTheLoaderItsSubmitterHad() throws Exception {
        final ClassLoader original = Thread.currentThread().getContextClassLoader();
        final ClassLoader first = new URLClassLoader("first", new URL[0], original);
        final ClassLoader second = new URLClassLoader("second", new URL[0], original);
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler(1)) {
            assertEquals(first, submitAndReadLoader(scheduler, first),
                    "the first scheduled task must see its submitter's loader");
            // Same single-threaded pool, same thread, different submitter.
            assertEquals(second, submitAndReadLoader(scheduler, second),
                    "a REUSED pool thread must still run the task under the loader of whoever submitted "
                            + "it — it keeps the loader it was created with, so without the fix this is "
                            + "the first loader");
        } finally {
            Thread.currentThread().setContextClassLoader(original);
        }
    }

    /** Submit a recorder with {@code loader} installed as this thread's context loader. */
    private static ClassLoader submitAndReadLoader(final VirtualThreadScheduler scheduler,
            final ClassLoader loader) throws InterruptedException {
        final AtomicReference<ClassLoader> seen = new AtomicReference<>();
        final CountDownLatch ran = new CountDownLatch(1);
        Thread.currentThread().setContextClassLoader(loader);
        scheduler.schedule(() -> {
            seen.set(Thread.currentThread().getContextClassLoader());
            ran.countDown();
        }, Duration.ofMillis(1));
        assertTrue(ran.await(AWAIT.toSeconds(), TimeUnit.SECONDS), "the scheduled task never ran");
        return seen.get();
    }

    /** {@code close} is idempotent AND stops scheduling — the second half asserted, not just named. */
    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void closeIsIdempotentAndStopsScheduling() {
        final VirtualThreadScheduler scheduler = new VirtualThreadScheduler(1);
        scheduler.close();
        assertDoesNotThrow(scheduler::close, "close must be idempotent");
        assertThrows(RejectedExecutionException.class,
                () -> scheduler.schedule(() -> { }, Duration.ofMillis(1)),
                "close must stop scheduling — an earlier version of this case asserted nothing and "
                        + "passed with close() mutated to a no-op");
    }
}
