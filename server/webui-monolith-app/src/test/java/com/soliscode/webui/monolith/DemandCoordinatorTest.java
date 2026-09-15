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
}
