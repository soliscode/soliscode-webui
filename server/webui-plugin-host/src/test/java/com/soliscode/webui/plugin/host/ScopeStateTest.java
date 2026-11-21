/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a materialised scope is SHOWING (ADR-0035 §4): incomplete when the source truncated its
 * answer, so the rows held are a prefix of the scope.
 *
 * <p>The state is read at send time by the tier that renders it, and the sink only says WHICH scope
 * moved — so what has to hold here is that the map is right whenever anyone looks, and that a look is
 * prompted exactly when something changed.
 */
final class ScopeStateTest {

    private static final TableScope HOME =
            new TableScope("files", FieldMap.builder().put("dir", "/home").build());

    private final InProcTransport transport = new InProcTransport();
    private final VirtualThreadScheduler scheduler = new VirtualThreadScheduler();
    private SourceRuntime runtime;

    @AfterEach
    void tearDown() {
        if (runtime != null) {
            runtime.close();
        }
        scheduler.close();
        transport.close();
    }

    private void startWith(final PullPlugin plugin, final Duration cadence) {
        final TableSpec pulled = new TableSpec("files", List.of("dir"),
                TableSpec.of("files", List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")), TableSpec.Feed.polled(cadence));
        runtime = SourceRuntime.create(transport,
                new SourceDefinition("fs", PullPlugin.PLUGIN_ID, Map.of(), List.of(pulled)),
                false, Clock.systemUTC(), scheduler);
        runtime.start();
        runtime.onActivate(plugin);
    }

    @Test
    void aTruncatedSnapshotLeavesTheScopeIncompleteUntilAWholeOneArrives() {
        final PullPlugin plugin = new PullPlugin();
        plugin.truncate.set(true);
        startWith(plugin, Duration.ofMillis(40));
        runtime.demandScopes(Set.of(HOME));

        assertTrue(waitForState(ScopeState.TRUNCATED),
                "a truncated materialisation leaves the scope incomplete");

        // PERSISTENT, not a moment: it stays true across refreshes that keep truncating, and is
        // cleared only by one that does not.
        plugin.truncate.set(false);
        assertTrue(waitForState(ScopeState.COMPLETE),
                "an untruncated materialisation clears it");
    }

    @Test
    void theSinkIsWokenWhenTheStateMOVESAndNotOnEveryRefresh() throws Exception {
        final PullPlugin plugin = new PullPlugin();
        plugin.truncate.set(true);
        final LinkedBlockingQueue<TableScope> wakes = new LinkedBlockingQueue<>();
        startWith(plugin, Duration.ofMillis(20));
        runtime.scopeStateSink(wakes::add);
        runtime.demandScopes(Set.of(HOME));

        // ONE wake for the transition into truncated, and none for the refreshes that keep finding
        // the same thing — a cadence would otherwise bill every client a frame per tick for a fact
        // they already hold.
        assertNotNull(wakes.poll(5, TimeUnit.SECONDS), "no wake for the transition");
        wakes.clear();
        assertTrue(waitForState(ScopeState.TRUNCATED), "the scope should be truncated");
        LockSupport.parkNanos(200_000_000L);   // several refresh ticks at 20ms
        assertTrue(wakes.isEmpty(), "a refresh that finds the same state must wake nobody");
        // The value the reader would read, which is the whole contract: the wake is only a prompt,
        // and what it prompts is a READ.
        assertEquals(ScopeState.TRUNCATED, runtime.scopeState(HOME).orElseThrow());
    }

    @Test
    void releasingAScopeForgetsItsState() {
        final PullPlugin plugin = new PullPlugin();
        plugin.truncate.set(true);
        startWith(plugin, Duration.ofMillis(30));
        runtime.demandScopes(Set.of(HOME));
        assertTrue(waitForState(ScopeState.TRUNCATED), "never became incomplete");

        runtime.demandScopes(Set.of());

        assertTrue(runtime.scopeState(HOME).isEmpty(),
                "a released scope keeps no state: empty means 'not mine', and a re-opened scope must"
                        + " not inherit the truncation of a materialisation nobody holds any more");
    }

    @Test
    void aSnapshotThatLANDSAfterItsScopeWasReleasedRestoresNothing() throws Exception {
        final PullPlugin plugin = new PullPlugin();
        plugin.truncate.set(true);
        plugin.blockFirst.set(true);
        startWith(plugin, Duration.ZERO);
        runtime.demandScopes(Set.of(HOME));
        assertTrue(plugin.entered.await(5, TimeUnit.SECONDS), "the snapshot was never asked for");

        // Released while its answer is still being read. The scheduled refresh is cancelled, but the
        // call already inside the plugin is not — it returns when it returns.
        assertEquals(1, plugin.calls.get(), "exactly one snapshot should be in flight");
        runtime.demandScopes(Set.of());
        assertTrue(runtime.scopeState(HOME).isEmpty(), "release should have evicted the state");

        plugin.release.countDown();

        // ...and what comes back must not resurrect it. A scope nobody holds whose state says
        // `incomplete` would tell the NEXT subscription its rows are a prefix, on the authority of a
        // materialisation that was discarded — and no further refresh would ever correct it.
        final long deadline = System.nanoTime() + 2_000_000_000L;
        while (System.nanoTime() < deadline) {
            assertTrue(runtime.scopeState(HOME).isEmpty(),
                    "a released scope was given state back by an in-flight snapshot");
            LockSupport.parkNanos(10_000_000L);
        }
    }

    @Test
    void aFirstAnswerThatBEATSTheScopeRegistrationIsStillRecorded() {
        // The ordering the seed exists for. `schedule` hands the task to a virtual thread, so a fast
        // first refresh can finish before `openMaterialisation` has finished registering the scope —
        // and since the entry's PRESENCE is what says the scope is ours, a truncation that arrived
        // first would be dropped as belonging to a scope nobody holds, with a ONE-SHOT table then
        // wrong forever. Made deterministic by a scheduler that runs the task inline at schedule
        // time, which is the worst case rather than an unlikely one.
        final PullPlugin plugin = new PullPlugin();
        plugin.truncate.set(true);
        final TableSpec pulled = new TableSpec("files", List.of("dir"),
                TableSpec.of("files", List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")), TableSpec.Feed.polled(Duration.ZERO));
        runtime = SourceRuntime.create(transport,
                new SourceDefinition("fs", PullPlugin.PLUGIN_ID, Map.of(), List.of(pulled)),
                false, Clock.systemUTC(), new InlineScheduler());
        runtime.start();
        runtime.onActivate(plugin);

        runtime.demandScopes(Set.of(HOME));

        assertEquals(ScopeState.TRUNCATED, runtime.scopeState(HOME).orElseThrow(),
                "the first materialisation's truncation was lost to the registration order");
    }

    @Test
    void reOpeningAStillMaterialisedScopeKeepsWhatIsKnownAboutIt() {
        final PullPlugin plugin = new PullPlugin();
        plugin.truncate.set(true);
        startWith(plugin, Duration.ZERO);
        runtime.demandScopes(Set.of(HOME));
        assertTrue(waitForState(ScopeState.TRUNCATED), "never became truncated");

        // A restart, with the demand still held. `open` is cleared and re-established, but nothing
        // is RELEASED — eviction follows demand — so the rows are still in the cache and the claim
        // that they are a prefix is still true of them.
        //
        // The fresh materialisation is held open across the assertion. Otherwise it answers at once
        // and re-records the same truncation, restoring whatever the re-open clobbered and hiding
        // the clobber entirely — which is exactly what this test did until it was mutation-checked.
        plugin.blockNext.set(true);
        runtime.onDeactivate();
        runtime.onActivate(plugin);

        try {
            assertEquals(ScopeState.TRUNCATED, runtime.scopeState(HOME).orElseThrow(),
                    "a re-open told every client the rows were whole, on no authority at all");
        } finally {
            plugin.nextRelease.countDown();
        }
    }

    @Test
    void anAnswerBlockedAcrossAReleaseCannotOverwriteTheScopesNEWMaterialisation() throws Exception {
        final PullPlugin plugin = new PullPlugin();
        plugin.truncate.set(true);
        plugin.blockFirst.set(true);
        startWith(plugin, Duration.ZERO);
        runtime.demandScopes(Set.of(HOME));
        assertTrue(plugin.entered.await(5, TimeUnit.SECONDS), "the snapshot was never asked for");

        // Release, then demand the SAME scope again. The second materialisation is a different
        // object with a fresh entry, and it answers without truncating.
        runtime.demandScopes(Set.of());
        plugin.truncate.set(false);
        runtime.demandScopes(Set.of(HOME));
        // Waiting on the STATE is a real wait since 5c-i: a re-open after a release is a FIRST open,
        // so it seeds UNREAD and only the second answer landing moves it to COMPLETE. It used to
        // wait for nothing — the seed was COMPLETE — so the two answers then landed in whichever
        // order the machine felt like, which is how this test passed against the bug in one run and
        // failed in the next. Waiting on the CALL is not enough either: the counter is incremented
        // on entry, before the answer is built, drained and applied.
        assertTrue(waitForState(ScopeState.COMPLETE),
                "the re-opened scope never recorded its own answer");

        // ...and now the FIRST answer comes back, truncated, about rows that were evicted. An entry
        // exists again, so "is there an entry" is not the question — "is this still the
        // materialisation that owns it" is.
        plugin.release.countDown();
        final long deadline = System.nanoTime() + 2_000_000_000L;
        while (System.nanoTime() < deadline) {
            assertEquals(ScopeState.COMPLETE, runtime.scopeState(HOME).orElseThrow(),
                    "a superseded materialisation overwrote the live one's answer");
            LockSupport.parkNanos(10_000_000L);
        }
    }

    @Test
    void aCLOSEDRuntimeHoldsNothingAndSaysNothing() throws Exception {
        final PullPlugin plugin = new PullPlugin();
        plugin.truncate.set(true);
        plugin.blockFirst.set(true);
        startWith(plugin, Duration.ZERO);
        runtime.demandScopes(Set.of(HOME));
        assertTrue(plugin.entered.await(5, TimeUnit.SECONDS), "the snapshot was never asked for");

        runtime.close();

        // Closed and released are the same fact from a reader's side: the rows are gone, so the
        // claim about them must be too — and the answer still inside the plugin must not put one
        // back afterwards.
        assertTrue(runtime.scopeState(HOME).isEmpty(), "a closed runtime still answered for a scope");
        plugin.release.countDown();
        final long deadline = System.nanoTime() + 1_000_000_000L;
        while (System.nanoTime() < deadline) {
            assertTrue(runtime.scopeState(HOME).isEmpty(),
                    "an answer landing after close gave a closed runtime state back");
            LockSupport.parkNanos(10_000_000L);
        }
        runtime = null;   // already closed; the fixture must not close it twice
    }

    @Test
    void aFreshlyOpenedScopeHasLookedAtNothingAndSaysSo() throws Exception {
        final PullPlugin plugin = new PullPlugin();
        plugin.truncate.set(true);
        plugin.blockFirst.set(true);
        startWith(plugin, Duration.ZERO);
        runtime.demandScopes(Set.of(HOME));
        assertTrue(plugin.entered.await(5, TimeUnit.SECONDS), "the snapshot was never asked for");

        // The entry exists — the scope IS ours, which is what `record` tests for — and yet nobody
        // has answered for it. Seeding COMPLETE here asserted the rows were whole on the authority
        // of nothing having looked, four lines below a comment refusing to make that exact claim.
        final ScopeState opened = runtime.scopeState(HOME).orElseThrow();
        assertEquals(ScopeState.UNREAD, opened, "a scope nothing has read must not claim to be whole");
        assertFalse(opened.incomplete(), "UNREAD is not a truncation either — it is an absence");
        assertFalse(opened.known(),
                "a reader has to be able to tell 'nothing is cut' from 'nothing has looked'");

        // ...and it stops being UNREAD the moment something does look.
        plugin.release.countDown();
        assertTrue(waitForState(ScopeState.TRUNCATED), "the first answer never landed");
    }

    @Test
    void theFirstWholeReadOfAReOpenedScopeWAKES() throws Exception {
        final PullPlugin plugin = new PullPlugin();
        plugin.truncate.set(true);
        final LinkedBlockingQueue<TableScope> wakes = new LinkedBlockingQueue<>();
        startWith(plugin, Duration.ZERO);
        runtime.demandScopes(Set.of(HOME));
        assertTrue(waitForState(ScopeState.TRUNCATED), "never became truncated");
        runtime.scopeStateSink(wakes::add);

        // Released and re-opened with the source no longer cutting — the shape a dataSource removed
        // and re-added produces, and one a SUBSCRIPTION survives: the served set is frozen at boot,
        // so the client above this scope is still there holding `incomplete` from before.
        runtime.demandScopes(Set.of());
        plugin.truncate.set(false);
        runtime.demandScopes(Set.of(HOME));

        // THE reason UNREAD exists. Seeded COMPLETE, the first whole read is COMPLETE -> COMPLETE,
        // which is not a transition, so `record` wakes nobody, no frame is sent, and that client
        // holds a truncation that nothing can ever take back. From UNREAD the same read MOVES.
        assertNotNull(wakes.poll(5, TimeUnit.SECONDS),
                "the first read of a re-opened scope must wake, or a stale truncation never clears");
        assertEquals(ScopeState.COMPLETE, runtime.scopeState(HOME).orElseThrow());
    }

    /**
     * The whole truth table of the two accessors, in the module that owns them.
     *
     * <p>Not padding. Both are called exactly once elsewhere in this module, each on {@code UNREAD},
     * so each had one outcome covered and one missed — and {@code incomplete()} returning the constant
     * {@code false} survived the entire plugin-host suite, caught only by an integration test two
     * modules away. ({@code true} was already killed, by the UNREAD assertion above.)
     * The central accessor of this enum should be pinned where the enum lives.
     */
    @Test
    void theAccessorsSayExactlyWhichStatesAreTruncatedAndWhichAreKnown() {
        assertTrue(ScopeState.TRUNCATED.incomplete(), "a cut read is the ONLY incomplete state");
        assertFalse(ScopeState.COMPLETE.incomplete(), "a whole read is not a prefix");
        assertFalse(ScopeState.UNREAD.incomplete(),
                "nothing having LOOKED is not a truncation — it is an absence of an answer");

        assertTrue(ScopeState.TRUNCATED.known(), "a cut read is an answer");
        assertTrue(ScopeState.COMPLETE.known(), "a whole read is an answer");
        assertFalse(ScopeState.UNREAD.known(),
                "UNREAD is the one state a sender must treat as ABSENT rather than as `false`");
    }

    @Test
    void aScopeWithNoMaterialisationHasNoState() {
        startWith(new PullPlugin(), Duration.ofMillis(30));
        assertTrue(runtime.scopeState(HOME).isEmpty(), "nothing is materialised yet");
        assertFalse(runtime.serves("other"), "the table routing is by served table");
        assertTrue(runtime.serves("files"));
    }

    private boolean waitForState(final ScopeState expected) {
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (expected.equals(runtime.scopeState(HOME).orElse(null))) {
                return true;
            }
            LockSupport.parkNanos(5_000_000L);
        }
        return false;
    }

    /** Runs everything at schedule time, on the calling thread: the worst case for ordering. */
    private static final class InlineScheduler implements Scheduler {

        @Override
        public void execute(final Runnable task) {
            task.run();
        }

        @Override
        public ScheduledHandle schedule(final Runnable task, final Duration delay) {
            task.run();
            return new DoneHandle();
        }

        @Override
        public ScheduledHandle scheduleAtFixedRate(final Runnable task, final Duration initialDelay,
                final Duration period) {
            task.run();
            return new DoneHandle();
        }
    }

    /** Already run, nothing to cancel. */
    private static final class DoneHandle implements ScheduledHandle {

        @Override
        public void cancel() {
        }

        @Override
        public boolean isCancelled() {
            return true;
        }
    }

    /** A pull plugin whose snapshot can be held open, and can claim truncation on demand. */
    public static final class PullPlugin implements DataSourcePlugin {

        static final String PLUGIN_ID = "test.scope-state";

        /** Fires once a read has ENTERED, counted itself, and decided whether it owns the hold —
         *  in that order, so a waiter can rely on all three (#231). */
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean truncate = new AtomicBoolean();
        final AtomicBoolean blockFirst = new AtomicBoolean();
        /** Snapshots ASKED FOR — incremented on ENTRY, so it says a read STARTED and never that its
         *  answer landed. Ordering a step on this alone races the apply; since 5c-i the state map
         *  seeds UNREAD, so waiting for a real value is the stronger wait. Written BEFORE
         *  {@link #entered} counts down (#231), which is what makes awaiting that latch a valid way
         *  to read this at all. */
        final AtomicInteger calls = new AtomicInteger();
        /** Arm before a RE-open, so the fresh materialisation is still reading while a test looks. */
        final AtomicBoolean blockNext = new AtomicBoolean();
        final CountDownLatch nextRelease = new CountDownLatch(1);
        private final AtomicBoolean held = new AtomicBoolean();

        public PullPlugin() {
        }

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0),
                    Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("dir"), Set.of());
        }

        @Override
        public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
            calls.incrementAndGet();
            // Decided on ENTRY, before any blocking — as a real source does, since the answer
            // describes what it read. Reading the flag on the way OUT made a held-open snapshot come
            // back carrying whatever the test had switched to meanwhile, which is how the
            // superseded-answer test came to prove nothing.
            final boolean cut = truncate.get();
            // Claim the hold BEFORE the latch, for the same reason the counter is written before it.
            final boolean mine = blockFirst.get() && held.compareAndSet(false, true);
            // THE LATCH IS LAST (#231). Everything a waiter may rely on — the entry count, and which
            // read owns the hold — is already true when `entered` fires, so `await()` returning is a
            // happens-before edge for all of it. Released first, as it was, it licensed observations
            // of state this method had not written yet, and both ways of getting that wrong were
            // live: `calls` read as 0 by the test that asserts exactly one read is in flight, and a
            // re-demanded SECOND read winning the `held` CAS because the first had not reached it,
            // which inverts which read is blocked and quietly dissolves the superseded-answer test's
            // premise. Both reproduce every run with a 50ms park in the window this closes.
            entered.countDown();
            if (mine) {
                try {
                    // Only the FIRST read blocks, and only until the test lets it go — a seam kept
                    // for a test that needs a materialisation to still be running.
                    release.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            } else if (blockNext.get()) {
                try {
                    blockNext.set(false);
                    nextRelease.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            final String dir = request.params().has("dir") ? request.params().getString("dir") : "";
            final Iterator<Map.Entry<RecordKey, FieldMap>> rows = List.of(Map.entry(RecordKey.of(dir),
                    FieldMap.builder().put("dir", dir).build())).iterator();
            return new SnapshotResult() {
                @Override
                public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                    return rows;
                }

                @Override
                public boolean truncated() {
                    return cut;
                }

                @Override
                public void close() {
                }
            };
        }

        @Override
        public void init(final PluginContext ctx) {
        }

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public HealthStatus health() {
            return HealthStatus.up();
        }
    }
}
