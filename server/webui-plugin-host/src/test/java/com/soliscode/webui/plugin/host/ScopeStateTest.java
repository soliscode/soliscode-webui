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

        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean truncate = new AtomicBoolean();
        final AtomicBoolean blockFirst = new AtomicBoolean();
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
            entered.countDown();
            if (blockFirst.get() && held.compareAndSet(false, true)) {
                try {
                    // Only the FIRST read blocks, and only until the test lets it go — a seam kept
                    // for a test that needs a materialisation to still be running.
                    release.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            final String dir = request.params().has("dir") ? request.params().getString("dir") : "";
            final Iterator<Map.Entry<RecordKey, FieldMap>> rows = List.of(Map.entry(RecordKey.of(dir),
                    FieldMap.builder().put("dir", dir).build())).iterator();
            final boolean cut = truncate.get();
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
