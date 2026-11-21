/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The single writer of this UI server's demand (ADR-0035 slice 3).
 *
 * <p>The union is deliberately asymmetric and both halves have a failure that is silent rather than
 * loud, which is why each is pinned here: an unparameterised table losing its metadata-derived demand
 * stops a virtual table's input being produced (the history tables stop accruing when no panel is
 * open), and a parameterised table gaining unscoped demand asks a source for "all files".
 */
final class DemandCoordinatorTest {

    /** No store handover: the case is about the published demand, not about fencing a store. */
    private static final Consumer<Set<TableScope>> NO_STORES = scopes -> { };

    private static final String SCOPED = "threads";
    private static final String PLAIN = "processes";

    /** Records every published set, in order. */
    private static final class RecordingPublisher implements DemandPublisher {
        private final List<Set<TableScope>> published = new ArrayList<>();

        @Override
        public void demand(final Set<String> tableIds) {
            throw new AssertionError("the coordinator publishes SCOPES, never bare ids");
        }

        @Override
        public void demandScopes(final Set<TableScope> scopes) {
            published.add(Set.copyOf(scopes));
        }

        @Override
        public void close() {
        }
    }

    /** Runs a lingered publish INLINE, so a test asserts on the union rather than on a timer. */
    private static ScheduledExecutorService inline() {
        return new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable command, final long delay,
                    final TimeUnit unit) {
                command.run();
                return super.schedule(() -> { }, 0, unit);
            }
        };
    }

    private static TableScope scope(final long pid) {
        return new TableScope(SCOPED, FieldMap.builder().int64("pid", pid).build());
    }

    /**
     * A PARAMETERISED table is never demanded from metadata — only a subscription knows the scope.
     *
     * <p>An unscoped demand for it would ask the source for every process's threads at once, which is
     * the read the param exists to prevent, and which the adapter refuses anyway.
     */
    @Test
    void metadataDemandsUnparameterisedTablesOnly() {
        final RecordingPublisher publisher = new RecordingPublisher();
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, NO_STORES, inline())) {
            coordinator.metadataDemand(Set.of(PLAIN, SCOPED), Set.of(SCOPED));

            assertEquals(Set.of(TableScope.unscoped(PLAIN)), coordinator.currentDemand(),
                    "the scoped table must not be demanded whole");
        }
    }

    /**
     * ...and a subscription's scope is unioned ON TOP, rather than replacing the metadata set.
     *
     * <p>Replacing it would drop the virtual-table physical-source closure, which exists because a
     * virtual table reads through taps with NO client subscription on it — the history tables would
     * stop accruing whenever nobody had a panel open.
     */
    @Test
    void sessionScopesUnionOnTopOfTheMetadataSet() {
        final RecordingPublisher publisher = new RecordingPublisher();
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, NO_STORES, inline())) {
            coordinator.metadataDemand(Set.of(PLAIN, SCOPED), Set.of(SCOPED));
            coordinator.sessionScopes("s1", Set.of(scope(42)));

            assertEquals(Set.of(TableScope.unscoped(PLAIN), scope(42)), coordinator.currentDemand());
        }
    }

    /** Two sessions on the SAME scope are one demand — a scope is a value, not a subscription count. */
    @Test
    void twoSessionsOnOneScopeDemandItOnce() {
        final RecordingPublisher publisher = new RecordingPublisher();
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, NO_STORES, inline())) {
            coordinator.sessionScopes("s1", Set.of(scope(42)));
            coordinator.sessionScopes("s2", Set.of(scope(42)));

            assertEquals(Set.of(scope(42)), coordinator.currentDemand());
        }
    }

    /**
     * A session releasing its last scope removes its contribution entirely.
     *
     * <p>A session's END and a session releasing its last scope are the same event here, because they
     * demand the same thing of a source: nothing. That equivalence is what lets the session teardown
     * path — which clears scopes and fires this — stand in for separate end-of-session wiring, with no
     * path that forgets it.
     */
    @Test
    void releasingTheLastScopeDropsTheContribution() {
        final RecordingPublisher publisher = new RecordingPublisher();
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, NO_STORES, inline())) {
            coordinator.metadataDemand(Set.of(PLAIN), Set.of());
            coordinator.sessionScopes("s1", Set.of(scope(42)));
            coordinator.sessionScopes("s1", Set.of());

            assertEquals(Set.of(TableScope.unscoped(PLAIN)), coordinator.currentDemand(),
                    "the released scope is gone, the metadata half remains");
        }
    }

    /**
     * The metadata contribution publishes INLINE, and that ordering is load-bearing.
     *
     * <p>The demand router is created AFTER the first contribution precisely so it seeds from demand
     * already on the bus and opens its subscriptions at once. Lingering this — as a first draft did —
     * makes every table empty for the first poll interval, which reads as a slow source rather than a
     * missed write, and cost a green suite to find.
     */
    @Test
    void theMetadataContributionIsPublishedImmediately() {
        final RecordingPublisher publisher = new RecordingPublisher();
        // A scheduler that NEVER runs anything: whatever is published here was not lingered.
        final ScheduledExecutorService never = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable command, final long delay,
                    final TimeUnit unit) {
                return super.schedule(() -> { }, 1, TimeUnit.HOURS);
            }
        };
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, NO_STORES, never)) {
            coordinator.metadataDemand(Set.of(PLAIN), Set.of());

            assertEquals(1, publisher.published.size(), "metadata demand must not wait for a timer");
            assertEquals(Set.of(TableScope.unscoped(PLAIN)), publisher.published.get(0));

            // ...while a subscription change IS lingered, which is what the timer is for.
            coordinator.sessionScopes("s1", Set.of(scope(42)));
            assertEquals(1, publisher.published.size(), "a scope change coalesces");
        }
    }

    /** A publisher that throws must not kill the only thread that can ever publish again. */
    @Test
    void aFailedPublishIsContained() {
        final DemandPublisher throwing = new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
            }

            @Override
            public void demandScopes(final Set<TableScope> scopes) {
                throw new IllegalStateException("bus down");
            }

            @Override
            public void close() {
            }
        };
        try (DemandCoordinator coordinator = new DemandCoordinator(throwing, NO_STORES, inline())) {
            coordinator.metadataDemand(Set.of(PLAIN), Set.of());
            // The next change still computes, and the whole set is republished — so a transient
            // failure self-heals rather than leaving demand permanently behind.
            coordinator.sessionScopes("s1", Set.of(scope(42)));
            assertTrue(coordinator.currentDemand().contains(scope(42)));
        }
    }

    /**
     * The UI-side stores are told TWICE per publish, widened first and exact only after the publish
     * succeeds (#242).
     *
     * <p>This is the ordering round 1's design got wrong, and the reason it is a test rather than a
     * comment. The store fences incoming rows by what is demanded, so:
     *
     * <ul>
     *   <li>telling it AFTER the host would let a newly demanded scope stream into a store that still
     *       rejects it — rows a client is waiting for, dropped, with nothing to re-send them;</li>
     *   <li>telling it the EXACT set before the publish would narrow the fence even when the publish
     *       failed, tightening it past what the host still believes it should stream.</li>
     * </ul>
     *
     * <p>So: union before, exact after, inside the success path. The project's latch rule — arm the
     * guard before the state it protects, release it last.
     */
    @Test
    void theUiStoresAreToldWidenedBeforeThePublishAndExactAfterIt() {
        final RecordingPublisher publisher = new RecordingPublisher();
        final List<Set<TableScope>> handovers = new ArrayList<>();
        try (DemandCoordinator coordinator =
                new DemandCoordinator(publisher, handovers::add, inline())) {
            coordinator.sessionScopes("s1", Set.of(scope(1L)));
            handovers.clear();

            // s1 swaps one scope for another: a single publish in which the set both widens and narrows.
            coordinator.sessionScopes("s1", Set.of(scope(2L)));

            assertEquals(2, handovers.size(), "one handover before the publish and one after it");
            assertEquals(Set.of(scope(1L), scope(2L)), handovers.get(0),
                    "the FIRST is the union: the fence must admit /etc before the host is told to "
                            + "stream it, or the rows arrive at a store that rejects them");
            assertEquals(Set.of(scope(2L)), handovers.get(1),
                    "the SECOND is exact, and only after the publish returned: the old scope stops "
                            + "being admitted and its rows are evicted");
        }
    }

    /** A FAILED publish must not narrow the fence — it would tighten past what the host still streams. */
    @Test
    void aFailedPublishLeavesTheFenceWidened() {
        final List<Set<TableScope>> handovers = new ArrayList<>();
        final DemandPublisher throwing = new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
            }

            @Override
            public void demandScopes(final Set<TableScope> scopes) {
                throw new IllegalStateException("bus down");
            }

            @Override
            public void close() {
            }
        };
        // A publisher that succeeds ONCE, so `handedOver` is a real previous set rather than empty.
        // With an empty one the widening equals the exact set and the property in this test's name is
        // unobservable — which is what it asserted for two rounds (found by review round 8).
        final boolean[] failFrom = {false};
        final DemandPublisher failsAfterTheFirst = new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
            }

            @Override
            public void demandScopes(final Set<TableScope> scopes) {
                if (failFrom[0]) {
                    throw new IllegalStateException("bus down");
                }
            }

            @Override
            public void close() {
            }
        };
        try (DemandCoordinator coordinator =
                new DemandCoordinator(failsAfterTheFirst, handovers::add, inline())) {
            coordinator.sessionScopes("s1", Set.of(scope(1L)));   // succeeds: handedOver = {1}
            handovers.clear();
            failFrom[0] = true;

            coordinator.sessionScopes("s1", Set.of(scope(2L)));   // swap 1 -> 2, and the publish throws

            assertEquals(1, handovers.size(),
                    "only the widening handover happened: the exact one is inside the success path");
            assertEquals(Set.of(scope(1L), scope(2L)), handovers.get(0),
                    "and it is the UNION, so the fence is never tighter than what the host still "
                            + "believes it is streaming — the failed publish did not take effect, so "
                            + "scope 1 is still live and evicting its rows would drop rows a client can "
                            + "see with nothing to resend them");
        }
        assertEquals(1, handovers.size(), "and nothing narrowed it afterwards");
    }

    /**
     * ...and {@code handedOver} records the last SUCCESSFULLY published set, not the last attempted one.
     *
     * <p>The mutation this exists for: move {@code handedOver = Set.copyOf(demand)} out of the try (into
     * a finally, say). A failed publish would then record its own set, so the NEXT publish widens from
     * a set the host never received — narrowing past the scopes it is still streaming. Round 8 found
     * that no test failed under it.
     */
    @Test
    void aFailedPublishDoesNotBecomeTheBaselineForTheNextWidening() {
        final List<Set<TableScope>> handovers = new ArrayList<>();
        final boolean[] failing = {false};
        final DemandPublisher flaky = new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
            }

            @Override
            public void demandScopes(final Set<TableScope> scopes) {
                if (failing[0]) {
                    throw new IllegalStateException("bus down");
                }
            }

            @Override
            public void close() {
            }
        };
        try (DemandCoordinator coordinator =
                new DemandCoordinator(flaky, handovers::add, inline())) {
            coordinator.sessionScopes("s1", Set.of(scope(1L)));   // succeeds: handedOver = {1}

            failing[0] = true;
            coordinator.sessionScopes("s1", Set.of(scope(2L)));   // fails; must NOT record {2}
            failing[0] = false;
            handovers.clear();

            coordinator.sessionScopes("s1", Set.of(scope(3L)));   // succeeds

            assertEquals(Set.of(scope(1L), scope(3L)), handovers.get(0),
                    "the widening baseline is the last SUCCESSFUL set {1}, not the failed {2}: scope 1 "
                            + "is what the host is still streaming, so it must stay fenced in");
        }
    }


    /**
     * The stores are handed the PUBLISHED set, and a VIRTUAL table's id never reaches them.
     *
     * <p>Only source stores are fenced — {@code MarketDataBackend.tellStoresWhatIsDemanded} skips
     * virtual outputs, and its javadoc says why — and a source store needs the TRANSLATED form,
     * because a client subscribing only to {@code big} is the sole reason {@code files} rows flow and
     * that reason exists only in translation.
     *
     * <p>So there is deliberately ONE form, not two. An earlier revision of this MR handed the stores
     * a union that also carried each held scope untranslated, so that a scoped virtual table's own
     * store could be fenced; three review rounds later that turned out to be unfixable without a
     * backfill path, and the untranslated arm went with it. This case pins the absence: a virtual id
     * reaching a store fence is the bug that revision was trying to fix, and the bug it caused.
     */
    @Test
    void theStoresAreHandedThePublishedSetAndNoVirtualIdReachesThem() {
        final RecordingPublisher publisher = new RecordingPublisher();
        final List<Set<TableScope>> handovers = new ArrayList<>();
        final TableScope virtual = new TableScope("big", FieldMap.builder().int64("folder", 7L).build());
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, handovers::add, inline())) {
            coordinator.metadataDemand(Set.of(PLAIN), Set.of(), Set.of(),
                    scope -> "big".equals(scope.tableId()) ? Set.of(scope(1L)) : Set.of(scope));

            coordinator.sessionScopes("s1", Set.of(virtual));

            final Set<TableScope> published = publisher.published.get(publisher.published.size() - 1);
            final Set<TableScope> forStores = handovers.get(handovers.size() - 1);
            assertEquals(published, forStores,
                    "one form: what the host is told is what the stores are told");
            assertTrue(forStores.stream().noneMatch(s -> "big".equals(s.tableId())),
                    "a virtual table's id must never reach a store fence: " + forStores);
            assertTrue(forStores.contains(scope(1L)),
                    "while the source scope the subscription implies IS fenced in: " + forStores);
        }
    }




    /**
     * A session scope change NEVER waits on the publish monitor.
     *
     * <p>The property, not the modifier. An earlier revision made {@code sessionScopes} synchronized
     * and asserted {@code Modifier.isSynchronized} on it, which pinned the mechanism while leaving the
     * real question untested — and the real question had the opposite answer: that method is reached
     * from {@code ResumableSession.dropSubLocked} under {@code subsLock}, and under {@code sendLock}
     * too on the resume path, so blocking here closes a cycle the review found as a live deadlock:
     *
     * <pre>
     *   sendLock -> coordinator   a session thread dropping a sub while holding its own locks
     *   coordinator -> SubState   `publish()` evicts rows -> notifies a view -> conflation lock
     *   SubState -> sendLock      a flushing thread holds the conflation lock and sends
     * </pre>
     *
     * <p>So this holds the monitor from the test thread — standing in for a publish in flight — and
     * requires the call to complete anyway. Mutation: make {@code sessionScopes} synchronized again and
     * this times out instead of passing.
     */
    @Test
    void aSessionScopeChangeNeverWaitsOnThePublishMonitor() throws InterruptedException {
        final RecordingPublisher publisher = new RecordingPublisher();
        final ScheduledExecutorService never = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable command, final long delay,
                    final TimeUnit unit) {
                return super.schedule(() -> { }, 1, TimeUnit.HOURS);
            }
        };
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, NO_STORES, never)) {
            final CountDownLatch recorded = new CountDownLatch(1);
            final Thread caller = new Thread(() -> {
                coordinator.sessionScopes("s1", Set.of(scope(1L)));
                recorded.countDown();
            }, "session-thread");

            synchronized (coordinator) {       // a publish is in flight, holding the monitor
                caller.start();

                assertTrue(recorded.await(5, TimeUnit.SECONDS),
                        "a session scope change must not block on the publish monitor: it is reached "
                                + "under subsLock (and sendLock on resume), so blocking here closes "
                                + "sendLock -> coordinator -> SubState -> sendLock");
            }
            caller.join();
        }
    }

    /**
     * ...and the contribution swap holds the monitor — asserted STRUCTURALLY, and here that is the
     * honest form rather than a cop-out.
     *
     * <p>I first wrote this behaviourally, as the inverse of the sibling: hold the monitor, call
     * {@code metadataDemand} from another thread, require it not to complete. <strong>The mutation
     * showed that test cannot fail.</strong> Removing {@code synchronized} from {@code metadataDemand}
     * leaves it blocking anyway, because the very next thing it does is call {@code publish(true)},
     * which is synchronized. The method's completion is therefore not a signal about its own modifier,
     * and the thing that differs — whether the contribution SWAP lands between a publish's compute and
     * its handover — has no observable without instrumenting the publish.
     *
     * <p>So the distinction from the round-6 mistake is about availability, not taste: there a
     * behavioural test existed and the modifier assertion stood in for it (and passed while a deadlock
     * was reachable); here no behavioural test exists. What this proves is that the modifier is
     * present; what it does not prove is the absence of another path to the same state. That is stated
     * rather than implied.
     *
     * <p>The other assertion IS load-bearing. Serialising the swap is deadlock-free only because
     * nothing the publish path touches can reach {@code VirtualTableService}'s monitor, and the reason
     * is structural: {@code tellStores} is {@code static} and takes only a map and a set, so it holds
     * no reference to the service to reach it with.
     */
    @Test
    void theContributionSwapIsSerialisedAgainstPublishing() throws NoSuchMethodException {
        final Method swap = DemandCoordinator.class.getDeclaredMethod("metadataDemand", Set.class,
                Set.class, Set.class, java.util.function.Function.class);
        assertTrue(Modifier.isSynchronized(swap.getModifiers()),
                "the contribution swap must not interleave with a publish, or the stores are handed a "
                        + "set computed from the previous activation");

        final Method handover = MarketDataBackend.class.getDeclaredMethod("tellStores", Map.class,
                Set.class);
        assertTrue(Modifier.isStatic(handover.getModifiers()),
                "tellStores must be static and take only (Map, Set): that is what makes it unable to "
                        + "reach VirtualTableService's monitor from under the coordinator's, which is "
                        + "what makes serialising the contribution swap deadlock-free");
    }

    /**
     * An UNCHANGED scope refresh does not re-publish, and so does not re-scan every fenced store.
     *
     * <p>The pre-queue version tested "did this change anything" at the call site and only scheduled
     * when it had. Handing the update over moved that test to the drain, and for a round it was simply
     * dropped: every scope event published, and every publish walks every parameterised source store
     * twice (once per handover phase, each a full row scan with the membership predicate) on the one
     * thread that can ever publish. A scoped view re-subscribes on every param change, so that is a hot
     * path, not a rare one.
     *
     * <p>Behavioural rather than a comment, because a dropped optimisation leaves no other trace: the
     * suite stayed green with it gone.
     */
    @Test
    void anUnchangedScopeRefreshDoesNotRepublish() {
        final RecordingPublisher publisher = new RecordingPublisher();
        final List<Set<TableScope>> handovers = new ArrayList<>();
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, handovers::add,
                inline())) {
            coordinator.sessionScopes("s1", Set.of(scope(1L)));
            final int publishes = publisher.published.size();
            final int told = handovers.size();

            coordinator.sessionScopes("s1", Set.of(scope(1L)));   // byte-identical refresh

            assertEquals(publishes, publisher.published.size(),
                    "an unchanged refresh must not re-publish the same demand to the host");
            assertEquals(told, handovers.size(),
                    "...nor re-hand it to the stores, which costs a full row scan per fenced table");
        }
    }

    /**
     * A FAILED publish is retried by the next publish, even when nothing new moved.
     *
     * <p>The "nothing moved" short-circuit added last round swallowed the retry the failure path
     * relies on. Last successful demand {@code {1}}; a session moves to {@code {2}} and that publish
     * throws, so {@code handedOver} stays {@code {1}}; an identical refresh then drains as "nothing
     * moved" and returns — and the host sits on {@code {1}} indefinitely while {@code {2}} is what is
     * wanted. The pre-short-circuit code could not have this, because every change published. Found by
     * review round 9.
     */
    @Test
    void aFailedPublishIsRetriedEvenWhenNothingMoved() {
        final List<Set<TableScope>> attempts = new ArrayList<>();
        final boolean[] failing = {false};
        final DemandPublisher flaky = new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
            }

            @Override
            public void demandScopes(final Set<TableScope> scopes) {
                attempts.add(Set.copyOf(scopes));
                if (failing[0]) {
                    throw new IllegalStateException("bus down");
                }
            }

            @Override
            public void close() {
            }
        };
        try (DemandCoordinator coordinator = new DemandCoordinator(flaky, NO_STORES, inline())) {
            coordinator.sessionScopes("s1", Set.of(scope(1L)));   // succeeds
            failing[0] = true;
            coordinator.sessionScopes("s1", Set.of(scope(2L)));   // fails; handedOver stays {1}
            failing[0] = false;
            final int before = attempts.size();

            coordinator.sessionScopes("s1", Set.of(scope(2L)));   // IDENTICAL: nothing moves

            assertEquals(before + 1, attempts.size(),
                    "a publish that failed must be retried by the next one, even though this refresh "
                            + "changed nothing — otherwise the host keeps the stale set forever");
            assertEquals(Set.of(scope(2L)), attempts.get(attempts.size() - 1),
                    "and the retry carries the set that was wanted");
        }
    }
}
