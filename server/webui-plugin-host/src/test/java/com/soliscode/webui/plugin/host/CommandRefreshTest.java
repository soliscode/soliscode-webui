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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A command's {@code refreshes} on the host (#316, command-router.md §Refresh on success):
 * {@link DefaultPluginHost#invalidateTable} re-reads every scope a source holds for a table, and only
 * that table's, through the same debounced path as a source's own {@code invalidate}, taking no monitor.
 *
 * <p>Driven through the real host and the real demand path, with the same watching fixture as
 * {@link ScopeInvalidationTest}: no cadence, so every read after a scope's first is one this test caused.
 */
@Timeout(60)
final class CommandRefreshTest {

    private static final String FILES = "files";
    private static final String OTHER = "other";
    private static final String PUSHED = "pushed";
    private static final String SOURCE = "fs";
    private static final long AWAIT_NANOS = 10_000_000_000L;

    private final InProcTransport transport = new InProcTransport();
    private DefaultPluginHost host;
    private DemandPublisher demand;

    @AfterEach
    void tearDown() {
        // The order ScopeInvalidationTest settled on: stop producing releases, close what runs them,
        // only then clear what records them.
        if (demand != null) {
            demand.close();
        }
        if (host != null) {
            host.close();
        }
        transport.close();
        WatchingPullPlugin.reset();
    }

    private static PluginDescriptor descriptor() {
        return new PluginDescriptor(WatchingPullPlugin.PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 5, 0),
                Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("dir"), Set.of());
    }

    private static TableSpec table(final String id, final TableSpec.Feed feed) {
        return new TableSpec(id, List.of("dir"), TableSpec.of(id, List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")), feed);
    }

    private static List<TableSpec> tables() {
        return List.of(table(FILES, TableSpec.Feed.polled(Duration.ZERO)),
                table(OTHER, TableSpec.Feed.polled(Duration.ZERO)), table(PUSHED, TableSpec.Feed.pushed()));
    }

    private void start() {
        host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor(), WatchingPullPlugin.class))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults(),
                Duration.ofMillis(20));
        host.startSource(new SourceDefinition(SOURCE, WatchingPullPlugin.PLUGIN_ID, Map.of(), tables()));
        demand = transport.demandPublisher("ui-1");
    }

    private static TableScope scope(final String tableId, final String dir) {
        return new TableScope(tableId, FieldMap.builder().put("dir", dir).build());
    }

    /** Poll until {@code dir} has been read at least {@code times} (absolute), or give up. */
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

    /** Spin for {@code millis}: where the wait itself is the condition under test. */
    private static void settleFor(final long millis) {
        final long until = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }

    private static int reads(final String dir) {
        return WatchingPullPlugin.READS.getOrDefault(dir, 0);
    }

    @Test
    void everyHeldScopeOfTheTableIsReReadAndNoOtherTablesScope() {
        start();
        // Two scopes of the named table, and one of another table the same source serves: a whole-table
        // refresh must reach both of the first and leave the third alone.
        demand.demandScopes(Set.of(scope(FILES, "a"), scope(FILES, "b"), scope(OTHER, "c")));
        assertTrue(awaitReads("a", 1) && awaitReads("b", 1) && awaitReads("c", 1), "all three scopes opened");
        final int a = reads("a");
        final int b = reads("b");
        final int c = reads("c");

        assertEquals(2, host.invalidateTable(SOURCE, FILES), "both held scopes of the table accepted");

        assertTrue(awaitReads("a", a + 1) && awaitReads("b", b + 1), "both scopes were re-read");
        settleFor(400);
        assertEquals(c, reads("c"), "another table's scope is not re-read");
        assertEquals(2, host.commandRefreshesAccepted());
        assertEquals(0, host.invalidationsAccepted(), "a command refresh is not a source-signalled one");
    }

    @Test
    void anUnknownSourceAPushTableAndATableWithNothingOpenAreNoOps() {
        start();
        demand.demandScopes(Set.of(scope(FILES, "a")));
        assertTrue(awaitReads("a", 1), "the scope opened");

        assertEquals(0, host.invalidateTable("nope", FILES), "an unknown source");
        assertEquals(0, host.invalidateTable(SOURCE, PUSHED), "a push table has nothing to re-read");
        assertEquals(0, host.invalidateTable(SOURCE, OTHER), "a table with no held scope");
        assertEquals(0, host.invalidateTable(SOURCE, "unserved"), "a table the source does not serve");
        assertEquals(0, host.commandRefreshesAccepted());
    }

    @Test
    void aBurstOfCommandsIsDebouncedToTheFloor() {
        start();
        host.setInvalidationFloor(Duration.ofMillis(500));
        demand.demandScopes(Set.of(scope(FILES, "a")));
        assertTrue(awaitReads("a", 1), "the scope opened");
        final int afterOpen = reads("a");

        for (int i = 1; i <= 5; i++) {
            WatchingPullPlugin.REPORTED.set(i);
            host.invalidateTable(SOURCE, FILES);
        }

        assertTrue(awaitReads("a", afterOpen + 2), "leading edge, then one trailing read");
        settleFor(400);
        assertEquals(afterOpen + 2, reads("a"), "five refreshes inside one floor are two reads");
        assertEquals(5, WatchingPullPlugin.LAST_SEEN.get(), "the trailing read sees the last command's effect");
    }

    /**
     * {@code invalidateTable} takes no runtime monitor (command-router.md §Refresh on success, "Threads and
     * locks"). The caller is a plugin's reply thread, which the host may be draining while a reconcile
     * holds this monitor across a plugin call, so a monitor here is a deadlock waiting for its schedule.
     */
    @Test
    void itReturnsWhileAnotherThreadHoldsTheRuntimesMonitor() throws Exception {
        final VirtualThreadScheduler scheduler = new VirtualThreadScheduler();
        final SourceRuntime runtime = SourceRuntime.create(transport,
                new SourceDefinition(SOURCE, WatchingPullPlugin.PLUGIN_ID, Map.of(), tables()),
                false, Clock.systemUTC(), scheduler);
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        Thread holder = null;
        try {
            final WatchingPullPlugin plugin = new WatchingPullPlugin();
            plugin.init(new SimplePluginContext(SOURCE, Map.of(), scheduler));
            runtime.start();
            runtime.onActivate(plugin);
            runtime.demandScopes(Set.of(scope(FILES, "a")));
            assertTrue(awaitReads("a", 1), "the scope opened");
            // Only now: start, activate and demand take this monitor themselves, so a holder taken any
            // earlier makes the setup wait for it and the refresh below never contends.
            holder = Thread.ofPlatform().start(() -> {
                synchronized (runtime.monitor) {
                    held.countDown();
                    try {
                        release.await(30, TimeUnit.SECONDS);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            assertTrue(held.await(5, TimeUnit.SECONDS), "the holder took the monitor");

            final CompletableFuture<Integer> refreshed =
                    CompletableFuture.supplyAsync(() -> runtime.invalidateTable(FILES, Duration.ZERO));

            assertEquals(1, refreshed.get(5, TimeUnit.SECONDS), "returned, and accepted, with the monitor held");
        } finally {
            release.countDown();
            if (holder != null) {
                holder.join();
            }
            runtime.close();
            scheduler.close();
        }
    }
}
