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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.SubscriptionRequest;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;
import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;
import com.soliscode.webui.plugin.host.supervise.RestartPolicy;
import com.soliscode.webui.plugin.host.supervise.SupervisionConfig;
import com.soliscode.webui.transport.inproc.InProcTransport;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.TableScope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Params reach a plugin (ADR-0035 §3) — the claim slice 1 could not make.
 *
 * <p>Slice 1 added `SubscriptionRequest`, the widened `subscribe`, the metadata declaration and the
 * host refusals, and nothing ever constructed one: demand was a `Set&lt;String&gt;` of table ids with
 * nowhere to put a scope, so `SourceRuntime` called the unscoped overload and no plugin in any
 * deployment received a param. That gap was invisible from every altitude except this one.
 *
 * <p><strong>Demand is declared on the BUS, not through the handle seam.</strong> That is the path
 * production takes — publisher → view → router → runtime — and it is the path this slice changed; the
 * explicit {@code SourceHandle.demand} seam is stomped by the router's next poll, so a test using it
 * would be asserting against state the real system is about to overwrite.
 */
final class ScopedDemandTest {

    private static final String TABLE = "files";
    /** A table that genuinely declares NO params — the unscoped claims are about this one. */
    private static final String PLAIN = "plain";
    /** A table whose param id ("directory") differs from the column rows carry it in ("dir"). */
    private static final String RENAMED = "renamed";
    private static final long AWAIT_SECONDS = 5;
    /** Long enough that a wrong reopen would have happened, short enough not to pad the suite. */
    private static final long SETTLE_MILLIS = 250;

    private final InProcTransport transport = new InProcTransport();
    private DefaultPluginHost host;
    private DemandPublisher demand;

    @AfterEach
    void tearDown() {
        if (demand != null) {
            demand.close();
        }
        if (host != null) {
            host.close();
        }
        transport.close();
        RecordingScopedPlugin.SUBSCRIBED.clear();
        RecordingScopedPlugin.CLOSED.clear();
        RecordingScopedPlugin.omitParamColumn = false;
        RecordingScopedPlugin.answerWith = null;
        PullTestPlugin.SNAPSHOTTED.clear();
        PullTestPlugin.failing = false;
    }

    /** A host serving one scoped table and one unscoped one, with a UI server ready to declare demand. */
    private DemandPublisher start() {
        final PluginDescriptor descriptor = new PluginDescriptor(RecordingScopedPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 1, 0), Set.of(Capability.SUBSCRIBE), Set.of(), null,
                Set.of("dir", "directory"), Set.of());
        host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, RecordingScopedPlugin.class))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults(),
                Duration.ofMillis(20));
        final TableSpec scoped = new TableSpec(TABLE, List.of("dir"),
                TableSpec.of(TABLE, List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")));
        final TableSpec renamed = new TableSpec(RENAMED, List.of("dir"),
                TableSpec.of(RENAMED, List.of("dir")).schema(), Map.of(),
                List.of(new TableSpec.Param("directory", "dir", TableSpec.Provenance.CLIENT)));
        host.startSource(new SourceDefinition("fs", RecordingScopedPlugin.PLUGIN_ID, Map.of(),
                List.of(scoped, renamed, TableSpec.of(PLAIN, List.of("dir")))));
        demand = transport.demandPublisher("ui-1");
        return demand;
    }

    private static TableScope scope(final String dir) {
        return new TableScope(TABLE, FieldMap.builder().put("dir", dir).build());
    }

    /** The `dir` of the next subscribe the plugin receives, or null if none arrives. */
    private static String awaitSubscribe() throws InterruptedException {
        return RecordingScopedPlugin.SUBSCRIBED.poll(AWAIT_SECONDS, TimeUnit.SECONDS);
    }

    /** Assert that NO further subscribe arrives — a bounded wait, so a wrong reopen has time to happen. */
    private static void assertNoFurtherSubscribe(final String why) throws InterruptedException {
        assertNull(RecordingScopedPlugin.SUBSCRIBED.poll(SETTLE_MILLIS, TimeUnit.MILLISECONDS), why);
    }

    /** Poll until the table holds {@code expected} rows, or give up — a presence assertion. */
    private int awaitRowCount(final String tableId, final int expected) throws Exception {
        final long deadline = System.nanoTime() + AWAIT_SECONDS * 1_000_000_000L;
        int seen = 0;
        while (System.nanoTime() < deadline) {
            seen = rowsOf(tableId).size();
            if (seen == expected) {
                return seen;
            }
            Thread.onSpinWait();
        }
        return seen;
    }

    /**
     * Assert the row count stays at {@code expected} for several cadence periods.
     *
     * <p>Every sample must match, not merely one of them — the difference between "these rows exist"
     * and "these rows keep existing", which is what a flicker hides.
     */
    private void assertRowCountHolds(final String tableId, final int expected) throws Exception {
        final long deadline = System.nanoTime() + 600_000_000L;   // ~12 cadence periods at 50ms
        while (System.nanoTime() < deadline) {
            final List<TableRecord> rows = rowsOf(tableId);
            assertEquals(expected, rows.size(), "the row set must HOLD, not merely occur: " + rows);
        }
    }

    private List<TableRecord> rowsOf(final String tableId) throws Exception {
        return transport.requestSnapshot("default", tableId, new SnapshotRequest())
                .toCompletableFuture().get().rows();
    }

    /** The whole point of the slice: a demanded scope's params arrive at the plugin's subscribe. */
    @Test
    void aDemandedScopesParamsReachThePlugin() throws Exception {
        start().demandScopes(Set.of(scope("/home")));

        assertEquals("/home", awaitSubscribe(),
                "the scoped subscribe should have been called with the demanded params");
    }

    /**
     * Two scopes of one table are live AT ONCE — the case a per-table stream cannot represent, and the
     * reason the open map is keyed by scope rather than by table id.
     */
    @Test
    void twoScopesOfOneTableAreOpenSimultaneously() throws Exception {
        start().demandScopes(Set.of(scope("/home"), scope("/etc")));

        final List<String> both = List.of(awaitSubscribe(), awaitSubscribe());
        assertEquals(Set.of("/home", "/etc"), Set.copyOf(both),
                "both scopes should be subscribed, not one replacing the other: " + both);
    }

    /**
     * A table declaring no params still takes the old path exactly: one stream, empty params.
     *
     * <p>This asserts about {@link #PLAIN}, which really declares none. An earlier version said "a
     * table declaring no params" while pointing at the fixture that declares `dir`, so it passed by
     * pinning as correct the very fabrication the next test forbids.
     */
    @Test
    void anUnscopedDemandOnAnUnscopedTableSubscribesOnceWithNoParams() throws Exception {
        start().demand(Set.of(PLAIN));

        assertEquals("", awaitSubscribe(), "empty params, as before ADR-0035");
        assertNoFurtherSubscribe("one stream for the unscoped table");
    }

    /**
     * Bare-table demand for a PARAMETERISED table does not invent an empty scope.
     *
     * <p>"All files" is not a thing anyone asked for, and a source handed no directory has nothing to
     * enumerate (§1). Fabricating a scope here would be the same sin as a transport approximating one.
     */
    @Test
    void bareDemandForAParameterisedTableIsNotFabricatedIntoAnEmptyScope() throws Exception {
        start().demand(Set.of(TABLE, PLAIN));

        assertEquals("", awaitSubscribe(), "only the unscoped table is subscribed");
        assertNoFurtherSubscribe("the parameterised table must not be demanded whole");
    }

    /** Re-declaring the same scope is idempotent — demand is a full-set replace, not an increment. */
    @Test
    void redeclaringTheSameScopeDoesNotReopenIt() throws Exception {
        final DemandPublisher publisher = start();
        publisher.demandScopes(Set.of(scope("/home")));
        assertEquals("/home", awaitSubscribe());

        publisher.demandScopes(Set.of(scope("/home")));
        assertNoFurtherSubscribe("an already-open scope should not be reopened");
    }

    /**
     * A snapshot is served for the scope that ASKED, not for whatever the table happens to hold.
     *
     * <p>All scopes share one last-value cache, and the provider used to serve `cache.rows(tableId)`
     * unconditionally — so a subscriber to `/home` would be handed `/etc`'s rows simply because
     * someone else had opened that directory.
     */
    @Test
    void aSnapshotIsFilteredToTheRequestingScope() throws Exception {
        start().demandScopes(Set.of(scope("/home"), scope("/etc")));
        awaitSubscribe();
        awaitSubscribe();

        assertEquals(2, rowsOf(TABLE).size(), "both scopes' rows are resident in the shared cache");

        final List<TableRecord> home = transport.requestSnapshot("default", TABLE,
                new SnapshotRequest(0L, FieldMap.builder().put("dir", "/home").build()))
                .toCompletableFuture().get().rows();
        assertEquals(1, home.size(), "only /home's row belongs to /home's scope");
        assertEquals("/home", home.get(0).fields().getString("dir"));
    }

    /**
     * Releasing a scope EVICTS its rows, so they do not outlive the demand that created them.
     *
     * <p>Without this a table's memory bound becomes a navigation-history bound, and the next
     * subscriber to any scope is served rows from directories nobody is looking at. A release is not a
     * deletion — nothing is published — because the source never said those rows ceased to exist.
     */
    @Test
    void releasingAScopeEvictsItsRowsFromTheSharedCache() throws Exception {
        final DemandPublisher publisher = start();
        publisher.demandScopes(Set.of(scope("/home"), scope("/etc")));
        awaitSubscribe();
        awaitSubscribe();

        publisher.demandScopes(Set.of(scope("/home")));
        assertNotNull(RecordingScopedPlugin.CLOSED.poll(AWAIT_SECONDS, TimeUnit.SECONDS),
                "the released scope's subscription should close");

        final List<TableRecord> remaining = rowsOf(TABLE);
        assertEquals(1, remaining.size(), "the released scope's rows should be gone: " + remaining);
        assertEquals("/home", remaining.get(0).fields().getString("dir"));
    }

    /** An unscoped release evicts nothing — "the whole table" is not a scope that can be released. */
    @Test
    void anUnscopedReleaseEvictsNothing() throws Exception {
        final DemandPublisher publisher = start();
        publisher.demand(Set.of(PLAIN));
        assertEquals("", awaitSubscribe());

        publisher.demand(Set.of());
        assertNotNull(RecordingScopedPlugin.CLOSED.poll(AWAIT_SECONDS, TimeUnit.SECONDS));
        assertEquals(1, rowsOf(PLAIN).size(), "an unscoped release must not clear the table");
    }

    /**
     * Releasing a scope and demanding it again REOPENS it, so the source re-materialises.
     *
     * <p>The cached rows go by design — that is what a release means — so correctness rests on the
     * re-subscribe happening at all. Without it a scope could be released and re-demanded into
     * permanent emptiness, which is the shape a concurrent release/re-demand would take.
     */
    @Test
    void reDemandingAReleasedScopeReopensIt() throws Exception {
        final DemandPublisher publisher = start();
        publisher.demandScopes(Set.of(scope("/home")));
        assertEquals("/home", awaitSubscribe());

        publisher.demandScopes(Set.of());
        assertNotNull(RecordingScopedPlugin.CLOSED.poll(AWAIT_SECONDS, TimeUnit.SECONDS));

        publisher.demandScopes(Set.of(scope("/home")));
        assertEquals("/home", awaitSubscribe(), "the scope should be subscribed again, not left closed");
        assertEquals(1, rowsOf(TABLE).size(), "and the source re-materialised it");
    }

    /**
     * A row that omits a declared param column is DROPPED at ingest, not admitted.
     *
     * <p>Such a row belongs to no scope: it would never be evicted when its scope was released, and
     * would sit in whole-table snapshots attributable to nobody — a leak outliving every subscription
     * that could explain it. §3 requires the param to be a column; this enforces that rather than
     * assuming it.
     */
    @Test
    void aRowMissingItsParamColumnIsNotAdmitted() throws Exception {
        RecordingScopedPlugin.omitParamColumn = true;
        start().demandScopes(Set.of(scope("/home")));
        assertEquals("/home", awaitSubscribe());

        assertTrue(rowsOf(TABLE).isEmpty(),
                "an unattributable row must not enter the cache: " + rowsOf(TABLE));
    }

    /**
     * A param whose ID differs from its COLUMN works — the value travels by id, the row is matched by
     * column.
     *
     * <p>Metadata has always allowed `{"id": "directory", "column": "dir"}` and publish accepts it.
     * `TableSpec.Param` carried only the id, so the adapter asked every row for a field called
     * `directory`, found none, and dropped the lot: a table that published cleanly served nothing at
     * all. A naming convenience became total data loss, and no test looked because every fixture had
     * used the same word for both.
     */
    @Test
    void aParamWhoseIdDiffersFromItsColumnStillMatchesRows() throws Exception {
        final DemandPublisher publisher = start();
        publisher.demandScopes(Set.of(new TableScope(RENAMED,
                FieldMap.builder().put("directory", "/home").build())));

        // The plugin is handed the param by ID...
        assertEquals("/home", awaitSubscribe(), "the source is told the value under the param's id");
        // ...and the row it emits, carrying `dir`, survives attribution and is snapshot-visible.
        assertEquals(1, rowsOf(RENAMED).size(),
                "a row carrying the param's COLUMN must not be dropped as unattributable");
    }

    /** ...and releasing that scope evicts by column too, rather than matching nothing and keeping it. */
    @Test
    void releasingARenamedParamScopeEvictsByColumn() throws Exception {
        final DemandPublisher publisher = start();
        final TableScope home = new TableScope(RENAMED,
                FieldMap.builder().put("directory", "/home").build());
        publisher.demandScopes(Set.of(home));
        assertEquals("/home", awaitSubscribe());
        assertEquals(1, rowsOf(RENAMED).size());

        publisher.demandScopes(Set.of());
        assertNotNull(RecordingScopedPlugin.CLOSED.poll(AWAIT_SECONDS, TimeUnit.SECONDS));
        assertTrue(rowsOf(RENAMED).isEmpty(), "the released scope's rows should be evicted by column");
    }

    /**
     * A source that answers with the WRONG scope has its rows refused.
     *
     * <p>The contamination is the point: a row for `/etc` arriving on the `/home` stream lands in the
     * table's SHARED cache, where it is indistinguishable from a row the `/etc` subscriber
     * legitimately demanded. The view-side predicate hides it from the subscription that caused it
     * and does nothing at all for the one that then reads it as its own data — so it is refused where
     * the scope that was asked for is still known.
     */
    @Test
    void aRowFromAScopeTheStreamDidNotAskForIsRefused() throws Exception {
        RecordingScopedPlugin.answerWith = "/etc";
        start().demandScopes(Set.of(scope("/home")));
        assertEquals("/home", awaitSubscribe());

        assertTrue(rowsOf(TABLE).isEmpty(),
                "a row for another scope must not reach the shared cache: " + rowsOf(TABLE));
    }

    /** A plugin that records the params of every scoped subscribe, and emits one row per scope. */
    public static final class RecordingScopedPlugin implements DataSourcePlugin {

        public static final String PLUGIN_ID = "test.scoped-recording";
        static final LinkedBlockingQueue<String> SUBSCRIBED = new LinkedBlockingQueue<>();
        static final LinkedBlockingQueue<String> CLOSED = new LinkedBlockingQueue<>();
        /** When set, the plugin emits a row WITHOUT its param column — a broken plugin. */
        static volatile boolean omitParamColumn;
        /** When set, the plugin answers every scope with THIS one — a source ignoring its params. */
        static volatile String answerWith;

        public RecordingScopedPlugin() {
        }

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0),
                    Set.of(Capability.SUBSCRIBE), Set.of(), null, Set.of("dir", "directory"), Set.of());
        }

        @Override
        public Subscription subscribe(final TableSpec table, final SubscriptionRequest request,
                final SubscriptionListener listener) {
            final String dir = request.params().has("dir") ? request.params().getString("dir")
                    : request.params().has("directory") ? request.params().getString("directory") : "";
            // One row per scope, carrying its param column — which is what makes the row's scope
            // derivable later, and why §3 requires every param to be a column.
            listener.onRecord(RecordKey.of(table.tableId() + ":" + dir),
                    omitParamColumn ? FieldMap.builder().put("name", "orphan").build()
                            : FieldMap.builder().put("dir", answerWith == null ? dir : answerWith).build());
            // Every fixture table above carries its param in `dir`, whatever the param is CALLED.
            SUBSCRIBED.add(dir);
            return () -> CLOSED.add(dir);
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

    /** A host serving one pull table, refreshed on {@code cadence}. */
    private SourceHandle startPullHost(final Duration cadence) {
        final PluginDescriptor descriptor = new PluginDescriptor(PullTestPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 1, 0),
                Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("dir"), Set.of());
        host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, PullTestPlugin.class))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults(),
                Duration.ofMillis(20));
        final TableSpec pulled = new TableSpec("files", List.of("dir"),
                TableSpec.of("files", List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")), TableSpec.Feed.polled(cadence));
        return host.startSource(
                new SourceDefinition("fs", PullTestPlugin.PLUGIN_ID, Map.of(), List.of(pulled)));
    }

    /**
     * A PULL table is driven by the framework (ADR-0035 §4): the plugin answers `snapshot` and holds
     * nothing.
     *
     * <p>The claim being tested is that a client cannot tell a pull source from a push one — so this
     * asserts through the SAME snapshot path a pushed table is read through, not through the driver's
     * internals. If the plugin's rows reach the shared store, the diff, the bridge and the scoping all
     * did their job.
     */
    @Test
    void aPullTableIsMaterialisedByTheFramework() throws Exception {
        final PluginDescriptor descriptor = new PluginDescriptor(PullTestPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 1, 0),
                Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("dir"), Set.of());
        host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, PullTestPlugin.class))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults(),
                Duration.ofMillis(20));
        final TableSpec pulled = new TableSpec("files", List.of("dir"),
                TableSpec.of("files", List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")), TableSpec.Feed.polled(Duration.ofMillis(50)));
        final SourceHandle handle = host.startSource(
                new SourceDefinition("fs", PullTestPlugin.PLUGIN_ID, Map.of(), List.of(pulled)));

        handle.demandScopes(Set.of(new TableScope("files",
                FieldMap.builder().put("dir", "/home").build())));

        // The plugin was ASKED — the param reached the pull path, not just the subscribe one.
        assertEquals("/home", PullTestPlugin.SNAPSHOTTED.poll(AWAIT_SECONDS, TimeUnit.SECONDS),
                "the framework must materialise a pull table with the demanded scope");
        // ...and its rows arrived through the ordinary path, indistinguishable from a pushed table's.
        //
        // POLLED, because this is a PRESENCE assertion: the plugin being called and its rows reaching
        // the store are two events, and asserting immediately after the first checks the store before
        // the diff has run. (The inverse of the absence rule — there, first-sight polling is what
        // hides a failure; here it is what makes a real success observable.)
        assertEquals(1, awaitRowCount("files", 1), "the diff should have emitted the materialised row");
    }

    /**
     * A refresh of ONE scope must not delete another scope's rows.
     *
     * <p>The trap at the centre of the pull driver: every scope of a table shares one store, so
     * diffing a freshly materialised scope against the WHOLE table sees every other scope's rows as
     * "held but not returned" — and deletes them. On the next tick the other scope's own refresh
     * re-inserts them, so the table flickers rather than breaking, which is the hardest kind of wrong
     * to notice.
     *
     * <p>Two scopes, always. With one, diffing against the scope and against the whole table are the
     * same operation and the bug is invisible — this test was written after a mutation to exactly
     * that line passed unnoticed.
     */
    @Test
    void refreshingOneScopeDoesNotDeleteAnother() throws Exception {
        final PluginDescriptor descriptor = new PluginDescriptor(PullTestPlugin.PLUGIN_ID,
                Version.of(1, 0, 0), Version.of(0, 1, 0),
                Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("dir"), Set.of());
        host = new DefaultPluginHost(
                PluginRegistry.of(List.of(new DiscoveredPlugin(descriptor, PullTestPlugin.class))),
                transport, Clock.systemUTC(), RestartPolicy::defaults, SupervisionConfig.defaults(),
                Duration.ofMillis(20));
        final TableSpec pulled = new TableSpec("files", List.of("dir"),
                TableSpec.of("files", List.of("dir")).schema(), Map.of(),
                List.of(TableSpec.Param.of("dir")), TableSpec.Feed.polled(Duration.ofMillis(50)));
        final SourceHandle handle = host.startSource(
                new SourceDefinition("fs", PullTestPlugin.PLUGIN_ID, Map.of(), List.of(pulled)));

        handle.demandScopes(Set.of(
                new TableScope("files", FieldMap.builder().put("dir", "/home").build()),
                new TableScope("files", FieldMap.builder().put("dir", "/etc").build())));

        assertEquals(2, awaitRowCount("files", 2), "both scopes' rows should appear");
        // Then HOLD, across several cadence periods. Polling until the count is 2 is not enough: a
        // whole-table diff makes the rows FLICKER rather than vanish — /home's refresh deletes /etc's
        // row and /etc's next refresh re-inserts it — so a poll finds a moment when both exist and
        // reports a pass. The property is that both rows are ALWAYS there, and a property that must
        // hold needs a window rather than a sample. (Verified: with the diff widened to the whole
        // table, the poll-only version passed and this does not.)
        assertRowCountHolds("files", 2);
    }

    /**
     * A failed refresh leaves the previous rows in place.
     *
     * <p>§4 keeps `STALE` for a refresh that FAILED precisely because the data on screen is then of
     * unknown age — which only means anything if the data is still THERE. Emitting deletes because a
     * source threw would turn a transient error into data loss, and the panel would empty on the one
     * tick a filesystem was busy.
     */
    @Test
    void aFailedRefreshKeepsTheRowsItAlreadyHas() throws Exception {
        final SourceHandle handle = startPullHost(Duration.ofMillis(50));
        handle.demandScopes(Set.of(new TableScope("files",
                FieldMap.builder().put("dir", "/home").build())));
        assertEquals(1, awaitRowCount("files", 1), "the first materialisation landed");

        // Every subsequent snapshot throws. The rows must simply stay.
        PullTestPlugin.failing = true;
        assertRowCountHolds("files", 1);
    }

    /**
     * Closing the host CANCELS a pull table's scheduled refresh.
     *
     * <p>A subscription belongs to the plugin instance and its `stop()` closes it. A scheduled refresh
     * is the HOST's: the plugin holds nothing and cannot cancel a timer it never knew about, so a
     * teardown that only fenced would leave it calling `snapshot` forever — and every restart would
     * add another. Fencing stops the rows; only cancelling stops the work.
     */
    @Test
    void closingTheHostCancelsAPullTablesRefresh() throws Exception {
        final SourceHandle handle = startPullHost(Duration.ofMillis(50));
        handle.demandScopes(Set.of(new TableScope("files",
                FieldMap.builder().put("dir", "/home").build())));
        assertNotNull(PullTestPlugin.SNAPSHOTTED.poll(AWAIT_SECONDS, TimeUnit.SECONDS),
                "the refresh should have started");

        host.close();
        host = null;   // tearDown must not close it twice
        PullTestPlugin.SNAPSHOTTED.clear();

        // Several cadence periods with no further call: the timer is gone, not merely muted.
        assertNull(PullTestPlugin.SNAPSHOTTED.poll(500, TimeUnit.MILLISECONDS),
                "a cancelled refresh must stop calling the plugin");
    }

    /** A pull plugin: it answers one whole scope and keeps nothing, which is the entire contract. */
    public static final class PullTestPlugin implements com.soliscode.webui.datasource.spi.DataSourcePlugin {

        public static final String PLUGIN_ID = "test.pull";
        static final LinkedBlockingQueue<String> SNAPSHOTTED = new LinkedBlockingQueue<>();
        /** When set, every snapshot throws — a source having a bad moment. */
        static volatile boolean failing;

        public PullTestPlugin() {
        }

        @Override
        public PluginDescriptor descriptor() {
            return new PluginDescriptor(PLUGIN_ID, Version.of(1, 0, 0), Version.of(0, 1, 0),
                    Set.of(Capability.SNAPSHOT), Set.of(), null, Set.of("dir"), Set.of());
        }

        @Override
        public com.soliscode.webui.datasource.spi.SnapshotResult snapshot(final TableSpec table,
                final com.soliscode.webui.datasource.spi.SnapshotRequest request) {
            final String dir = request.params().has("dir") ? request.params().getString("dir") : "";
            SNAPSHOTTED.add(dir);
            if (failing) {
                throw new IllegalStateException("the source is having a bad moment");
            }
            final List<Map.Entry<RecordKey, FieldMap>> rows = List.of(Map.entry(RecordKey.of(dir),
                    FieldMap.builder().put("dir", dir).build()));
            final java.util.Iterator<Map.Entry<RecordKey, FieldMap>> it = rows.iterator();
            return new com.soliscode.webui.datasource.spi.SnapshotResult() {
                @Override
                public java.util.Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                    return it;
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
        public void init(final com.soliscode.webui.datasource.spi.PluginContext ctx) {
        }

        @Override
        public void start() {
        }

        @Override
        public void stop() {
        }

        @Override
        public com.soliscode.webui.datasource.spi.HealthStatus health() {
            return com.soliscode.webui.datasource.spi.HealthStatus.up();
        }
    }
}
