/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith.notification;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.repository.NotificationHistoryRepository;
import com.soliscode.webui.repository.NotificationRecord;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class AsyncNotificationHistoryTest {

    private static final String APP = "app";

    /** In-memory repository; {@code gate} (when set) blocks appends to hold the buffer full. */
    private static final class FakeRepository implements NotificationHistoryRepository {
        private final List<NotificationRecord> appended = new CopyOnWriteArrayList<>();
        private final CountDownLatch entered = new CountDownLatch(1); // an append reached the gate
        private volatile CountDownLatch gate;
        private volatile boolean failWrites;
        private volatile long sweptBefore = -1;

        @Override
        public void append(final NotificationRecord record) {
            final CountDownLatch g = gate;
            if (g != null) {
                entered.countDown();
                try {
                    g.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failWrites) {
                throw new IllegalStateException("backend down");
            }
            appended.add(record);
        }

        @Override
        public List<NotificationRecord> recentFor(final String userId, final Set<String> roles,
                final String appId, final int limit) {
            return List.copyOf(appended);
        }

        @Override
        public int deleteOlderThan(final long cutoffMicros) {
            sweptBefore = cutoffMicros;
            return 0;
        }
    }

    private static void awaitUntil(final BooleanSupplier condition, final long timeoutMs) {
        final long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                fail("condition not reached within " + timeoutMs + "ms");
            }
            Thread.onSpinWait();
        }
    }

    private static NotificationEvent event(final String id, final Audience audience) {
        return new NotificationEvent(id, Severity.WARNING, "T", "B", "evt.cls", audience,
                List.of(new NotificationAction("open-view", "L", "view.x")), 42L, APP);
    }

    private static double dropped(final MeterRegistry registry, final String reason) {
        final var counter = registry.find("notification.history.dropped").tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void allAudiencePersistsOneEmptyPrincipalRow() throws Exception {
        final FakeRepository repo = new FakeRepository();
        try (var history = new AsyncNotificationHistory(repo, new SimpleMeterRegistry())) {
            history.persist(event("n-1", Audience.all()));
            awaitUntil(() -> repo.appended.size() == 1, 5_000);
            final NotificationRecord row = repo.appended.get(0);
            assertEquals("n-1", row.id());
            assertEquals("", row.userId());
            assertEquals("", row.role());
            assertEquals(APP, row.appId());
            assertEquals(42L, row.serverTsMicros());
        }
    }

    @Test
    void roleAndUserAudiencesExpandToOneRowPerPrincipal() throws Exception {
        final FakeRepository repo = new FakeRepository();
        try (var history = new AsyncNotificationHistory(repo, new SimpleMeterRegistry())) {
            history.persist(event("n-r", Audience.roles(Set.of("trader", "ops"))));
            history.persist(event("n-u", Audience.users(Set.of("u-1", "u-2"))));
            awaitUntil(() -> repo.appended.size() == 4, 5_000);
            assertEquals(Set.of("trader", "ops"), Set.of(
                    row(repo, "n-r", 0).role(), row(repo, "n-r", 1).role()));
            assertEquals(Set.of("u-1", "u-2"), Set.of(
                    row(repo, "n-u", 0).userId(), row(repo, "n-u", 1).userId()));
        }
    }

    @Test
    void recentRoundTripsTheFullPayload() throws Exception {
        final FakeRepository repo = new FakeRepository();
        try (var history = new AsyncNotificationHistory(repo, new SimpleMeterRegistry())) {
            history.persist(event("n-1", Audience.all()));
            awaitUntil(() -> repo.appended.size() == 1, 5_000);

            final List<NotificationEvent> read = history.recent("u-1", Set.of(), APP, 10);
            assertEquals(1, read.size());
            final NotificationEvent round = read.get(0);
            assertEquals("n-1", round.id());
            assertEquals(Severity.WARNING, round.severity());
            assertEquals("T", round.title());
            assertEquals("B", round.body());
            assertEquals("evt.cls", round.eventClass());
            assertEquals(42L, round.tsMicros());
            assertEquals(APP, round.appId());
            assertEquals(1, round.actions().size());
            assertEquals("open-view", round.actions().get(0).type());
            assertEquals("view.x", round.actions().get(0).target());
        }
    }

    @Test
    void aMissingOrUnknownSeverityReadsAsInfo() throws Exception {
        final FakeRepository repo = new FakeRepository();
        repo.appended.add(new NotificationRecord("n-none", "", "", APP,
                "{\"title\":\"T\",\"body\":\"B\",\"eventClass\":\"e.c\"}", 1L));
        repo.appended.add(new NotificationRecord("n-new", "", "", APP,
                "{\"severity\":\"FATAL\",\"title\":\"T\",\"body\":\"B\",\"eventClass\":\"e.c\"}", 2L));
        try (var history = new AsyncNotificationHistory(repo, new SimpleMeterRegistry())) {
            assertEquals(List.of(Severity.INFO, Severity.INFO), history.recent("u-1", Set.of(), APP, 10).stream()
                    .map(NotificationEvent::severity).toList());
        }
    }

    @Test
    void recentSkipsAnUnreadableRow() throws Exception {
        final FakeRepository repo = new FakeRepository();
        repo.appended.add(new NotificationRecord("n-bad", "", "", APP, "{not json", 1L));
        try (var history = new AsyncNotificationHistory(repo, new SimpleMeterRegistry())) {
            assertTrue(history.recent("u-1", Set.of(), APP, 10).isEmpty());
        }
    }

    @Test
    void overflowIsCountedNotBlocking() throws Exception {
        final FakeRepository repo = new FakeRepository();
        repo.gate = new CountDownLatch(1); // wedge the drainer mid-append
        final MeterRegistry registry = new SimpleMeterRegistry();
        try (var history = new AsyncNotificationHistory(repo, registry, 2, Duration.ofDays(7))) {
            for (int i = 0; i < 6; i++) {
                history.persist(event("n-" + i, Audience.all())); // capacity 2 (+1 in the drainer's hands)
            }
            assertTrue(dropped(registry, "overflow") >= 3, "excess rows counted as overflow");
            repo.gate.countDown();
            // Q4 invariant: written + dropped == offered (how many the drainer had in hand is timing).
            awaitUntil(() -> repo.appended.size() + (int) dropped(registry, "overflow") == 6, 5_000);
        }
    }

    @Test
    void writeFailuresAreCountedAndDoNotStopTheDrainer() throws Exception {
        final FakeRepository repo = new FakeRepository();
        repo.failWrites = true;
        final MeterRegistry registry = new SimpleMeterRegistry();
        try (var history = new AsyncNotificationHistory(repo, registry)) {
            history.persist(event("n-1", Audience.all()));
            awaitUntil(() -> dropped(registry, "sink_error") == 1, 5_000);
            repo.failWrites = false;
            history.persist(event("n-2", Audience.all()));
            awaitUntil(() -> repo.appended.size() == 1, 5_000); // drainer survived the failure
        }
    }

    @Test
    void recentWaitsForRowsAcceptedBeforeTheRead() throws Exception {
        final FakeRepository repo = new FakeRepository();
        repo.gate = new CountDownLatch(1); // wedge the drainer inside the append
        try (var history = new AsyncNotificationHistory(repo, new SimpleMeterRegistry())) {
            history.persist(event("n-1", Audience.all()));
            assertTrue(repo.entered.await(5, TimeUnit.SECONDS), "drainer wedged");

            // The heal-consistency barrier: a read issued now (a gap → GET round-trip) must not return
            // until the accepted row is written — the pre-barrier code would serve stale history here.
            final var future = CompletableFuture.supplyAsync(() -> history.recent("u-1", Set.of(), APP, 10));
            assertFalse(future.isDone(), "read parked behind the pending write");
            repo.gate.countDown();
            assertEquals(1, future.get(5, TimeUnit.SECONDS).size(),
                    "the read includes the row whose write it waited for");
        }
    }

    @Test
    void closeDrainsBufferedRowsAndCountsLateOffers() {
        final FakeRepository repo = new FakeRepository();
        final MeterRegistry registry = new SimpleMeterRegistry();
        final var history = new AsyncNotificationHistory(repo, registry);
        history.persist(event("n-1", Audience.all()));
        history.close();
        assertEquals(1, repo.appended.size(), "buffered row flushed on close");
        history.persist(event("n-late", Audience.all()));
        assertEquals(1, dropped(registry, "shutdown"), "post-close offer counted, not written");
        assertEquals(1, repo.appended.size());
    }

    @Test
    void sweepUsesTheRetentionCutoff() throws Exception {
        final FakeRepository repo = new FakeRepository();
        final long dayMicros = Duration.ofDays(1).toNanos() / 1000L;
        final long beforeMicros = System.currentTimeMillis() * 1000L;
        try (var history = new AsyncNotificationHistory(repo, new SimpleMeterRegistry(),
                16, Duration.ofDays(1))) {
            awaitUntil(() -> repo.sweptBefore >= 0, 5_000); // startup sweep ran
            final long afterMicros = System.currentTimeMillis() * 1000L;
            assertTrue(repo.sweptBefore >= beforeMicros - dayMicros, "cutoff >= start - retention");
            assertTrue(repo.sweptBefore <= afterMicros - dayMicros, "cutoff <= end - retention");
        }
    }

    private static NotificationRecord row(final FakeRepository repo, final String id, final int index) {
        return repo.appended.stream().filter(r -> r.id().equals(id)).toList().get(index);
    }
}
