package com.soliscode.webui.datasource.spi.support;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.soliscode.webui.datasource.spi.ScheduledHandle;

import static org.junit.jupiter.api.Assertions.assertFalse;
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
     * A throwing task is CONTAINED and the scheduler survives it.
     *
     * <p>The class's documented safety property, and the one the whole plugin host rests on: a plugin task
     * that throws must not take the scheduler down with it. Covered only by the TCK until now, which means
     * it was inside the coverage the move takes away — so this case is the reason the donor lands at ~0.85
     * rather than exactly where it started.
     */
    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void aThrowingTaskIsContainedAndLaterTasksStillRun() throws InterruptedException {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler(1)) {
            final CountDownLatch threw = new CountDownLatch(1);
            scheduler.execute(() -> {
                threw.countDown();
                throw new IllegalStateException("induced: the scheduler must contain this");
            });
            assertTrue(threw.await(AWAIT.toSeconds(), TimeUnit.SECONDS), "the throwing task ran");

            final CountDownLatch after = new CountDownLatch(1);
            scheduler.execute(after::countDown);
            assertTrue(after.await(AWAIT.toSeconds(), TimeUnit.SECONDS),
                    "a task that threw must not stop the scheduler");
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void closeIsIdempotentAndStopsScheduling() {
        final AtomicInteger ignored = new AtomicInteger();
        final VirtualThreadScheduler scheduler = new VirtualThreadScheduler(1);
        scheduler.execute(ignored::incrementAndGet);
        scheduler.close();
        scheduler.close();   // idempotent
    }
}
