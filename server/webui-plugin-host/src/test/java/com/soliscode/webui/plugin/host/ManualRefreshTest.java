package com.soliscode.webui.plugin.host;

import java.time.Clock;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The manual re-read of one scope (ADR-0035 slice 4d): "refresh now" means a read that STARTED after
 * the ask, and at most one read runs per scope with at most one queued.
 *
 * <p>The queue is the whole design here. Joining a read already running would answer from one that
 * may have reached the source before the ask — a control that lies about what it did — while letting
 * every ask start its own would multiply source hits for the two panels sharing a directory.
 */
final class ManualRefreshTest {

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

    private BlockingPlugin start(final Duration cadence) {
        final BlockingPlugin plugin = new BlockingPlugin();
        final TableSpec pulled = new TableSpec("files", List.of("dir"),
                TableSpec.of("files", List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")), TableSpec.Feed.polled(cadence));
        runtime = SourceRuntime.create(transport,
                new SourceDefinition("fs", BlockingPlugin.PLUGIN_ID, Map.of(), List.of(pulled)),
                false, Clock.systemUTC(), scheduler);
        runtime.start();
        runtime.onActivate(plugin);
        return plugin;
    }

    @Test
    void aRefreshAnswersWhenItsOwnReadHasBeenApplied() throws Exception {
        final BlockingPlugin plugin = start(Duration.ZERO);
        runtime.demandScopes(Set.of(HOME));
        assertTrue(plugin.awaitCalls(1), "the opening read never happened");
        plugin.releaseAll();

        final CompletionStage<RefreshOutcome> asked = runtime.refresh(HOME).orElseThrow();

        assertEquals(RefreshOutcome.APPLIED, asked.toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(2, plugin.calls.get(), "a manual refresh is a READ, not a reuse of the last one");
    }

    @Test
    void anAskDuringAReadDoesNotJoinIt() throws Exception {
        final BlockingPlugin plugin = start(Duration.ZERO);
        plugin.blockNextRead();
        runtime.demandScopes(Set.of(HOME));
        assertTrue(plugin.awaitCalls(1), "the opening read never started");

        // The opening read is INSIDE the source, holding data it fetched before this ask exists.
        final CompletionStage<RefreshOutcome> asked = runtime.refresh(HOME).orElseThrow();
        assertTrue(!asked.toCompletableFuture().isDone(), "an ask must not be answered by a read that predates it");

        plugin.releaseAll();
        assertEquals(RefreshOutcome.APPLIED, asked.toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(2, plugin.calls.get(), "the ask must have started a read of its own");
    }

    @Test
    void twoAsksDuringOneReadShareTheSingleQueuedRead() throws Exception {
        final BlockingPlugin plugin = start(Duration.ZERO);
        plugin.blockNextRead();
        runtime.demandScopes(Set.of(HOME));
        assertTrue(plugin.awaitCalls(1), "the opening read never started");

        // Two panels on one directory, or one held-down button: both wait, neither costs its own read.
        final CompletionStage<RefreshOutcome> first = runtime.refresh(HOME).orElseThrow();
        final CompletionStage<RefreshOutcome> second = runtime.refresh(HOME).orElseThrow();
        assertSame(first, second, "asks that arrive while a read is running share the queued one");

        plugin.releaseAll();
        assertEquals(RefreshOutcome.APPLIED, first.toCompletableFuture().get(5, TimeUnit.SECONDS));
        // One opening read + ONE queued read for both asks.
        assertEquals(2, plugin.calls.get(), "two asks must not cost two source reads");
    }

    @Test
    void anAskDuringAnotherASKSReadDoesNotJoinItEither() throws Exception {
        final BlockingPlugin plugin = start(Duration.ZERO);
        runtime.demandScopes(Set.of(HOME));
        assertTrue(plugin.awaitCalls(1), "the opening read never happened");
        plugin.releaseAll();
        plugin.blockNextRead();

        final CompletionStage<RefreshOutcome> first = runtime.refresh(HOME).orElseThrow();
        assertTrue(plugin.awaitCalls(2), "the first ask never reached the source");
        // The second ask arrives while the FIRST ASK's read is inside the source. It cannot be
        // answered from that read either: it started before this ask, so its data predates it. The
        // rule is about when a read STARTED, not about who asked for it.
        final CompletionStage<RefreshOutcome> second = runtime.refresh(HOME).orElseThrow();
        assertTrue(first != second, "an ask must not be answered by a read that predates it");

        plugin.releaseAll();
        assertEquals(RefreshOutcome.APPLIED, first.toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(RefreshOutcome.APPLIED, second.toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(3, plugin.calls.get(), "the second ask must have started a read of its own");
    }

    @Test
    void aSourceThatFAILSStillAnswers() throws Exception {
        final BlockingPlugin plugin = start(Duration.ZERO);
        runtime.demandScopes(Set.of(HOME));
        assertTrue(plugin.awaitCalls(1), "the opening read never happened");
        plugin.releaseAll();
        plugin.fail.set(true);

        // The previous rows stay (§4) — and the asker is TOLD, rather than left holding a control
        // that never resolves.
        assertEquals(RefreshOutcome.SOURCE_FAILED,
                runtime.refresh(HOME).orElseThrow().toCompletableFuture().get(5, TimeUnit.SECONDS));
    }

    @Test
    void releasingTheScopeAnswersWhoeverIsWaiting() throws Exception {
        final BlockingPlugin plugin = start(Duration.ZERO);
        plugin.blockNextRead();
        runtime.demandScopes(Set.of(HOME));
        assertTrue(plugin.awaitCalls(1), "the opening read never started");
        final CompletionStage<RefreshOutcome> waiting = runtime.refresh(HOME).orElseThrow();

        runtime.demandScopes(Set.of());

        // The queued read will never run, so its waiter gets a terminal answer rather than silence.
        assertEquals(RefreshOutcome.CANCELLED, waiting.toCompletableFuture().get(5, TimeUnit.SECONDS));
        plugin.releaseAll();
    }

    @Test
    void aScopeNobodyMaterialisesCannotBeRefreshed() {
        start(Duration.ZERO);
        assertTrue(runtime.refresh(HOME).isEmpty(), "nothing is materialised yet");
        assertTrue(runtime.refresh(new TableScope("other", FieldMap.empty())).isEmpty(),
                "a table this source does not serve");
    }

    /** A pull plugin whose reads can be held open, and can be made to fail. */
    public static final class BlockingPlugin implements DataSourcePlugin {

        static final String PLUGIN_ID = "test.manual-refresh";

        final AtomicInteger calls = new AtomicInteger();
        final java.util.concurrent.atomic.AtomicBoolean fail =
                new java.util.concurrent.atomic.AtomicBoolean();
        private volatile CountDownLatch gate;

        public BlockingPlugin() {
        }

        /** Hold the NEXT read open until {@link #releaseAll()}. */
        void blockNextRead() {
            gate = new CountDownLatch(1);
        }

        void releaseAll() {
            final CountDownLatch open = gate;
            gate = null;
            if (open != null) {
                open.countDown();
            }
        }

        boolean awaitCalls(final int n) {
            final long deadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < deadline) {
                if (calls.get() >= n) {
                    return true;
                }
                LockSupport.parkNanos(2_000_000L);
            }
            return false;
        }

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0),
                    Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("dir"), Set.of());
        }

        @Override
        public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
            calls.incrementAndGet();
            final CountDownLatch held = gate;
            if (held != null) {
                try {
                    held.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (fail.get()) {
                throw new IllegalStateException("the source is down");
            }
            final Iterator<Map.Entry<RecordKey, FieldMap>> rows = List.of(Map.entry(RecordKey.of("a"),
                    FieldMap.builder().put("dir", "/home").build())).iterator();
            return new SnapshotResult() {
                @Override
                public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                    return rows;
                }

                @Override
                public boolean truncated() {
                    return false;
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
