/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.transport.spi.DemandView;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Deterministic tests of the demand poll/fan-out, driving the captured poll task by hand. */
class DemandRouterTest {

    private final FakeView view = new FakeView();
    private final CapturingScheduler scheduler = new CapturingScheduler();
    private final List<DemandTarget> targets = new ArrayList<>();

    private DemandRouter router() {
        final DemandRouter router =
                new DemandRouter(view, scheduler, Duration.ofMillis(10), () -> List.copyOf(targets));
        router.start();
        return router;
    }

    @Test
    void routesTheUnionToEveryTargetWhenDemandChanges() {
        final RecordingTarget a = new RecordingTarget();
        final RecordingTarget b = new RecordingTarget();
        targets.add(a);
        targets.add(b);
        final DemandRouter router = router();

        view.set(Set.of("t1", "t2"));
        scheduler.firePoll();

        assertEquals(Set.of("t1", "t2"), a.last());
        assertEquals(Set.of("t1", "t2"), b.last());
        router.close();
    }

    @Test
    void doesNotReRouteWhenTheUnionIsUnchanged() {
        final RecordingTarget a = new RecordingTarget();
        targets.add(a);
        router();

        view.set(Set.of("t1"));
        scheduler.firePoll();   // change → routed
        scheduler.firePoll();   // no change → skipped
        scheduler.firePoll();   // still no change → skipped

        assertEquals(1, a.received.size(), "the union is fanned out only when it actually changes");
    }

    @Test
    void routesToSourcesRegisteredAfterStart() {
        final RecordingTarget a = new RecordingTarget();
        targets.add(a);
        router();

        view.set(Set.of("t1"));
        scheduler.firePoll();

        final RecordingTarget late = new RecordingTarget();   // a source started later
        targets.add(late);
        view.set(Set.of("t1", "t2"));
        scheduler.firePoll();

        assertEquals(Set.of("t1", "t2"), late.last(), "a later source receives the next demand change");
        assertEquals(Set.of("t1", "t2"), a.last());
    }

    @Test
    void deliversAnImmutableSnapshotThatLaterDemandMutationsDoNotAffect() {
        final RecordingTarget a = new RecordingTarget();
        targets.add(a);
        router();

        view.set(Set.of("t1"));
        scheduler.firePoll();
        final Set<String> delivered = a.last();
        view.set(Set.of("t1", "t2"));   // the bus view changes afterwards

        assertEquals(Set.of("t1"), delivered, "the delivered set is a snapshot, not a live view");
    }

    @Test
    void closeStopsPolling() {
        final DemandRouter router = router();
        assertTrue(scheduler.polling());
        router.close();
        assertFalse(scheduler.polling(), "close cancels the poll");
    }

    @Test
    void adoptsDemandOnAPushHintWithoutWaitingForTheTimer() {
        final RecordingTarget a = new RecordingTarget();
        targets.add(a);
        router();

        view.set(Set.of("t1", "t2"));
        view.firePush(); // a transport demand-change hint runs poll() at once — the timer never fires here

        assertEquals(Set.of("t1", "t2"), a.last(), "a demand change is adopted on the push hint, not the next poll");
    }

    @Test
    void closeUnregistersThePushHint() {
        final DemandRouter router = router();
        assertEquals(1, view.listenerCount(), "start() registers a demand-change listener");
        router.close();
        assertEquals(0, view.listenerCount(), "close() unregisters it so a later hint can't run poll()");
    }

    @Test
    void ignoresAPushHintAfterClose() {
        final RecordingTarget a = new RecordingTarget();
        targets.add(a);
        final DemandRouter router = router();
        router.close();

        // A hint that races teardown (the listener not yet detached, or already dispatched) is a no-op.
        view.set(Set.of("t1"));
        router.poll();

        assertTrue(a.received.isEmpty(), "a poll after close does not reconcile (the closed guard)");
    }

    private static final class RecordingTarget implements DemandTarget {
        private final List<Set<TableScope>> received = new ArrayList<>();

        @Override
        public void reconcileDemand(final Supplier<Set<TableScope>> currentDemand) {
            // Read under the "lock" (here, just at reconcile time) and snapshot it, as a real target does.
            received.add(Set.copyOf(currentDemand.get()));
        }

        /** The table ids of the last fan-out — what these tests are about, scope aside. */
        Set<String> last() {
            return received.get(received.size() - 1).stream()
                    .map(TableScope::tableId).collect(java.util.stream.Collectors.toSet());
        }
    }

    private static final class FakeView implements DemandView {
        private final AtomicReference<Set<String>> demanded = new AtomicReference<>(Set.of());
        private final List<Runnable> listeners = new ArrayList<>();

        void set(final Set<String> tableIds) {
            demanded.set(tableIds);
        }

        void firePush() {
            listeners.forEach(Runnable::run);
        }

        int listenerCount() {
            return listeners.size();
        }

        @Override
        public Set<String> demandedTables() {
            return demanded.get();
        }

        @Override
        public AutoCloseable onChange(final Runnable listener) {
            listeners.add(listener);
            return () -> listeners.remove(listener);
        }
    }

    /** Captures the periodic poll task so a test can fire it; runs {@code execute} fan-out inline. */
    private static final class CapturingScheduler implements Scheduler {
        private Runnable poll;
        private boolean pollCancelled;

        @Override
        public void execute(final Runnable task) {
            task.run();
        }

        @Override
        public ScheduledHandle schedule(final Runnable task, final Duration delay) {
            throw new UnsupportedOperationException("the router does not use one-shot schedule");
        }

        @Override
        public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
                final Duration period) {
            this.poll = task;
            this.pollCancelled = false;
            return new ScheduledHandle() {
                @Override
                public void cancel() {
                    pollCancelled = true;
                }

                @Override
                public boolean isCancelled() {
                    return pollCancelled;
                }
            };
        }

        boolean polling() {
            return poll != null && !pollCancelled;
        }

        void firePoll() {
            if (polling()) {
                poll.run();
            }
        }
    }
}
