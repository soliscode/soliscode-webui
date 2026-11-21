/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.NotificationSeverity;
import com.soliscode.webui.datasource.spi.NotificationSpec;
import com.soliscode.webui.plugin.host.PluginNotifications.RaisedNotification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginNotificationsTest {

    private static final long SECOND = 1_000_000_000L;

    private final List<RaisedNotification> published = new ArrayList<>();
    private final long[] now = {0L};

    private PluginNotifications limiter(final int perSecond, final int burst) {
        // flushIntervalMs 0 → no background timer; tests advance the clock and call flush() explicitly.
        return new PluginNotifications(published::add, perSecond, burst, () -> now[0], 0);
    }

    private static NotificationSpec spec(final String title) {
        return NotificationSpec.of(NotificationSeverity.INFO, title, "evt");
    }

    @Test
    void stampsSourceIdAndForwardsWithinTheCap() {
        final PluginNotifications notifications = limiter(10, 3);
        notifications.raise("src.a", spec("one"));

        assertEquals(1, published.size());
        assertEquals("src.a", published.get(0).sourceId());
        assertEquals("one", published.get(0).title());
        assertEquals("evt", published.get(0).eventClass());
    }

    @Test
    void coalescesABurstIntoASummaryAheadOfTheNextAdmitted() {
        final PluginNotifications notifications = limiter(1, 3); // burst 3, refill 1/s

        for (int i = 1; i <= 5; i++) {
            notifications.raise("src.a", spec("n" + i)); // all at now=0
        }
        // 3 admitted within the burst; 2 suppressed (no refill at a fixed clock).
        assertEquals(List.of("n1", "n2", "n3"), published.stream().map(RaisedNotification::title).toList());

        now[0] = SECOND; // one second later → one token refilled
        notifications.raise("src.a", spec("n6"));

        assertEquals(5, published.size());
        final RaisedNotification summary = published.get(3);
        assertEquals(PluginNotifications.COALESCED_EVENT_CLASS, summary.eventClass());
        assertTrue(summary.title().contains("2 further events from src.a"), summary.title());
        assertEquals("n6", published.get(4).title());
    }

    @Test
    void flushSummarizesATrailingFloodThatNeverGetsAnotherAdmission() {
        final PluginNotifications notifications = limiter(1, 2); // burst 2

        for (int i = 1; i <= 5; i++) {
            notifications.raise("src.a", spec("n" + i)); // 2 admitted, 3 suppressed, no further raises
        }
        assertEquals(List.of("n1", "n2"), published.stream().map(RaisedNotification::title).toList());

        notifications.flush(); // the periodic flush path: report the trailing suppressed events

        assertEquals(3, published.size());
        assertEquals(PluginNotifications.COALESCED_EVENT_CLASS, published.get(2).eventClass());
        assertTrue(published.get(2).title().contains("3 further events from src.a"), published.get(2).title());

        notifications.flush(); // idempotent — nothing left to summarize
        assertEquals(3, published.size());
    }

    @Test
    void thePeriodicFlushContainsASinkThatThrows() {
        final int[] calls = {0};
        final PluginNotifications notifications = new PluginNotifications(n -> {
            calls[0]++;
            if (calls[0] > 1) {
                throw new IllegalStateException("sink down");
            }
        }, 1, 1, () -> now[0], 0);
        notifications.raise("src.a", spec("a"));       // admitted: call 1
        notifications.raise("src.a", spec("b"));       // suppressed

        notifications.periodicFlush();                 // the summary's publish throws: contained, not rethrown

        assertEquals(2, calls[0]);
    }

    @Test
    void aSummaryWhosePublishThrewIsSentOnTheNextTick() {
        final boolean[] down = {true};
        final PluginNotifications notifications = new PluginNotifications(n -> {
            if (down[0] && PluginNotifications.COALESCED_EVENT_CLASS.equals(n.eventClass())) {
                throw new IllegalStateException("sink down");
            }
            published.add(n);
        }, 1, 1, () -> now[0], 0);
        notifications.raise("src.a", spec("a"));       // admitted
        notifications.raise("src.a", spec("b"));       // suppressed

        notifications.periodicFlush();                 // the summary's publish throws
        down[0] = false;
        notifications.periodicFlush();                 // the summary was kept, so this tick sends it

        assertEquals(2, published.size());
        assertTrue(published.get(1).title().contains("1 further events from src.a"), published.get(1).title());
    }

    @Test
    void oneSourceWhosePublishThrowsDoesNotStopTheOthersInTheSameTick() {
        final boolean[] threw = {false};
        final PluginNotifications notifications = new PluginNotifications(n -> {
            // The first summary of the tick throws, whichever source the map gives first.
            if (!threw[0] && PluginNotifications.COALESCED_EVENT_CLASS.equals(n.eventClass())) {
                threw[0] = true;
                throw new IllegalStateException("sink refuses " + n.sourceId());
            }
            published.add(n);
        }, 1, 1, () -> now[0], 0);
        for (final String source : List.of("src.a", "src.b")) {
            notifications.raise(source, spec("first"));  // admitted
            notifications.raise(source, spec("second")); // suppressed
        }

        notifications.periodicFlush();                 // one source's summary throws; the other's still goes

        assertTrue(threw[0]);
        assertEquals(1, published.stream()
                .filter(n -> PluginNotifications.COALESCED_EVENT_CLASS.equals(n.eventClass()))
                .count());
    }

    @Test
    void theTimerRunsThePeriodicFlushSoAThrowDoesNotEndIt() throws InterruptedException {
        final AtomicInteger summaries = new AtomicInteger();
        final CountDownLatch sentAfterAThrow = new CountDownLatch(1);
        try (PluginNotifications notifications = new PluginNotifications(n -> {
            if (PluginNotifications.COALESCED_EVENT_CLASS.equals(n.eventClass())) {
                if (summaries.incrementAndGet() == 1) {
                    throw new IllegalStateException("sink down once");
                }
                sentAfterAThrow.countDown();
            }
        }, 1, 1, () -> now[0], 5)) {
            notifications.raise("src.a", spec("a"));   // admitted
            notifications.raise("src.a", spec("b"));   // suppressed: the timer's first summary throws

            // A timer wired to flush() would be cancelled by that throw and never send the summary.
            assertTrue(sentAfterAThrow.await(10, TimeUnit.SECONDS), "the timer stopped after the throw");
        }
    }

    @Test
    void rateCapsArePerSource() {
        final PluginNotifications notifications = limiter(1, 1);
        notifications.raise("src.a", spec("a"));
        notifications.raise("src.b", spec("b")); // a different source has its own bucket

        assertEquals(List.of("a", "b"), published.stream().map(RaisedNotification::title).toList());
    }
}
