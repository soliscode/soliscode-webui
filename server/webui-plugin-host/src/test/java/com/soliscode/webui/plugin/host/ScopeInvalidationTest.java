/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * §4's fourth freshness trigger, and the release signal it cannot exist without (ADR-0035 slice 9).
 *
 * <p>Driven through the real host over the real demand path, because the two things this slice adds are
 * both about WIRING — a signal from a plugin reaching a re-read, and a release reaching a plugin — and a
 * test that called the runtime directly would start downstream of both.
 */
@Timeout(60)
final class ScopeInvalidationTest {

    private static final String TABLE = "files";
    private static final String SOURCE = "fs";
    private static final long AWAIT_NANOS = 10_000_000_000L;

    private final InProcTransport transport = new InProcTransport();
    private DefaultPluginHost host;
    private DemandPublisher demand;

    /**
     * Tear down in the order that stops one test's release landing inside the next one.
     *
     * <p>Closing the demand publisher TOMBSTONES this UI server's demand, which the router picks up and
     * reconciles — a real demand drop, which signals a real release, on the source's scheduler. Resetting
     * the fixture first (as an earlier version did) clears the statics and then lets that release land
     * afterwards, so the next test starts with a release it did not cause. It failed two runs in three,
     * and the first green run was luck rather than evidence.
     *
     * <p>So: stop producing releases, then close what runs them, and only then clear what records them.
     */
    @AfterEach
    void tearDown() {
        if (demand != null) {
            demand.close();
        }
        if (host != null) {
            host.close();
        }
        transport.close();
        WatchingPullPlugin.reset();
    }

    private void start(final Class<? extends com.soliscode.webui.datasource.spi.Plugin> pluginClass) {
        final PluginDescriptor descriptor = new PluginDescriptor(WatchingPullPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 5, 0), Set.of(Capability.SNAPSHOT), Set.of(), null,
                Set.of("dir"), Set.of());
        host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, pluginClass))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults(),
                Duration.ofMillis(20));
        // No cadence: every read after the first is one this test caused, which is what makes a read
        // COUNT mean anything at all here.
        final TableSpec scoped = new TableSpec(TABLE, List.of("dir"),
                TableSpec.of(TABLE, List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")), TableSpec.Feed.polled(Duration.ZERO));
        host.startSource(new SourceDefinition(SOURCE, WatchingPullPlugin.PLUGIN_ID, Map.of(),
                List.of(scoped)));
        demand = transport.demandPublisher("ui-1");
    }

    private static TableScope scope(final String dir) {
        return new TableScope(TABLE, FieldMap.builder().put("dir", dir).build());
    }

    private void demand(final String... dirs) {
        demand.demandScopes(java.util.Arrays.stream(dirs).map(ScopeInvalidationTest::scope)
                .collect(java.util.stream.Collectors.toSet()));
    }

    /**
     * Poll until {@code dir} has {@code times} reads PAST the hold latch, or give up (#229).
     *
     * <p>{@code awaitReads} answers "a read started", which is several statements before the read
     * looks at {@link WatchingPullPlugin#hold}. Arming a latch on the strength of that can catch the
     * very read just watched begin — so anything that arms one waits here first.
     *
     * <p>{@code times} is ABSOLUTE, like {@code awaitReads}: a caller that has already read this scope
     * must pass its own baseline plus one, not {@code 1}.
     */
    private static boolean awaitPastHold(final String dir, final int times) {
        final long deadline = System.nanoTime() + AWAIT_NANOS;
        while (System.nanoTime() < deadline) {
            if (WatchingPullPlugin.PAST_HOLD.getOrDefault(dir, 0) >= times) {
                return true;
            }
            Thread.onSpinWait();
        }
        return false;
    }

    /** Poll until {@code dir} has been read at least {@code times}, or give up. */
    private static boolean awaitReads(final String dir, final int times) {
        final long deadline = System.nanoTime() + AWAIT_NANOS;
        while (System.nanoTime() < deadline) {
            if (WatchingPullPlugin.READS.getOrDefault(dir, 0) >= times) {
                return true;
            }
            Thread.onSpinWait();
        }
        return false;
    }

    private static void settle() {
        settleFor(400);
    }

    /** Spin for {@code millis} — used where the WAIT ITSELF is the condition under test. */
    private static void settleFor(final long millis) {
        final long until = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }

    /** Poll until {@code dir} has been read {@code times}, bounded BELOW a floor under test. */
    private static boolean awaitReadsWithin(final String dir, final int times, final long nanos) {
        final long deadline = System.nanoTime() + nanos;
        while (System.nanoTime() < deadline) {
            if (WatchingPullPlugin.READS.getOrDefault(dir, 0) >= times) {
                return true;
            }
            Thread.onSpinWait();
        }
        return false;
    }

    /** An invalidation re-reads THAT scope, and leaves the other alone. */
    @Test
    void anInvalidationReReadsOnlyTheScopeItNames() {
        start(WatchingPullPlugin.class);
        demand("a", "b");
        assertTrue(awaitReads("a", 1) && awaitReads("b", 1), "both scopes opened");
        final int bBefore = WatchingPullPlugin.READS.get("b");

        WatchingPullPlugin.instance.signalStale(TABLE, "a");

        assertTrue(awaitReads("a", 2), "the named scope was re-read");
        settle();
        assertEquals(bBefore, WatchingPullPlugin.READS.get("b"),
                "a test on ONE scope cannot tell a targeted re-read from a whole-table one");
    }

    /**
     * A scope whose params do not COMPARE EQUAL is a silent no-op — which is why it is logged.
     *
     * <p>`FieldMap` equality is by value and value TYPE, so a source that rebuilds `"a"` as a number
     * matches nothing. Pinned because the specified behaviour for an unknown scope is silence, and
     * silence is also what a feature that never worked looks like.
     */
    @Test
    void paramsTheSourceRebuiltRatherThanRememberedMatchNothing() {
        start(WatchingPullPlugin.class);
        demand("a");
        assertTrue(awaitReads("a", 1));
        final int before = WatchingPullPlugin.READS.get("a");

        // The specified behaviour for an unmatched scope is silence, which is also what a feature that
        // never worked looks like — which is why the DEBUG line exists and why this is pinned. The
        // sharpest form of the hazard, a scope differing only in value TYPE, is pinned as a unit fact
        // in `FieldMapTest`; what this asserts is the end-to-end consequence.
        WatchingPullPlugin.instance.signalStaleRebuilt(TABLE, 1L);

        settle();
        assertEquals(before, WatchingPullPlugin.READS.get("a"), "a rebuilt scope is a different scope");
    }

    /**
     * Every unusable call is the same no-op: no table, a blank one, no params, no source, a source this
     * host does not run, and a scope nobody holds. None is counted as acted on, none re-reads, and none
     * throws back into the caller. A held scope, by contrast, is counted and re-read.
     */
    @Test
    void anUnusableInvalidationIsANoOpAndOnlyAHeldScopeIsActedOn() {
        start(WatchingPullPlugin.class);
        demand("a");
        assertTrue(awaitReads("a", 1));
        final int before = WatchingPullPlugin.READS.get("a");
        final FieldMap a = scope("a").params();

        host.invalidate(SOURCE, null, a);
        host.invalidate(SOURCE, " ", a);
        host.invalidate(SOURCE, TABLE, null);
        host.invalidate(null, TABLE, a);
        host.invalidate("no-such-source", TABLE, a);
        host.invalidate(SOURCE, TABLE, scope("never-demanded").params());

        settle();
        assertEquals(0, host.invalidationsAccepted(), "an unusable invalidation was counted as acted on");
        assertEquals(before, WatchingPullPlugin.READS.get("a"), "an unusable invalidation re-read the scope");

        host.invalidate(SOURCE, TABLE, a);
        assertEquals(1, host.invalidationsAccepted(), "precondition: a held scope is acted on");
        assertTrue(awaitReads("a", before + 1), "precondition: and re-read");
    }

    /**
     * The host answers what a scope is showing from the source that materialises it, and nothing for a
     * table no source serves or a scope no source holds.
     */
    @Test
    void theHostAnswersScopeStateOnlyForAHeldScope() {
        start(WatchingPullPlugin.class);
        demand("a");
        assertTrue(awaitReads("a", 1));

        assertTrue(host.scopeState(scope("a")).isPresent(), "a held scope has a state");
        assertTrue(host.scopeState(scope("b")).isEmpty(), "a served table's unheld scope has none");
        assertTrue(host.scopeState(new TableScope("somewhere-else", scope("a").params())).isEmpty(),
                "a table no source serves has none");
    }

    /** A table this source does not serve is a no-op, not a fault. */
    @Test
    void aTableThisSourceDoesNotServeIsANoOp() {
        start(WatchingPullPlugin.class);
        demand("a");
        assertTrue(awaitReads("a", 1));
        final int before = WatchingPullPlugin.READS.get("a");

        WatchingPullPlugin.instance.signalStale("somewhere-else", "a");

        settle();
        assertEquals(before, WatchingPullPlugin.READS.get("a"));
    }

    /**
     * <strong>A burst inside one floor window is exactly two reads, and the second sees the LAST
     * event.</strong>
     *
     * <p>The content assertion is the point: a count-only test passes against an implementation that
     * drops the last event of a burst, which is the one carrying the change. The floor is LENGTHENED
     * rather than shortened — the opposite of what a deadline seam is usually adjusted for — so the
     * whole burst is inside one window and the count is deterministic.
     */
    @Test
    void aBurstIsCoalescedIntoTwoReadsAndTheSecondSeesTheLastEvent() {
        start(WatchingPullPlugin.class);
        host.setInvalidationFloor(Duration.ofMillis(500));
        demand("a");
        assertTrue(awaitReads("a", 1), "the scope opened");
        final int afterOpen = WatchingPullPlugin.READS.get("a");

        for (int i = 1; i <= 5; i++) {
            WatchingPullPlugin.REPORTED.set(i);
            WatchingPullPlugin.instance.signalStale(TABLE, "a");
        }

        assertTrue(awaitReads("a", afterOpen + 2), "leading edge, then one trailing read");
        settle();
        assertEquals(afterOpen + 2, WatchingPullPlugin.READS.get("a"),
                "five invalidations inside one floor are two reads, not five and not one");
        assertEquals(5, WatchingPullPlugin.LAST_SEEN.get(),
                "the trailing read must observe the LAST event, which is the one that changed something");
    }

    /**
     * A read released by teardown must not repopulate the counters teardown just cleared (#229, MR
     * review).
     *
     * <p>Pinning the FIXTURE, which is unusual and earns it here: `reset()` clears the maps and only
     * then counts the hold latch down, so a read parked on that latch wakes after the clear. The
     * `this != instance` guard at the top of `snapshot` cannot catch it — that read passed the top
     * before the latch existed — so without the second guard after the latch it increments
     * {@code PAST_HOLD} into the next test.
     *
     * <p>Which would be quiet and bad: {@code awaitPastHold} is an absolute count, so one stale
     * increment makes the next arming return immediately and re-opens the exact race #229 closed. A
     * flake that comes back through its own fix is worth a test that cannot be read as tidiness.
     */
    @Test
    void aReadReleasedByTeardownDoesNotRepopulateTheCountersItCleared() {
        start(WatchingPullPlugin.class);
        demand("a");
        assertTrue(awaitReads("a", 1), "the scope opened");
        assertTrue(awaitPastHold("a", 1), "...and finished");

        // Park a read on the latch, exactly as the trailing-read test does.
        WatchingPullPlugin.hold = new CountDownLatch(1);
        final int before = WatchingPullPlugin.READS.get("a");
        WatchingPullPlugin.instance.signalStale(TABLE, "a");
        assertTrue(awaitReads("a", before + 1), "a read is parked on the latch");

        // Teardown while it is parked: clears the maps, then releases it.
        WatchingPullPlugin.reset();

        // The released read must find itself stale and add nothing. Polled rather than read once,
        // because the whole hazard is a write that lands LATER than the observation.
        final long until = System.nanoTime() + 1_000_000_000L;
        while (System.nanoTime() < until) {
            assertTrue(WatchingPullPlugin.PAST_HOLD.isEmpty(),
                    "a read released by reset() repopulated PAST_HOLD: " + WatchingPullPlugin.PAST_HOLD);
            Thread.onSpinWait();
        }
    }

    /**
     * The trailing read is not skipped by a running one.
     *
     * <p>The case that separates `requestRead` (queues) from `materialise` (returns silently when a
     * read is running) — and the one a fast fixture cannot reach, because it needs a read still in
     * flight when the floor expires.
     */
    @Test
    void aTrailingReadIsQueuedBehindARunningReadRatherThanSkipped() {
        start(WatchingPullPlugin.class);
        // Two numbers that have to hold at once, and an earlier version of this test held one at a
        // time. The floor must be LONG enough that the second signal is certainly inside the window —
        // otherwise it takes the leading edge and `requestRead` queues it for reasons that have
        // nothing to do with the trailing path. And the read must still be IN FLIGHT when the floor
        // expires — otherwise `materialise()` would serve the trailing read perfectly well, and this
        // test, which exists for exactly that distinction, cannot see it. 500ms plus a 900ms hold.
        host.setInvalidationFloor(Duration.ofMillis(500));
        demand("a");
        assertTrue(awaitReads("a", 1));
        // ...and wait for that read to be PAST the latch point before arming one (#229). `awaitReads`
        // returns when the read STARTS, and the read looks at `hold` several statements later — so
        // arming here on the strength of a start could catch the opening read instead of the leading
        // edge below. It would then block for the latch's full ten seconds, the scope would serialise
        // the leading read behind it, and this test would fail at "the leading read started" with
        // nothing in the trace to say why. Two statements wide, so it was rare and survived a year.
        assertTrue(awaitPastHold("a", 1), "the opening read finished before the latch is armed");
        final int before = WatchingPullPlugin.READS.get("a");

        WatchingPullPlugin.hold = new CountDownLatch(1);
        WatchingPullPlugin.instance.signalStale(TABLE, "a");     // leading edge: starts and blocks
        assertTrue(awaitReads("a", before + 1), "the leading read started");
        WatchingPullPlugin.REPORTED.set(9);
        WatchingPullPlugin.instance.signalStale(TABLE, "a");     // inside the floor: schedules trailing
        settleFor(900);                                           // ...and the floor expires while HELD
        WatchingPullPlugin.hold.countDown();

        assertTrue(awaitReads("a", before + 2),
                "the trailing read must QUEUE behind the running one, not be silently skipped");
    }

    /** The release signal reaches the plugin, with the scope that was dropped. */
    @Test
    void aDemandDropTellsTheSourceWhichScopeWasReleased() {
        start(WatchingPullPlugin.class);
        demand("a", "b");
        assertTrue(awaitReads("a", 1) && awaitReads("b", 1));

        demand("b");   // drop "a"

        final long deadline = System.nanoTime() + AWAIT_NANOS;
        while (WatchingPullPlugin.RELEASED.isEmpty() && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(1, WatchingPullPlugin.RELEASED.size(), "one release, for one dropped scope");
        assertEquals("a", WatchingPullPlugin.RELEASED.get(0).getString("dir"));
    }

    /** A host close is NOT a release: the plugin's own stop() ends everything it runs. */
    @Test
    void aHostCloseDoesNotSignalAnyRelease() {
        start(WatchingPullPlugin.class);
        demand("a");
        assertTrue(awaitReads("a", 1));

        WatchingPullPlugin.RELEASED.clear();   // assert about the CLOSE, not about what preceded it
        host.close();
        host = null;
        settle();

        assertTrue(WatchingPullPlugin.RELEASED.isEmpty(),
                "a close is followed by stop(), which releases everything the plugin holds");
    }

    /**
     * <strong>The two floors do not share a stamp, in either direction.</strong>
     *
     * <p>The finding this exists for: {@code allowManualRead} already takes a floor as a PARAMETER and
     * stamps {@code lastManualStart}, so passing it a different number is what an implementer reaches
     * for — and then a source's signal spends the USER's budget, and their next Refresh click comes
     * back {@code RATE_LIMITED} because of something they did not do. The converse matters too: a
     * manual read must not spend the invalidation floor, or a burst's read count turns on whether
     * somebody happened to click.
     */
    @Test
    void aSourcesSignalDoesNotSpendTheUsersRefreshBudget() {
        start(WatchingPullPlugin.class);
        // LONG enough that a shared stamp would visibly suppress the next read in either direction. A
        // 1ms floor made the converse half unfalsifiable: everything is outside a 1ms window.
        host.setInvalidationFloor(Duration.ofMillis(500));
        demand("a");
        assertTrue(awaitReads("a", 1));
        final int afterOpen = WatchingPullPlugin.READS.get("a");

        WatchingPullPlugin.instance.signalStale(TABLE, "a");
        assertTrue(awaitReads("a", afterOpen + 1), "the source's read happened");

        assertTrue(host.allowManualRefresh(scope("a")),
                "a click right after a source-signalled read must be served, not RATE_LIMITED");
    }

    /** ...and the converse: a real manual READ must not spend the source's floor either. */
    @Test
    void aUsersRefreshDoesNotSpendTheSourcesFloor() {
        start(WatchingPullPlugin.class);
        host.setInvalidationFloor(Duration.ofSeconds(2));
        demand("a");
        assertTrue(awaitReads("a", 1), "the scope opened");

        host.refresh(scope("a"));                       // a REAL manual read, not a floor check
        assertTrue(awaitReads("a", 2), "the manual read happened");   // waited for, not raced

        WatchingPullPlugin.instance.signalStale(TABLE, "a");

        // Bounded BELOW the floor, which is the whole assertion: with a 10s wait against a 2s floor,
        // "read immediately" and "pushed into the trailing window and read 2s later" are the same
        // observation, and the regression this case names — every read stamping the invalidation
        // floor — passes. A test about a rate floor cannot wait longer than the floor.
        assertTrue(awaitReadsWithin("a", 3, 1_000_000_000L),
                "a user's read must not push the source's next signal into the trailing window");
    }

    /**
     * A PUSH scope's release does not signal: closing the {@link
     * com.soliscode.webui.datasource.spi.Subscription} the plugin returned already is the signal, and
     * firing both would tell a push source twice about one release.
     */
    @Test
    void aPushScopeReleaseDoesNotSignal() {
        final PluginDescriptor descriptor = new PluginDescriptor(WatchingPullPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 5, 0),
                Set.of(Capability.SUBSCRIBE, Capability.SNAPSHOT), Set.of(), null, Set.of(), Set.of());
        host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, WatchingPullPlugin.class))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults(),
                Duration.ofMillis(20));
        // No `Feed.polled`, so this table is PUSH — the runtime opens a subscription rather than a
        // materialisation, and there is nothing here for the pull release path to signal about. Also
        // UNSCOPED, because a scoped push table needs the widened `subscribe` this fixture does not
        // override, and the host refuses such a source at start (slice 1) — correctly, and for a reason
        // that has nothing to do with what this test is asking.
        final TableSpec pushed = TableSpec.of(TABLE, List.of("dir"));
        host.startSource(new SourceDefinition(SOURCE, WatchingPullPlugin.PLUGIN_ID, Map.of(),
                List.of(pushed)));
        demand = transport.demandPublisher("ui-1");

        demand.demand(Set.of(TABLE));
        settle();
        demand.demand(Set.of());
        settle();

        // The assertion above this one is what makes the one below mean anything: an earlier version of
        // this test passed because the fixture had no `subscribe`, so the push open threw, no `open`
        // entry existed, and nothing was ever released. It asserted a rule that was also unimplemented.
        assertEquals(1, WatchingPullPlugin.SUBSCRIPTIONS_CLOSED.get(),
                "the push scope really was opened and really was released");
        assertTrue(WatchingPullPlugin.RELEASED.isEmpty(),
                "a push release is the Subscription close, and must not ALSO come through here");
    }

    /**
     * The short-circuit BRANCH, not just the predicate that feeds it.
     *
     * <p>ADR case 31 says a non-overriding plugin is never called, and that combination is not
     * observable: such a plugin inherits a body that does nothing, so called and not-called look
     * identical. The branch itself IS observable from the other side — an OVERRIDING fixture with the
     * flag forced false must see no callback — which shrinks what is covered only by inspection from
     * "the flag and its wiring" to the single line that computes it.
     */
    @Test
    void theFlagGatesTheCallback() {
        final VirtualThreadScheduler runtimeScheduler = new VirtualThreadScheduler();
        final TableSpec pulled = new TableSpec(TABLE, List.of("dir"),
                TableSpec.of(TABLE, List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")), TableSpec.Feed.polled(Duration.ZERO));
        final SourceRuntime runtime = SourceRuntime.create(transport,
                new SourceDefinition(SOURCE, WatchingPullPlugin.PLUGIN_ID, Map.of(), List.of(pulled)),
                false, Clock.systemUTC(), runtimeScheduler);
        try {
            final WatchingPullPlugin plugin = new WatchingPullPlugin();
            plugin.init(new SimplePluginContext(SOURCE, Map.of(), runtimeScheduler));
            runtime.start();
            runtime.onActivate(plugin);

            runtime.signalsRelease(false);
            runtime.demandScopes(Set.of(scope("a")));
            assertTrue(awaitReads("a", 1), "the scope opened");
            runtime.demandScopes(Set.of());
            settle();
            assertTrue(WatchingPullPlugin.RELEASED.isEmpty(), "flag false: no callback");

            runtime.signalsRelease(true);
            runtime.demandScopes(Set.of(scope("b")));
            assertTrue(awaitReads("b", 1), "the second scope opened");
            runtime.demandScopes(Set.of());
            final long deadline = System.nanoTime() + AWAIT_NANOS;
            while (WatchingPullPlugin.RELEASED.isEmpty() && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(1, WatchingPullPlugin.RELEASED.size(), "flag true: exactly one callback");
        } finally {
            runtime.close();
            runtimeScheduler.close();
        }
    }

    /**
     * A plugin that does not OVERRIDE `scopeReleased` is never called.
     *
     * <p>Without this the short-circuit is invisible — being called and doing nothing is
     * indistinguishable from not being called — and it is also what makes the slice's claim that the
     * release branch is unreachable for every source in this repo true rather than hopeful.
     */
    @Test
    void aPluginThatDoesNotOverrideIsNeverToldAboutARelease() {
        assertFalse(DefaultPluginHost.overridesScopeReleased(new DiscoveredPlugin(
                        new PluginDescriptor("test.x", Version.of(1, 0, 0), Version.of(0, 5, 0),
                                Set.of(Capability.SNAPSHOT)), RefusingTestPlugin.class)),
                "a plugin on the inherited default is never called");
        assertTrue(DefaultPluginHost.overridesScopeReleased(new DiscoveredPlugin(
                        new PluginDescriptor(WatchingPullPlugin.PLUGIN_ID, Version.of(1, 0, 0),
                                Version.of(0, 5, 0), Set.of(Capability.SNAPSHOT)), WatchingPullPlugin.class)),
                "...and one that overrides it is");
    }
}
