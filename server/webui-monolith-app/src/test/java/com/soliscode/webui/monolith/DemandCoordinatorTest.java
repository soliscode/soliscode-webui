package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, inline())) {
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
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, inline())) {
            coordinator.metadataDemand(Set.of(PLAIN, SCOPED), Set.of(SCOPED));
            coordinator.sessionScopes("s1", Set.of(scope(42)));

            assertEquals(Set.of(TableScope.unscoped(PLAIN), scope(42)), coordinator.currentDemand());
        }
    }

    /** Two sessions on the SAME scope are one demand — a scope is a value, not a subscription count. */
    @Test
    void twoSessionsOnOneScopeDemandItOnce() {
        final RecordingPublisher publisher = new RecordingPublisher();
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, inline())) {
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
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, inline())) {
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
        try (DemandCoordinator coordinator = new DemandCoordinator(publisher, never)) {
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
        try (DemandCoordinator coordinator = new DemandCoordinator(throwing, inline())) {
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
        try (DemandCoordinator coordinator =
                new DemandCoordinator(throwing, handovers::add, inline())) {
            coordinator.sessionScopes("s1", Set.of(scope(1L)));

            assertEquals(1, handovers.size(),
                    "only the widening handover happened: the exact one is inside the success path, so "
                            + "a contained publish failure cannot leave the fence tighter than the "
                            + "host's view of what it should be streaming");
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
     * A publish whose demand MOVES mid-flight does not narrow to the set it started with.
     *
     * <p>{@code publish()} computes the set, widens, hands it to the host, then narrows. A session
     * re-subscribing in that window — {@code sessionScopes} is not on this monitor — used to be
     * narrowed away anyway: the source store would evict and fence a scope that is demanded again,
     * while the host may still be streaming it, and nothing replays the rows dropped in between. That
     * is this MR's own defect arriving through its own handover, and it was a review Blocker.
     *
     * <p>Driven deterministically rather than with threads: the publisher re-adds a scope from inside
     * {@code demandScopes}, which is exactly "it landed between the publish and the narrow". Once only,
     * or the inline scheduler would recurse.
     */
    @Test
    void aPublishWhoseDemandMovesMidFlightDoesNotNarrowToTheStaleSet() {
        final List<Set<TableScope>> handovers = new ArrayList<>();
        final TableScope kept = scope(7L);
        final DemandCoordinator[] box = new DemandCoordinator[1];
        // ARMED only for the release publish. Without this the trap sprang on `metadataDemand`'s
        // publish — also empty — so the re-subscribe landed during SETUP, the release then computed a
        // non-empty set, and the window was never entered. The test passed, including its own
        // `fired[0]` premise assertion, while asserting nothing.
        final boolean[] armed = {false};
        final boolean[] fired = {false};
        final DemandPublisher republishing = new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
                throw new AssertionError("the coordinator publishes SCOPES, never bare ids");
            }

            @Override
            public void demandScopes(final Set<TableScope> scopes) {
                if (armed[0] && !fired[0] && scopes.isEmpty()) {
                    fired[0] = true;                            // the release publish is in flight...
                    box[0].sessionScopes("s2", Set.of(kept));   // ...and a re-subscribe lands now
                }
            }

            @Override
            public void close() {
            }
        };
        try (DemandCoordinator coordinator = new DemandCoordinator(republishing, handovers::add,
                inline())) {
            box[0] = coordinator;
            coordinator.metadataDemand(Set.of(), Set.of(SCOPED), Set.of(), Set::of);
            coordinator.sessionScopes("s1", Set.of(kept));
            handovers.clear();
            armed[0] = true;

            coordinator.sessionScopes("s1", Set.of());   // release: this publish computes empty

            assertTrue(fired[0], "premise: the re-subscribe landed inside the release publish");
            assertTrue(handovers.get(handovers.size() - 1).contains(kept),
                    "the stores must not be narrowed to a set that no longer describes the demand — "
                            + "evicting a re-demanded scope drops rows nothing will resend: "
                            + handovers);
        }
    }

    /**
     * ...and the same for a METADATA change mid-publish, which arrives by a different door.
     *
     * <p>`metadataDemand` does not go through `schedule()` — it publishes inline, deliberately, so the
     * demand router seeds at startup rather than waiting out a linger — so it was the one demand change
     * the revision counter did not see. An activation landing inside a publish therefore left that
     * publish's revision unchanged, and it narrowed the stores to a set computed from the OLD
     * contribution: rows evicted for scopes the new contribution still demands, which no later publish
     * brings back.
     *
     * <p>Found while answering a review question rather than by the review. The cross-thread case is
     * closed by the monitor; this case is the RE-ENTRANT one, which a monitor cannot close because it
     * is already held — and it is the one a single-threaded test can pin.
     */
    @Test
    void aMetadataChangeMidPublishAlsoPreventsTheStaleNarrow() {
        final List<Set<TableScope>> handovers = new ArrayList<>();
        final TableScope kept = scope(7L);
        final DemandCoordinator[] box = new DemandCoordinator[1];
        final boolean[] armed = {false};
        final boolean[] fired = {false};
        final DemandPublisher activating = new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
                throw new AssertionError("the coordinator publishes SCOPES, never bare ids");
            }

            @Override
            public void demandScopes(final Set<TableScope> scopes) {
                if (armed[0] && !fired[0] && scopes.isEmpty()) {
                    fired[0] = true;                 // the release publish is in flight...
                    box[0].metadataDemand(Set.of(PLAIN), Set.of(), Set.of(), Set::of);  // ...activation
                }
            }

            @Override
            public void close() {
            }
        };
        try (DemandCoordinator coordinator = new DemandCoordinator(activating, handovers::add,
                inline())) {
            box[0] = coordinator;
            coordinator.metadataDemand(Set.of(), Set.of(SCOPED), Set.of(), Set::of);
            coordinator.sessionScopes("s1", Set.of(kept));
            handovers.clear();
            armed[0] = true;

            coordinator.sessionScopes("s1", Set.of());   // release: this publish computes empty

            assertTrue(fired[0], "premise: the activation landed inside the release publish");
            assertTrue(handovers.get(handovers.size() - 1).contains(TableScope.unscoped(PLAIN)),
                    "the stores must not be narrowed past a contribution that arrived mid-publish: "
                            + handovers);
        }
    }
}
