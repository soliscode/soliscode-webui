package com.soliscode.webui.monolith.notification;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NotificationServiceTest {

    private static final String APP = "app";

    /** A fake session recording what it received; deliver runs an optional hook (block/latch) first. */
    private static final class FakeSession implements SessionView {
        private final String id;
        private final String subject;
        private final Set<String> roles;
        private final String appId;
        private final List<String> received = new CopyOnWriteArrayList<>();
        private volatile boolean active = true;
        private Runnable afterDeliver = () -> { };

        FakeSession(final String sessionId, final String subjectId, final Set<String> roleSet,
                final String application) {
            this.id = sessionId;
            this.subject = subjectId;
            this.roles = roleSet;
            this.appId = application;
        }

        @Override
        public String sessionId() {
            return id;
        }

        @Override
        public String subject() {
            return subject;
        }

        @Override
        public Set<String> roles() {
            return roles;
        }

        @Override
        public String appId() {
            return appId;
        }

        @Override
        public boolean active() {
            return active;
        }

        @Override
        public void deliver(final NotificationEvent event) {
            received.add(event.id());
            afterDeliver.run(); // signal AFTER recording so a latch can't fire before the add is visible
        }
    }

    private static SessionRegistry registryOf(final FakeSession... sessions) {
        final List<SessionView> list = List.of((SessionView[]) sessions);
        return () -> list;
    }

    private static NotificationEvent event(final String id, final Audience audience) {
        return event(id, audience, APP);
    }

    private static NotificationEvent event(final String id, final Audience audience, final String appId) {
        return new NotificationEvent(id, Severity.INFO, "T", "B", "evt", audience, List.of(), 1L, appId);
    }

    @Test
    void allAudienceReachesEveryActiveSession() {
        final FakeSession a = new FakeSession("s1", "u1", Set.of("trader"), APP);
        final FakeSession b = new FakeSession("s2", "u2", Set.of("viewer"), APP);
        final var service = new DefaultNotificationService(registryOf(a, b), Runnable::run);

        service.raise(event("n1", Audience.all()));

        assertEquals(List.of("n1"), a.received);
        assertEquals(List.of("n1"), b.received);
    }

    @Test
    void roleAudienceReachesOnlyIntersectingSessions() {
        final FakeSession trader = new FakeSession("s1", "u1", Set.of("trader", "viewer"), APP);
        final FakeSession viewer = new FakeSession("s2", "u2", Set.of("viewer"), APP);
        final var service = new DefaultNotificationService(registryOf(trader, viewer), Runnable::run);

        service.raise(event("n1", Audience.roles(Set.of("trader"))));

        assertEquals(List.of("n1"), trader.received);
        assertTrue(viewer.received.isEmpty());
    }

    @Test
    void userAudienceReachesOnlyMatchingSubjects() {
        final FakeSession u1 = new FakeSession("s1", "u1", Set.of(), APP);
        final FakeSession u2 = new FakeSession("s2", "u2", Set.of(), APP);
        final var service = new DefaultNotificationService(registryOf(u1, u2), Runnable::run);

        service.raise(event("n1", Audience.users(Set.of("u2"))));

        assertTrue(u1.received.isEmpty());
        assertEquals(List.of("n1"), u2.received);
    }

    @Test
    void sessionAudienceReachesOnlyThatSession() {
        final FakeSession a = new FakeSession("s1", "u1", Set.of(), APP);
        final FakeSession b = new FakeSession("s2", "u1", Set.of(), APP);
        final var service = new DefaultNotificationService(registryOf(a, b), Runnable::run);

        service.raise(event("n1", Audience.session("s2")));

        assertTrue(a.received.isEmpty());
        assertEquals(List.of("n1"), b.received);
    }

    @Test
    void appScopingExcludesOtherApps() {
        final FakeSession appA = new FakeSession("s1", "u1", Set.of(), "app-A");
        final FakeSession appB = new FakeSession("s2", "u2", Set.of(), "app-B");
        final var service = new DefaultNotificationService(registryOf(appA, appB), Runnable::run);

        service.raise(event("n1", Audience.all(), "app-A"));

        assertEquals(List.of("n1"), appA.received);
        assertTrue(appB.received.isEmpty());
    }

    @Test
    void inactiveSessionsAreSkipped() {
        final FakeSession a = new FakeSession("s1", "u1", Set.of(), APP);
        a.active = false;
        final var service = new DefaultNotificationService(registryOf(a), Runnable::run);

        service.raise(event("n1", Audience.all()));

        assertTrue(a.received.isEmpty());
    }

    @Test
    void deliversInOrderPerSessionAcrossManyRaises() throws InterruptedException {
        final int count = 50;
        final CountDownLatch done = new CountDownLatch(count);
        final FakeSession session = new FakeSession("s1", "u1", Set.of(), APP);
        session.afterDeliver = done::countDown;
        final ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            final var service = new DefaultNotificationService(registryOf(session), pool);
            for (int i = 0; i < count; i++) {
                service.raise(event("n" + i, Audience.all()));
            }
            assertTrue(done.await(5, TimeUnit.SECONDS), "all delivered");
        } finally {
            pool.shutdownNow();
        }

        final List<String> expected = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            expected.add("n" + i);
        }
        assertEquals(expected, session.received, "ordered per session despite a multi-thread pool");
    }

    @Test
    void overflowDropsAndCountsRatherThanGrowingUnbounded() {
        final List<Runnable> deferred = new ArrayList<>();
        final FakeSession session = new FakeSession("s1", "u1", Set.of(), APP);
        // A deferred executor never runs the drain, so the mailbox fills and excess is dropped.
        final var service = new DefaultNotificationService(registryOf(session), deferred::add, 2);

        for (int i = 0; i < 5; i++) {
            service.raise(event("n" + i, Audience.all()));
        }
        assertEquals(3, service.droppedCount(), "5 enqueued, capacity 2 → 3 dropped");
        assertTrue(session.received.isEmpty(), "nothing delivered while the drain is deferred");

        deferred.forEach(Runnable::run); // flush the single pending drain
        assertEquals(2, session.received.size(), "the 2 retained are delivered in order");
        assertEquals(List.of("n0", "n1"), session.received);
    }

    @Test
    void mailboxRecoversAfterAnExecutorRejection() {
        final List<Runnable> scheduled = new ArrayList<>();
        final boolean[] reject = {true};
        final Executor flaky = task -> {
            if (reject[0]) {
                throw new RejectedExecutionException("shutting down");
            }
            scheduled.add(task);
        };
        final SessionMailbox mailbox = new SessionMailbox(flaky, 10, new AtomicLong());
        final List<String> delivered = new ArrayList<>();

        mailbox.enqueue(() -> delivered.add("a")); // execute rejected → must not wedge the mailbox
        reject[0] = false;
        mailbox.enqueue(() -> delivered.add("b")); // a later enqueue can schedule again
        scheduled.forEach(Runnable::run);

        assertEquals(List.of("a", "b"), delivered, "both delivered in order after the rejection cleared");
    }

    @Test
    void prunesMailboxesForSessionsNoLongerConnected() {
        final FakeSession a = new FakeSession("s1", "u1", Set.of(), APP);
        final FakeSession b = new FakeSession("s2", "u2", Set.of(), APP);
        final List<SessionView> live = new ArrayList<>(List.of(a, b));
        final var service = new DefaultNotificationService(() -> live, Runnable::run);

        service.raise(event("n1", Audience.all()));
        assertEquals(2, service.mailboxCount());

        live.remove(a); // s1 disconnects without an explicit forget()
        service.raise(event("n2", Audience.all()));
        assertEquals(1, service.mailboxCount(), "s1's mailbox pruned once it left the registry");
    }

    /** Records persist calls; recent returns a canned list (the #51 history port seam). */
    private static final class FakeHistory implements NotificationHistory {
        private final List<String> persisted = new ArrayList<>();
        private List<NotificationEvent> canned = List.of();

        @Override
        public void persist(final NotificationEvent event) {
            persisted.add(event.id());
        }

        @Override
        public List<NotificationEvent> recent(final String userId, final Set<String> roles,
                final String appId, final int limit) {
            return canned;
        }
    }

    @Test
    void nonSessionAudiencesArePersistedToHistory() {
        final FakeHistory history = new FakeHistory();
        final FakeSession session = new FakeSession("s1", "u1", Set.of("trader"), APP);
        final var service = new DefaultNotificationService(registryOf(session), Runnable::run, 8, history);

        service.raise(event("n-all", Audience.all()));
        service.raise(event("n-roles", Audience.roles(Set.of("trader"))));
        service.raise(event("n-users", Audience.users(Set.of("u1"))));

        assertEquals(List.of("n-all", "n-roles", "n-users"), history.persisted);
    }

    @Test
    void sessionAudienceIsEphemeralAndNeverPersisted() {
        final FakeHistory history = new FakeHistory();
        final FakeSession session = new FakeSession("s1", "u1", Set.of(), APP);
        final var service = new DefaultNotificationService(registryOf(session), Runnable::run, 8, history);

        service.raise(event("n-sess", Audience.session("s1")));

        assertTrue(history.persisted.isEmpty(), "session-audience events never reach history");
        assertEquals(List.of("n-sess"), session.received, "still delivered live");
    }

    @Test
    void recentDelegatesToTheHistoryPort() {
        final FakeHistory history = new FakeHistory();
        history.canned = List.of(event("n-old", Audience.all()));
        final var service = new DefaultNotificationService(registryOf(), Runnable::run, 8, history);

        final List<NotificationEvent> read = service.recent("u1", Set.of("trader"), APP, 10);
        assertEquals(1, read.size());
        assertEquals("n-old", read.get(0).id());
    }

    @Test
    void forgetDropsTheMailbox() {
        final FakeSession session = new FakeSession("s1", "u1", Set.of(), APP);
        final var service = new DefaultNotificationService(registryOf(session), Runnable::run);

        service.raise(event("n1", Audience.all()));
        service.forget("s1");
        service.raise(event("n2", Audience.all()));

        // Delivery still works (a fresh mailbox is created); forget just released the prior one.
        assertEquals(List.of("n1", "n2"), session.received);
        assertFalse(session.received.isEmpty());
    }
}
