/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.test.datasource;

import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.ScopeValues;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.QueryCursor;
import com.soliscode.webui.datasource.spi.QuerySpec;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionRequest;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Reusable conformance suite every plugin module runs (ADR-0009, plugin-spi.md §TCK). A plugin
 * module subclasses this and supplies a fresh plugin, its config, and a table to subscribe to;
 * the suite drives lifecycle, descriptor, capability behavior, and host error-containment against
 * the reference {@link VirtualThreadScheduler}/{@link SimplePluginContext} (identical semantics to
 * the monolith wiring).
 */
public abstract class AbstractDataSourcePluginTck {

    // After stop()/close(), the SPI lets an already-in-flight scheduled run COMPLETE (ScheduledHandle:
    // "in-flight runs complete") — so delivery ceases promptly, not instantly. These windows drain that
    // in-flight run to quiescence and then confirm the stream stays stopped, rather than racing a tight
    // timer against the cancel (issue #98). Generous, because the flake was full-suite scheduler
    // starvation: an in-flight run can take a while to finish under load.
    private static final long POST_CANCEL_SETTLE_MS = 1_000;
    private static final long POST_QUIESCENCE_VERIFY_MS = 1_000;
    // Backstop so a plugin that never stops delivering doesn't hang the drain loop forever — it returns,
    // and the verify assertion below then fails with a clear message (deliveries never ceased).
    private static final long DRAIN_TO_QUIESCENCE_MAX_MS = 10_000;

    private DataSourcePlugin plugin;
    private VirtualThreadScheduler scheduler;
    private PluginContext context;

    /** Creates the suite; a subclass supplies the plugin and its fixtures through the methods below. */
    public AbstractDataSourcePluginTck() {
        // State is created per test in initPlugin().
    }

    /**
     * A fresh, un-initialized plugin instance.
     *
     * @return a new plugin, created before every test; {@code stop} always runs after it, while
     *         {@code init} and {@code start} run only in the cases that need them
     */
    protected abstract DataSourcePlugin createPlugin();

    /**
     * Config for the source instance under test.
     *
     * @return the config handed to the plugin's {@link PluginContext}
     */
    protected abstract Map<String, String> config();

    /**
     * A table the plugin can serve. Used by the SUBSCRIBE suite and, since #209, by
     * {@code snapshotRowsAreWellFormed} — so a plugin declaring SNAPSHOT alone must supply one too.
     *
     * @return the table the subscribe, snapshot and scope cases read
     */
    protected abstract TableSpec table();

    /**
     * The scope {@link #table()} is meant to be read with — the ACCEPTED counterpart to
     * {@link #indistinguishableRefusals()}, which supplies refused ones. Empty by default, which is
     * right for a source whose table declares no params.
     *
     * <p>It feeds all <strong>ten</strong> scoped call sites: seven {@code subscribe} and three
     * {@code snapshot}. If the plugin overrides {@code refuseScope}, the suite also asserts it does not
     * refuse this scope — so a fixture cannot pin behaviour the plugin's own refusal path rejects. (For
     * the nine subclasses that leave {@code refuseScope} on its default, which answers empty
     * unconditionally, that check is vacuous.)
     *
     * <p>Since #210 it also feeds two cases that assert the rows coming back BELONG to it —
     * {@code subscribedRowsBelongToTheScopeAskedFor} and {@code snapshotRowsBelongToTheScopeAskedFor}
     * — so a non-empty value here is the switch that turns on scope conformance for this plugin.
     *
     * @return the scope params every scoped call is made with; {@link FieldMap#empty()} by default
     */
    protected FieldMap scopeParams() {
        return FieldMap.empty();
    }

    /**
     * Override to {@code true} when the plugin implements {@code snapshot()}.
     *
     * <p>Runs {@code snapshotRowsAreWellFormed} for any plugin; {@code snapshotIsNonEmptyAfterDeliveries}
     * additionally needs SUBSCRIBE, because it streams the data it then asserts on. So a pull-only
     * source sees one of the two, not both — that is the design, not a fault.
     *
     * @return {@code true} to run the snapshot cases; {@code false} by default
     */
    protected boolean providesSnapshot() {
        return false;
    }

    /**
     * Two scopes this plugin REFUSES whose reasons must be indistinguishable; {@code null} to skip.
     *
     * <p>Supplied by the plugin because only it knows what lies outside its own bound. Pick a pair
     * that differs ONLY in state the caller is not entitled to learn — for a filesystem source, a path
     * outside the root that exists and one that does not. The suite then asserts the reasons are
     * EQUAL, which is the only assertion shape that can see a discriminating message: the leak is a
     * difference, and a pattern match on either one alone would pass against both.
     *
     * @return at least two scopes the plugin refuses for {@link #table()}, each of whose reasons must equal
     *         the first's; {@code null} (the default) or fewer than two skips the pairwise case
     */
    protected @Nullable List<FieldMap> indistinguishableRefusals() {
        return null;
    }

    /**
     * A runnable query for the QUERY suite; return {@code null} (default) to skip it.
     *
     * @return a query the plugin can page through, or {@code null}; the QUERY cases also skip unless the
     *         descriptor declares {@code QUERY}
     */
    protected @Nullable QuerySpec querySpec() {
        return null;
    }

    /**
     * A runnable command for the COMMAND suite; return {@code null} (default) to skip it.
     *
     * @return a command the plugin executes, or {@code null}; the COMMAND case also skips unless the
     *         descriptor declares {@code COMMAND}
     */
    protected @Nullable CommandRequest commandRequest() {
        return null;
    }

    @BeforeEach
    void initPlugin() {
        plugin = createPlugin();
        scheduler = new VirtualThreadScheduler();
        context = new SimplePluginContext("tck-source", config(), scheduler);
    }

    @AfterEach
    void stopPlugin() {
        try {
            plugin.stop();
        } finally {
            scheduler.close();
        }
    }

    @Test
    void descriptorIsWellFormed() {
        final PluginDescriptor descriptor = plugin.descriptor();
        assertNotNull(descriptor, "descriptor()");
        assertFalse(descriptor.pluginId().isBlank(), "pluginId must not be blank");
        assertFalse(descriptor.capabilities().isEmpty(), "capabilities must be non-empty");
        assertNotNull(descriptor.pluginVersion(), "pluginVersion");
        assertNotNull(descriptor.spiVersion(), "spiVersion");
    }

    @Test
    void lifecycleInitStartStopWithIdempotentStop() {
        plugin.init(context);
        plugin.start();
        assertEquals(HealthStatus.State.UP, plugin.health().state(), "running plugin should be UP");
        plugin.stop();
        // stop is idempotent — a second call must not throw.
        plugin.stop();
    }

    @Test
    void subscribeDeliversRecordsThenStopsOnClose() throws InterruptedException {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE), "no SUBSCRIBE capability");
        plugin.init(context);
        plugin.start();
        final RecordingListener listener = new RecordingListener();
        final Subscription subscription = plugin.subscribe(table(), SubscriptionRequest.of(scopeParams()), listener);
        try {
            assertTrue(listener.awaitTotal(5, 5_000),
                    "expected at least 5 deliveries within 5s, got " + listener.totalDeliveries());
        } finally {
            subscription.close();
        }
        // close() cancels future runs but an in-flight run may complete (SPI contract), so drain to
        // quiescence, then require the stream to STAY stopped — no delivery may resume.
        final int quiesced = drainToQuiescence(listener);
        assertFalse(listener.awaitTotal(quiesced + 1, POST_QUIESCENCE_VERIFY_MS),
                "close must stop the stream: no delivery may resume once it has quiesced");
    }

    @Test
    void listenerExceptionDoesNotBreakTheStream() throws InterruptedException {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE), "no SUBSCRIBE capability");
        plugin.init(context);
        plugin.start();
        final RecordingListener listener = new RecordingListener(true);
        final Subscription subscription = plugin.subscribe(table(), SubscriptionRequest.of(scopeParams()), listener);
        try {
            // The first delivery throws; the host contains it and later deliveries still arrive.
            assertTrue(listener.awaitTotal(3, 5_000),
                    "stream should continue after a listener exception");
        } finally {
            subscription.close();
        }
    }

    @Test
    void stopCancelsActiveSubscriptionsAndIsIdempotent() throws InterruptedException {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE), "no SUBSCRIBE capability");
        plugin.init(context);
        plugin.start();
        final RecordingListener listener = new RecordingListener();
        plugin.subscribe(table(), SubscriptionRequest.of(scopeParams()), listener);
        assertTrue(listener.awaitTotal(3, 5_000), "expected deliveries before stop");
        plugin.stop();
        // stop() cancels future runs but an in-flight run may complete (SPI contract), so drain to
        // quiescence, then require that deliveries do NOT resume — the subscription is truly cancelled.
        final int quiesced = drainToQuiescence(listener);
        assertFalse(listener.awaitTotal(quiesced + 1, POST_QUIESCENCE_VERIFY_MS),
                "stop must cancel active subscriptions: no delivery may resume once the stream has quiesced");
        plugin.stop(); // idempotent
    }

    /**
     * After a stop()/close(), block until the listener's delivery count stops advancing for
     * {@link #POST_CANCEL_SETTLE_MS} — i.e. any in-flight scheduled run (which cancel lets complete, per
     * the SPI contract) has drained — and return the settled count. Robust to scheduler starvation: an
     * active subscription delivers with small inter-run gaps, so once cancellation has stopped scheduling
     * new runs, a full settle window with no delivery reliably marks the end of the in-flight drain. The
     * backstop bounds the loop so a plugin that never ceases returns here (and the caller's verify then
     * fails clearly) rather than hanging.
     */
    private static int drainToQuiescence(final RecordingListener listener) throws InterruptedException {
        final long deadline = System.nanoTime() + DRAIN_TO_QUIESCENCE_MAX_MS * 1_000_000L;
        int count = listener.totalDeliveries();
        while (System.nanoTime() < deadline && listener.awaitTotal(count + 1, POST_CANCEL_SETTLE_MS)) {
            count = listener.totalDeliveries();
        }
        return count;
    }

    @Test
    void subscriptionCloseIsIdempotent() {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE), "no SUBSCRIBE capability");
        plugin.init(context);
        plugin.start();
        final Subscription subscription = plugin.subscribe(
                table(), SubscriptionRequest.of(scopeParams()), new RecordingListener());
        subscription.close();
        // A second close must not throw.
        subscription.close();
    }

    @Test
    void perKeyDeliveryIsNotConcurrent() throws InterruptedException {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE), "no SUBSCRIBE capability");
        plugin.init(context);
        plugin.start();
        final ConcurrencyDetectingListener listener = new ConcurrencyDetectingListener();
        final Subscription subscription = plugin.subscribe(table(), SubscriptionRequest.of(scopeParams()), listener);
        try {
            assertTrue(listener.awaitTotal(20, 5_000), "expected a run of deliveries");
            assertFalse(listener.sawConcurrentSameKey(),
                    "callbacks for the same key must not run concurrently");
        } finally {
            subscription.close();
        }
    }

    // --- snapshot (SUBSCRIBE companion) ---------------------------------------------------------------

    @Test
    void snapshotRowsAreWellFormed() {
        // NOT gated on SUBSCRIBE: this case calls only init/start/snapshot, so the gate was gratuitous
        // and it excluded the one shape whose whole contract is snapshot — a pull source (#209).
        assumeTrue(providesSnapshot(), "no snapshot");
        plugin.init(context);
        plugin.start();
        final Set<RecordKey> keys = new HashSet<>();
        try (SnapshotResult snapshot = plugin.snapshot(table(), SnapshotRequest.of(scopeParams(), 10_000))) {
            final Iterator<Map.Entry<RecordKey, FieldMap>> rows = snapshot.rows();
            while (rows.hasNext()) {
                final Map.Entry<RecordKey, FieldMap> row = rows.next();
                assertNotNull(row.getKey(), "snapshot row key");
                assertNotNull(row.getValue(), "snapshot rows are full rows, never null");
                for (final String keyColumn : table().keyColumns()) {
                    assertNotNull(row.getValue().get(keyColumn),
                            "snapshot row is missing key column '" + keyColumn + "' for " + row.getKey());
                }
                assertTrue(keys.add(row.getKey()), "at most one snapshot row per key: " + row.getKey());
            }
            snapshot.close();   // close is idempotent (try-with-resources closes again)
        }
    }

    /**
     * A snapshot taken after the plugin has streamed data is non-empty. This is the generic, non-flaky
     * liveness check; strict read-your-own-emits reconciliation (capture high-water, mutate the source
     * under controlled conditions, replay deltas above the water mark) belongs in each plugin's
     * Testcontainers suite, where the test owns the backend and can quiesce it.
     */
    @Test
    void snapshotIsNonEmptyAfterDeliveries() throws InterruptedException {
        // The SUBSCRIBE half of this gate is STRUCTURAL, not left over from before #209: the case
        // streams the data it then asserts on, and a pull-only source has no "after deliveries".
        // Removing it turns this red for every SNAPSHOT-alone plugin.
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE) && providesSnapshot(), "no snapshot");
        plugin.init(context);
        plugin.start();
        final RecordingListener listener = new RecordingListener();
        final Subscription subscription = plugin.subscribe(table(), SubscriptionRequest.of(scopeParams()), listener);
        try {
            assertTrue(listener.awaitTotal(5, 5_000), "expected deliveries before snapshot");
        } finally {
            subscription.close();
        }
        int rowCount = 0;
        try (SnapshotResult snapshot = plugin.snapshot(table(), SnapshotRequest.of(scopeParams(), 10_000))) {
            final Iterator<Map.Entry<RecordKey, FieldMap>> rows = snapshot.rows();
            while (rows.hasNext()) {
                rows.next();
                rowCount++;
            }
        }
        assertTrue(rowCount > 0, "a snapshot taken after deliveries must reflect the source's state");
    }

    // --- QUERY ---------------------------------------------------------------------------------------

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)   // a non-terminating cursor fails here, not via a page-count guess
    void queryPagesThenStaysExhausted() {
        final QuerySpec spec = querySpec();
        assumeTrue(plugin.descriptor().supports(Capability.QUERY) && spec != null, "no QUERY");
        plugin.init(context);
        plugin.start();
        try (QueryCursor cursor = plugin.query(spec)) {
            assertNotNull(cursor.schema(), "query cursor schema");
            List<FieldMap> page = cursor.nextPage();
            while (!page.isEmpty()) {
                assertTrue(page.size() <= spec.pageSize(), "a page must not exceed the page size");
                page = cursor.nextPage();   // an exhausted cursor returns empty, ending the loop
            }
            assertTrue(cursor.nextPage().isEmpty(), "an exhausted cursor stays empty");
            cursor.close();   // idempotent with try-with-resources
        }
    }

    @Test
    void queryCancelEndsPaging() {
        final QuerySpec spec = querySpec();
        assumeTrue(plugin.descriptor().supports(Capability.QUERY) && spec != null, "no QUERY");
        plugin.init(context);
        plugin.start();
        try (QueryCursor cursor = plugin.query(spec)) {
            cursor.cancel();
            cursor.cancel();   // idempotent
            assertTrue(cursor.nextPage().isEmpty(), "a cancelled cursor yields no further rows");
        }
    }

    // --- COMMAND -------------------------------------------------------------------------------------

    @Test
    void executeMakesExactlyOneTerminalCall() throws InterruptedException {
        final CommandRequest supplied = commandRequest();
        assumeTrue(plugin.descriptor().supports(Capability.COMMAND) && supplied != null, "no COMMAND");
        final CommandRequest command = Objects.requireNonNull(supplied, "assumed above");
        plugin.init(context);
        plugin.start();
        final TckCommandCallback callback = new TckCommandCallback();
        plugin.execute(command, callback);
        assertTrue(callback.awaitTerminal(command.timeout().toMillis() + 2_000, TimeUnit.MILLISECONDS),
                "execute must reach a terminal (result|reject) within its deadline");
        // grace window (latch-based, no sleep) so a late duplicate ack / second terminal is still observed
        assertTrue(callback.awaitNoViolation(200, TimeUnit.MILLISECONDS),
                "no duplicate ack / multiple terminal calls");
        assertEquals(1, callback.terminalCalls(), "exactly one terminal call");
    }

    /**
     * {@code refuseScope} ANSWERS rather than throws, for every scope the suite can put to it.
     *
     * <p>The host contains a throw, so this is not about safety — it is about the plugin having an
     * answer at all. A plugin whose refusal path throws produces a subscription that is silently
     * served, which is the state this whole seam exists to replace.
     *
     * <p>It also pins a second property: <strong>{@link #scopeParams()} must name a scope this plugin
     * ACCEPTS</strong>. Without it a subclass could supply a scope its own {@code refuseScope} refuses,
     * and the snapshot case would pin behaviour production rejects. It lives here because this is one of
     * the three ungated cases and the one already holding the scope-refusal contract — note a failure
     * therefore reports as a {@code refuseScope} problem when it is really a fixture one.
     */
    @Test
    void refuseScopeAnswersRatherThanThrowing() {
        plugin.init(context);
        plugin.start();

        assertNotNull(plugin.refuseScope(table(), FieldMap.builder().build()),
                "refuseScope must return an Optional, never null");
        assertTrue(plugin.refuseScope(table(), scopeParams()).isEmpty(),
                "scopeParams() must name a scope this plugin accepts, not one it refuses");
        for (final FieldMap params : refusalCases()) {
            assertNotNull(plugin.refuseScope(table(), params), "a null answer is not an answer");
        }
    }

    /**
     * ...and a refusal must not say WHICH refusal it is.
     *
     * <p>The answer goes on the wire. If "you may not read that" and "that is not there" read
     * differently, a caller learns what exists where it may not look — a state oracle for everything
     * outside the source's bound, delivered by the very message that was meant to withhold it.
     */
    @Test
    void refusalsDoNotDiscriminateAmongThemselves() {
        final List<FieldMap> supplied = indistinguishableRefusals();
        assumeTrue(supplied != null && supplied.size() >= 2, "plugin supplies no refusal pair");
        final List<FieldMap> cases = Objects.requireNonNull(supplied, "assumed above");
        plugin.init(context);
        plugin.start();

        final Optional<String> first = plugin.refuseScope(table(), cases.get(0));
        assertTrue(first.isPresent(), "the pair must be scopes this plugin actually refuses");
        for (final FieldMap other : cases.subList(1, cases.size())) {
            final Optional<String> reason = plugin.refuseScope(table(), other);
            assertTrue(reason.isPresent(), "the pair must be scopes this plugin actually refuses");
            assertEquals(first.get(), reason.get(),
                    "two refusals differing only in state outside the bound must read identically");
        }
    }

    /**
     * {@code scopeReleased} ANSWERS for a scope it never opened, and twice for the same one.
     *
     * <p>Both are obligations the host cannot avoid imposing and cannot check per call. It schedules
     * the callback rather than calling it inline, and the supervisor can deactivate in the gap — so a
     * source sees it during or after {@code stop()}, and a source that assumed otherwise throws into a
     * containment that logs and moves on, leaking exactly the thing the callback exists to release.
     *
     * <p>Skipped for a plugin that does not override it, which is also how the host treats one.
     */
    @Test
    void scopeReleasedIsIdempotentAndSafeForAScopeNeverOpened() {
        assumeTrue(overridesScopeReleased(), "plugin does not override scopeReleased");
        plugin.init(context);
        plugin.start();
        final FieldMap never = FieldMap.builder().build();

        plugin.scopeReleased(table(), never);
        plugin.scopeReleased(table(), never);   // twice: the host may retry, and does not track this
        plugin.stop();
        plugin.scopeReleased(table(), never);   // after stop: the race the host cannot close
    }

    // --- the scope is HONOURED, not merely received (#210) ------------------------------------------

    /**
     * Every row a scoped subscription delivers belongs to the scope it was opened for.
     *
     * <p>ADR-0035 §"the trust half" names this suite as what makes a declared param true. Until #210
     * nothing here looked at a row's scope: the kit passed {@link #scopeParams()} at eight call sites
     * (ten now, with these two) and then asserted only shape and liveness, so a plugin could override
     * the scoped {@code subscribe}, ignore {@code request.params()} and pass every case.
     *
     * <p><strong>What this is not.</strong> It is not the only thing standing behind the contract, and
     * the SPI's javadoc used to say it was. {@code SourceIngestBridge.outOfScope} DROPS a row whose
     * param column disagrees with the stream's scope, before it reaches the table's shared cache —
     * every row of every path, because the four {@code SubscriptionListener} methods funnel through one
     * private {@code emit} and the pull driver feeds the same bridge. So a lying plugin leaks nothing.
     * What it does instead is produce a SHORT PANEL and one WARNING per bridge, in production, far from
     * the author. This case is that signal moved to the author's own build, with the contract named.
     *
     * <p>The comparison is {@link ScopeValues#matches}, the host's own function from
     * {@code webui-common} rather than a second implementation of the same rule — a rule enforced in
     * two places drifts, and this one already has to agree about decimal scale and byte arrays.
     */
    @Test
    void subscribedRowsBelongToTheScopeAskedFor() throws InterruptedException {
        assumeTrue(plugin.descriptor().supports(Capability.SUBSCRIBE), "no SUBSCRIBE capability");
        assumeTrue(scopeParams().size() > 0, "the table is read with no scope, so there is none to check");
        plugin.init(context);
        plugin.start();
        final RecordingListener listener = new RecordingListener();
        final Subscription subscription = plugin.subscribe(
                table(), SubscriptionRequest.of(scopeParams()), listener);
        try {
            assertTrue(listener.awaitTotal(5, 5_000),
                    "expected at least 5 deliveries within 5s, got " + listener.totalDeliveries());
            final FieldMap expected = scopeByColumn();
            // A FLOOR, because the loops below are vacuous on an empty list and `awaitTotal` counts
            // deletes and patches too — a delete-only stream would satisfy it and assert nothing. A
            // scoped table whose source streams no row is a broken fixture, not a passing plugin.
            assertFalse(listener.upserts().isEmpty(),
                    "a scoped subscription delivered " + listener.totalDeliveries() + " frame(s) but no"
                            + " ROW, so there was nothing to check: deletes carry no fields. Either the"
                            + " source does not upsert, or scopeParams() names a scope with no data");
            // REPLAYED IN ORDER, per key (#239), because whether a patch must carry its scope depends
            // on whether its key was already held — and that is a question about sequence, not about
            // how many of each kind arrived.
            final Set<RecordKey> held = new HashSet<>();
            for (final RecordingListener.Delivery one : listener.deliveries()) {
                switch (one.kind()) {
                    case RECORD -> {
                        assertInScope(expected, one.key(), one.fields(), "an upserted row", true);
                        held.add(one.key());
                    }
                    case PATCH -> {
                        // An insert-shaped patch CREATES the row, so it is an upsert in all but name
                        // and must carry its scope like one; a patch onto a held row may carry only
                        // what moved. Exactly the host's rule (`SourceIngestBridge.patchRefused`).
                        final boolean inserting = !held.contains(one.key());
                        assertInScope(expected, one.key(), one.fields(),
                                inserting ? "a patch for a key nothing has upserted (it INSERTS, so "
                                        + "the host holds it to an upsert's rule)" : "a patch",
                                inserting);
                        held.add(one.key());
                    }
                    case DELETE -> held.remove(one.key());
                    case CLEAR -> held.clear();
                    default -> throw new AssertionError("unhandled delivery kind " + one.kind());
                }
            }
        } finally {
            subscription.close();
        }
    }

    /** The same obligation on the pull path, which {@code SourceRuntime} drives for a SNAPSHOT table. */
    @Test
    void snapshotRowsBelongToTheScopeAskedFor() {
        assumeTrue(providesSnapshot(), "no snapshot");
        assumeTrue(scopeParams().size() > 0, "the table is read with no scope, so there is none to check");
        plugin.init(context);
        plugin.start();
        final FieldMap expected = scopeByColumn();
        int seen = 0;
        try (SnapshotResult snapshot = plugin.snapshot(table(), SnapshotRequest.of(scopeParams(), 10_000))) {
            final Iterator<Map.Entry<RecordKey, FieldMap>> rows = snapshot.rows();
            while (rows.hasNext()) {
                final Map.Entry<RecordKey, FieldMap> row = rows.next();
                assertInScope(expected, row.getKey(), row.getValue(), "a snapshot row", true);
                seen++;
            }
        }
        // The floor is affordable HERE but would not be on `snapshotRowsAreWellFormed`, which runs for
        // every snapshot source: `KafkaConsumerPlugin.snapshot` reads a cache its subscribe loop fills,
        // so with no prior subscribe it legitimately returns zero rows (see
        // FilesystemPluginTckTest.theScopedDirectoryIsPopulatedSoTheSnapshotCaseIsNotVacuous). This case
        // is gated on a non-empty `scopeParams()`, which excludes that plugin, so the floor costs nothing
        // and closes the same vacuity the filesystem suite had to guard against per-subclass.
        assertTrue(seen > 0, "a scoped snapshot returned no rows, so this case asserted nothing;"
                + " scopeParams() must name a scope the source has data for");
    }

    /**
     * Re-key {@link #scopeParams()} from param IDS to row COLUMNS — the kit's copy of the host's
     * {@code SourceRuntime.byColumn}, including its pass-through.
     *
     * <p>A scope travels by param id; a ROW carries the value in a column, which metadata lets differ
     * from the id. A param {@link #table()} does not declare is passed through unchanged rather than
     * dropped, for the same reason the host does it: it cannot match a row either way, and dropping it
     * would turn a fixture's mistake into a case that silently checks nothing. Where a table declares
     * no params at all — as every current subject's {@code TableSpec.of(...)} fixture does — this is the
     * identity, which is correct exactly when a param's id IS its column.
     */
    private FieldMap scopeByColumn() {
        final FieldMap scope = scopeParams();
        if (scope.size() == 0 || table().params().isEmpty()) {
            return scope;
        }
        final FieldMap.Builder out = FieldMap.builder();
        for (final String id : scope.columns()) {
            String column = id;
            for (final TableSpec.Param param : table().params()) {
                if (param.id().equals(id)) {
                    column = param.column();
                    break;
                }
            }
            out.put(column, Objects.requireNonNull(scope.get(id),
                    "a FieldMap holds no null values, and id comes from its own columns()"));
        }
        return out.build();
    }

    /**
     * Assert a delta belongs to {@code expected}, which is keyed by COLUMN.
     *
     * <p>Mirrors {@code SourceIngestBridge}'s rule, because a green case here has to mean the plugin's
     * deltas are actually served:
     *
     * <ul>
     *   <li>a full ROW, and a patch for a key nothing holds, must carry EVERY scope column — the
     *       latter inserts, so the host holds it to an upsert's rule;</li>
     *   <li>a patch onto a held key is checked only on the columns it CARRIES, because a patch
     *       legitimately carries only what moved and the row it lands on answers the rest.</li>
     * </ul>
     *
     * <p>An absent column fails the strict form: {@code ScopeValues.matches(null, …)} is false by
     * design, so a mis-keyed scope (ids where columns were meant) empties a panel instead of silently
     * admitting everything.
     *
     * <p>#210 shipped this STRICT for a patch too, and said so, because the host then dropped a
     * param-less patch under any real scope — the kit followed the code rather than the three comments
     * claiming otherwise. #239 made the host match its stated intent, so the kit follows it here.
     *
     * <p><strong>Where the kit is deliberately STRICTER than the host.</strong> Its notion of "held"
     * starts empty at subscribe, while the host's cache survives across subscriptions of the same
     * table — so a plugin that patches a key it upserted in an EARLIER subscription is served by
     * production and reddened here. That asymmetry is the safe direction (the kit asks for a scope the
     * delta could have carried, rather than passing one production drops), and relying on a cache that
     * a fresh activation does not have is fragile anyway: upsert before you patch, and the two models
     * agree. Said here because the failure message otherwise looks like a kit bug.
     */
    private static void assertInScope(final FieldMap expected, final RecordKey key, final FieldMap row,
            final String what, final boolean requireEvery) {
        for (final String column : expected.columns()) {
            if (!requireEvery && !row.has(column)) {
                continue;
            }
            final Object got = row.get(column);
            final Object want = Objects.requireNonNull(expected.get(column),
                    "a FieldMap holds no null values, and column comes from its own columns()");
            assertTrue(ScopeValues.matches(got, want),
                    what + " carries " + column + "=" + got + " on a stream asked for "
                            + want + " — a source must answer with the scope it was"
                            + " given, and the host DROPS a row that does not (SourceIngestBridge"
                            + ".outOfScope), so this one would never reach a subscriber. Key: " + key);
        }
    }

    private boolean overridesScopeReleased() {
        try {
            return !plugin.getClass()
                    .getMethod("scopeReleased", TableSpec.class, FieldMap.class).isDefault();
        } catch (final NoSuchMethodException absent) {
            return false;
        }
    }

    private List<FieldMap> refusalCases() {
        final List<FieldMap> supplied = indistinguishableRefusals();
        return supplied == null ? List.of() : supplied;
    }
}
