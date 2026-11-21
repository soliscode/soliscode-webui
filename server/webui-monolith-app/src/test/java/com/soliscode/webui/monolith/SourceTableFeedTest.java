/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.DemandView;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.RecordSubscription;
import com.soliscode.webui.transport.spi.SnapshotProvider;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.SnapshotServer;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;
import com.soliscode.webui.view.MaterializedTable;
import com.soliscode.webui.view.RowFilter;
import com.soliscode.webui.view.SortKey;
import com.soliscode.webui.view.Viewport;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** A source table's bus drain recovers a detected gap by re-snapshotting + resuming from the watermark (#45). */
class SourceTableFeedTest {

    /** A minimal transport: captures the subscribed handler + watermark and serves a configured snapshot. */
    private static final class FakeTransport implements Transport {
        private RecordHandler handler;
        private Map<Integer, Long> lastWatermark;
        private long lastFromEpoch;
        private volatile int subscribes; // read by a test polling a retry on the production scheduler
        private final List<Boolean> closed = new ArrayList<>();
        private SnapshotResponse snapshot;
        private RuntimeException snapshotError;
        private CompletableFuture<SnapshotResponse> pending; // if set, requestSnapshot returns this (async)
        private volatile RuntimeException resubscribeError; // if set, every subscribe after the first throws it
        private RuntimeException snapshotThrow; // if set, requestSnapshot THROWS it rather than failing the stage
        private RuntimeException closeError; // if set, closing a subscription throws it (after recording)
        private TableStatus statusOnSubscribe; // if set, a resubscribe delivers it before returning
        // If set, a resubscribe reports a gap on its new handler before returning, and the snapshot that
        // gap's recovery requests is left pending.
        private boolean gapOnSubscribe;

        @Override
        public RecordSubscription subscribeRecords(final String tableId, final Map<Integer, Long> fromWatermark,
                final RecordHandler recordHandler) {
            return subscribeRecords(tableId, fromWatermark, 0L, recordHandler);
        }

        @Override
        // One writer at a time; `subscribes` is volatile only so a polling test thread sees it.
        @SuppressWarnings("NonAtomicVolatileUpdate")
        public RecordSubscription subscribeRecords(final String tableId, final Map<Integer, Long> fromWatermark,
                final long fromEpoch, final RecordHandler recordHandler) {
            if (resubscribeError != null && subscribes > 0) {
                throw resubscribeError;
            }
            this.handler = recordHandler;
            this.lastWatermark = fromWatermark;
            this.lastFromEpoch = fromEpoch;
            this.subscribes++;
            if (statusOnSubscribe != null && subscribes > 1) {
                recordHandler.onStatus(statusOnSubscribe);
            }
            if (gapOnSubscribe && subscribes > 1) {
                gapOnSubscribe = false;
                pending = new CompletableFuture<>();
                recordHandler.onGap(0, 100, 105);
            }
            final int index = closed.size();
            closed.add(false);
            return () -> {
                closed.set(index, true);
                if (closeError != null) {
                    throw closeError;
                }
            };
        }

        @Override
        public CompletionStage<SnapshotResponse> requestSnapshot(final String adapterGroup, final String tableId,
                final SnapshotRequest request) {
            if (snapshotThrow != null) {
                throw snapshotThrow;
            }
            if (pending != null) {
                return pending;
            }
            return snapshotError != null
                    ? CompletableFuture.failedFuture(snapshotError)
                    : CompletableFuture.completedFuture(snapshot);
        }

        @Override
        public RecordPublisher recordPublisher(final String tableId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SnapshotServer snapshotServer(final String tableId, final SnapshotProvider provider) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DemandPublisher demandPublisher(final String uiServerId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public DemandView demandView() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
        }
    }

    /** Holds scheduled retries until the test runs them. */
    private static final class FakeScheduler implements SourceTableFeed.RetryScheduler {
        private final List<Runnable> tasks = new ArrayList<>();
        private final List<Long> delays = new ArrayList<>();

        @Override
        public void schedule(final Runnable task, final long delayMillis) {
            tasks.add(task);
            delays.add(delayMillis);
        }

        void runNext() {
            tasks.remove(0).run();
        }
    }

    private static FieldMap fields(final long n) {
        return FieldMap.builder().int64("n", n).build();
    }

    private static TableRecord row(final String key, final long n) {
        return new TableRecord("t", RecordKey.of(key), 0L, 0L, fields(n));
    }

    @Test
    void recoversFromAGapByReSnapshottingAndResumingFromTheWatermark() {
        final MaterializedTable target = new MaterializedTable("t");
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(row("b", 10), row("c", 20)), Map.of(0, 42L), false);
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", target, Runnable::run);
        feed.start();
        assertEquals(1, transport.subscribes);

        // A live delta before the gap.
        transport.handler.onDelta(0, 1, 0, new RecordDelta.Upsert(RecordKey.of("a"), fields(1)));
        assertEquals(1, target.size());

        // A gap → re-snapshot: Clear (drops 'a') + the snapshot rows (b, c), resume from the high-water.
        transport.handler.onGap(0, 2, 5);
        assertEquals(2, target.size(), "the table was reset to the snapshot (a wiped; b + c applied)");
        assertEquals(2, transport.subscribes, "re-subscribed after the snapshot");
        assertEquals(Map.of(0, 42L), transport.lastWatermark, "resumed from the snapshot high-water");
        assertTrue(transport.closed.get(0), "the old (lossy) subscription was closed");

        // Post-recovery deltas flow on the new subscription into the healed table.
        transport.handler.onDelta(0, 43, 0, new RecordDelta.Upsert(RecordKey.of("d"), fields(4)));
        assertEquals(3, target.size());
        feed.close();
        assertTrue(transport.closed.get(1), "close() detaches the current subscription");
    }

    @Test
    void fencesAStaleDeltaFromTheOldSubscriptionAfterRecovery() {
        // Kafka delivers onGap and then the gap record's own onDelta on the SAME (old) subscription; that
        // trailing delta must not apply AFTER the snapshot reset (the epoch fences the stale generation).
        final MaterializedTable target = new MaterializedTable("t");
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(row("b", 10), row("c", 20)), Map.of(0, 42L), false);
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", target, Runnable::run);
        feed.start();

        final RecordHandler oldHandler = transport.handler;
        oldHandler.onGap(0, 2, 5); // recovers synchronously (fake) → a new generation is installed
        oldHandler.onDelta(0, 3, 0, new RecordDelta.Upsert(RecordKey.of("stale"), fields(9))); // old generation

        assertEquals(2, target.size(), "the stale old-generation delta is fenced, not applied after the snapshot");
        feed.close();
    }

    @Test
    void aRecoveryCompletingAfterCloseDoesNotResubscribe() {
        final MaterializedTable target = new MaterializedTable("t");
        final FakeTransport transport = new FakeTransport();
        transport.pending = new CompletableFuture<>(); // the snapshot completes asynchronously, on the test's cue
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", target, Runnable::run);
        feed.start();

        transport.handler.onGap(0, 2, 5); // recover() requests the snapshot — the future is still pending
        feed.close();                     // close while the recovery is in flight
        transport.pending.complete(new SnapshotResponse(List.of(row("x", 1)), Map.of(0, 5L), false));

        assertEquals(1, transport.subscribes, "a recovery completing after close() must not resubscribe");
    }

    @Test
    void aSnapshotApplyFailureDoesNotWedgeTheFeed() {
        final MaterializedTable target = new MaterializedTable("t");
        final boolean[] armed = {false};
        // A view whose sink throws once armed — so the recovery's snapshot apply (which fans out to views,
        // uncaught) throws, exercising the wedge-prevention: recovering is cleared and the feed resubscribes.
        target.createView(RowFilter.all(), List.of(SortKey.asc("n")), Viewport.of(0, 100), delta -> {
            if (armed[0]) {
                throw new IllegalStateException("view boom");
            }
        });
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(row("b", 10)), Map.of(0, 42L), false);
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", target, Runnable::run);
        feed.start();

        armed[0] = true;
        transport.handler.onGap(0, 2, 5); // recovery applies the snapshot → the view throws → caught
        assertEquals(2, transport.subscribes, "resubscribed despite the snapshot-apply failure (not wedged)");

        // recovering was cleared, so a later gap still recovers rather than being single-flight-dropped.
        transport.handler.onGap(0, 6, 9);
        assertEquals(3, transport.subscribes, "a later gap still recovers (recovering was not left stuck)");
        feed.close();
    }

    @Test
    void resumesTheStreamWhenTheSnapshotFails() {
        final MaterializedTable target = new MaterializedTable("t");
        final FakeTransport transport = new FakeTransport();
        transport.snapshotError = new IllegalStateException("no provider");
        final List<String> seen = new ArrayList<>();
        final FakeScheduler scheduler = new FakeScheduler();
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", target, Runnable::run,
                (table, status) -> seen.add(status.state().name()), scheduler);
        feed.start();

        transport.handler.onGap(0, 2, 5);
        // Best-effort: even without a snapshot, resubscribe so the table keeps healing from live deltas.
        assertEquals(2, transport.subscribes, "re-subscribed despite the snapshot failure");
        // ...and that resumed stream IS a recovery: it is not retried, and the table is live. The stage's
        // own snapshot error once leaked through to the retry path, re-recovering every second (review r1).
        assertEquals(List.of(), scheduler.tasks, "a handled snapshot failure schedules no retry");
        assertEquals(List.of("STALE", "LIVE"), seen);
        feed.close();
    }

    @Test
    void reSnapshotsAndResubscribesSeededWithTheNewEpochOnASingletonTakeover() {
        final MaterializedTable target = new MaterializedTable("t");
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(row("b", 10)), Map.of(0, 42L), false);
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", target, Runnable::run);
        feed.start();
        assertEquals(1, transport.subscribes);
        assertEquals(0L, transport.lastFromEpoch, "the initial subscription starts at epoch 0");

        // A singleton source failed over (the new holder publishes at a higher lease epoch).
        transport.handler.onTakeover(2L);

        assertEquals(2, transport.subscribes, "a takeover re-snapshots + resubscribes");
        assertEquals(2L, transport.lastFromEpoch,
                "the fresh subscription is seeded with the new epoch (loop-safe: the new holder isn't re-taken-over)");
        feed.close();
    }

    @Test
    void ignoresAnEqualOrLowerTakeoverEpoch() {
        final MaterializedTable target = new MaterializedTable("t");
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(), Map.of(), false);
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", target, Runnable::run);
        feed.start();

        transport.handler.onTakeover(2L);
        assertEquals(2, transport.subscribes);
        // A duplicate/stale takeover at an already-adopted (or lower) epoch must not re-recover — monotonic.
        transport.handler.onTakeover(2L);
        transport.handler.onTakeover(1L);
        assertEquals(2, transport.subscribes, "a takeover epoch that doesn't advance is ignored");
        feed.close();
    }

    /**
     * The feed FORWARDS source health rather than only logging it.
     *
     * <p>This is the seam that was missing: the adapter published health, this class received it, and
     * the method logged and returned. Everything downstream existed — codec entry, client decoder,
     * staleness UX, doc-08 row — so the gap was invisible from either end.
     *
     * <p>Asserted HERE and not only through the socket. The integration test drives the backend's
     * listener directly, so it would pass just as well with this forwarding removed — it covers the
     * fan-out, not the wiring. Two tests for two halves of one path, because a single one at either
     * end cannot see the join.
     */
    @Test
    void theFeedForwardsSourceHealthToItsListener() {
        final FakeTransport transport = new FakeTransport();
        final List<String> seen = new ArrayList<>();
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "prices",
                new MaterializedTable("prices"), Runnable::run,
                (table, status) -> seen.add(table + "=" + status.state()));
        feed.start();

        transport.handler.onStatus(TableStatus.stale("lagging"));

        assertEquals(List.of("prices=STALE"), seen, "the listener must be told, not just the log");
        feed.close();
    }

    /**
     * ...and a status from a SUPERSEDED generation is not forwarded.
     *
     * <p>Every other callback in the handler is fenced by generation; `onStatus` was not. A delayed
     * status from a subscription that recovery has already replaced would otherwise be forwarded after
     * the new feed is live — and since status carries no ordering of its own, that stale health is the
     * one a client ends up believing.
     */
    @Test
    void aStatusFromASupersededGenerationIsDropped() {
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(), Map.of(0, 7L), false);
        final List<String> seen = new ArrayList<>();
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "prices",
                new MaterializedTable("prices"), Runnable::run,
                (table, status) -> seen.add(table + "=" + status.state()));
        feed.start();
        final RecordHandler superseded = transport.handler;

        // A gap retires this generation; recovery installs a replacement (synchronous executor).
        superseded.onGap(0, 2, 5);
        assertEquals(2, transport.subscribes, "the generation really was replaced");
        // The feed's own recovery report: stale during it, then live (the source never reported).
        assertEquals(List.of("prices=STALE", "prices=LIVE"), seen);

        superseded.onStatus(TableStatus.error("from the old subscription"));

        assertEquals(List.of("prices=STALE", "prices=LIVE"), seen,
                "a superseded generation's health must not reach anyone");
        feed.close();
    }

    /**
     * A recovery that fails OUTSIDE the stage's own catch is reported, not lost in the ignored future.
     *
     * <p>Two ways: the transport refusing the fresh subscription, and the recovery executor refusing
     * the stage. Either leaves the old generation fenced and nothing installed, so the table stops
     * updating; before the {@code exceptionally} the only trace was an uninspected future.
     */
    @Test
    void aResubscribeThatThrowsIsLoggedNotLost() {
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(), Map.of(0, 7L), false);
        transport.resubscribeError = new IllegalStateException("transport refused the subscription");
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", new MaterializedTable("t"),
                Runnable::run);
        feed.start();

        final String logged = errorsLoggedWhile(() -> transport.handler.onGap(0, 2, 5));

        assertTrue(logged.contains("is not live") && logged.contains("transport refused the subscription"),
                "the failed recovery is reported with its cause: " + logged);
        feed.close();
    }

    @Test
    void aRecoveryTheExecutorRejectsIsLoggedNotLost() {
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(), Map.of(0, 7L), false);
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", new MaterializedTable("t"),
                task -> {
                    throw new RejectedExecutionException("recovery executor is shut down");
                });
        feed.start();

        final String logged = errorsLoggedWhile(() -> transport.handler.onGap(0, 2, 5));

        assertTrue(logged.contains("is not live") && logged.contains("recovery executor is shut down"),
                "the rejected recovery is reported with its cause: " + logged);
        feed.close();
    }

    /**
     * A recovery the transport refuses is RETRIED (#331), and the table reads STALE until it succeeds.
     *
     * <p>Before, the failure was logged and nothing retried: the table stayed frozen with no live
     * subscription until another gap or a resubscribe from elsewhere — and with the old generation fenced,
     * no further gap could arrive to trigger one.
     */
    @Test
    void aRefusedResubscribeIsRetriedUntilTheTableIsLiveAgain() {
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(row("b", 10)), Map.of(0, 7L), false);
        transport.resubscribeError = new IllegalStateException("transport refused the subscription");
        final MaterializedTable target = new MaterializedTable("t");
        final List<String> seen = new ArrayList<>();
        final FakeScheduler scheduler = new FakeScheduler();
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", target, Runnable::run,
                (table, status) -> seen.add(status.state().name()), scheduler);
        feed.start();

        transport.handler.onGap(0, 2, 5);
        assertEquals(1, transport.subscribes, "the resubscribe was refused");
        assertEquals(List.of(SourceTableFeed.FIRST_RETRY_DELAY_MILLIS), scheduler.delays, "a retry is scheduled");
        assertEquals("STALE", seen.get(seen.size() - 1), "the frozen table is reported stale, not left looking live");

        transport.resubscribeError = null; // the transport accepts again
        scheduler.runNext();

        assertEquals(2, transport.subscribes, "the retry re-snapshotted and resubscribed");
        assertEquals(Map.of(0, 7L), transport.lastWatermark, "from the retry's own snapshot high-water");
        assertEquals("LIVE", seen.get(seen.size() - 1), "the table is live again once a generation is installed");
        transport.handler.onDelta(0, 8, 0, new RecordDelta.Upsert(RecordKey.of("c"), fields(2)));
        assertEquals(2, target.size(), "deltas flow on the retried subscription");
        assertEquals(List.of(), scheduler.tasks, "a successful retry schedules no other");
        feed.close();
    }

    @Test
    void theRetryDelayDoublesPerConsecutiveFailureAndIsCapped() {
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(), Map.of(), false);
        transport.resubscribeError = new IllegalStateException("still refusing");
        final FakeScheduler scheduler = new FakeScheduler();
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", new MaterializedTable("t"),
                Runnable::run, (table, status) -> { }, scheduler);
        feed.start();

        transport.handler.onGap(0, 2, 5);
        for (int i = 0; i < 6; i++) {
            scheduler.runNext();
        }
        assertEquals(List.of(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L), scheduler.delays);

        // Success resets the backoff: the next failure starts from the first delay again.
        transport.resubscribeError = null;
        scheduler.runNext();
        transport.resubscribeError = new IllegalStateException("refusing again");
        transport.handler.onGap(0, 9, 12);
        assertEquals(SourceTableFeed.FIRST_RETRY_DELAY_MILLIS, scheduler.delays.get(scheduler.delays.size() - 1));
        assertEquals(30_000L, SourceTableFeed.retryDelayMillis(Integer.MAX_VALUE), "no overflow at the cap");
        feed.close();
    }

    /**
     * A transport whose requestSnapshot THROWS is handled like a failed snapshot: the stream resumes.
     *
     * <p>Before, the throw escaped recover() onto the delivery thread with {@code recovering} left true
     * and the generation already fenced — frozen, with every later gap single-flight-dropped.
     */
    @Test
    void aSnapshotRequestThatThrowsResumesTheStream() {
        final FakeTransport transport = new FakeTransport();
        transport.snapshotThrow = new IllegalStateException("request refused inline");
        final List<String> seen = new ArrayList<>();
        final FakeScheduler scheduler = new FakeScheduler();
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", new MaterializedTable("t"),
                Runnable::run, (table, status) -> seen.add(status.state().name()), scheduler);
        feed.start();

        transport.handler.onGap(0, 2, 5);

        assertEquals(2, transport.subscribes, "resubscribed from the stream start, as for a failed snapshot");
        assertEquals(List.of(), scheduler.tasks, "a resumed stream is a recovery: no retry");
        assertEquals("LIVE", seen.get(seen.size() - 1));
        assertEquals(Map.of(), transport.lastWatermark);
        transport.handler.onGap(0, 6, 9);
        assertEquals(3, transport.subscribes, "recovering was cleared, so a later gap still recovers");
        feed.close();
    }

    @Test
    void aRetryThatFiresAfterCloseDoesNothing() {
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(), Map.of(), false);
        transport.resubscribeError = new IllegalStateException("refused");
        final FakeScheduler scheduler = new FakeScheduler();
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", new MaterializedTable("t"),
                Runnable::run, (table, status) -> { }, scheduler);
        feed.start();
        transport.handler.onGap(0, 2, 5);
        transport.resubscribeError = null;

        feed.close();
        scheduler.runNext();

        assertEquals(1, transport.subscribes, "a retry after close() must not resubscribe");
        assertEquals(List.of(), scheduler.tasks, "...nor schedule another");
    }

    @Test
    void aRetryTheSchedulerRejectsIsLoggedAndTheTableStaysStale() {
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(), Map.of(), false);
        transport.resubscribeError = new IllegalStateException("refused");
        final List<String> seen = new ArrayList<>();
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", new MaterializedTable("t"),
                Runnable::run, (table, status) -> seen.add(status.state().name()),
                (task, delay) -> {
                    throw new RejectedExecutionException("scheduler is shut down");
                });
        feed.start();

        final String logged = errorsLoggedWhile(() -> transport.handler.onGap(0, 2, 5));

        assertTrue(logged.contains("could not schedule") && logged.contains("scheduler is shut down"), logged);
        assertEquals("STALE", seen.get(seen.size() - 1));
        feed.close();
    }

    /**
     * A superseded subscription whose close() throws must not leak the new one (#331, review of !516).
     *
     * <p>subscribe() used to close the old subscription BEFORE assigning the new one, so a throwing
     * close skipped the assignment: the new subscription was live and delivering, but referenced by
     * nothing, so the feed's own close() could never stop it.
     */
    @Test
    void aThrowingCloseOfTheOldSubscriptionDoesNotLeakTheNewOne() {
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(row("b", 10)), Map.of(0, 7L), false);
        final List<String> seen = new ArrayList<>();
        final FakeScheduler scheduler = new FakeScheduler();
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", new MaterializedTable("t"),
                Runnable::run, (table, status) -> seen.add(status.state().name()), scheduler);
        feed.start();
        transport.closeError = new IllegalStateException("close failed");

        transport.handler.onGap(0, 2, 5);

        assertEquals(2, transport.subscribes);
        assertTrue(transport.closed.get(0), "the old subscription's close was attempted");
        assertEquals("LIVE", seen.get(seen.size() - 1), "the recovery succeeded: the new generation is live");
        assertEquals(List.of(), scheduler.tasks, "nothing to retry");
        transport.closeError = null;
        feed.close();
        assertTrue(transport.closed.get(1), "the new subscription is held, so close() reaches it");
    }

    /**
     * A recovery reports STALE, then hands back the health the SOURCE last reported, not a blanket LIVE.
     *
     * <p>And a status the new generation delivers while the feed is still degraded is held, not forwarded
     * over the feed's STALE — then becomes the restored health.
     */
    @Test
    void aRecoveryReportsStaleThenRestoresTheSourcesOwnHealth() {
        final FakeTransport transport = new FakeTransport();
        transport.pending = new CompletableFuture<>();
        final List<String> seen = new ArrayList<>();
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", new MaterializedTable("t"),
                Runnable::run, (table, status) -> seen.add(status.state().name()), new FakeScheduler());
        feed.start();
        transport.handler.onStatus(TableStatus.error("source failed"));
        assertEquals(List.of("ERROR"), seen);

        transport.handler.onGap(0, 2, 5);
        assertEquals(List.of("ERROR", "STALE"), seen, "stale while recovering");

        transport.pending.complete(new SnapshotResponse(List.of(), Map.of(0, 3L), false));
        assertEquals(List.of("ERROR", "STALE", "ERROR"), seen, "the source's own last health, restored");

        // A second recovery whose new generation reports health BEFORE the feed has marked it recovered:
        // held behind the feed's STALE, then restored as the source's health.
        transport.pending = new CompletableFuture<>();
        transport.statusOnSubscribe = TableStatus.live();
        transport.handler.onGap(0, 4, 6);
        transport.pending.complete(new SnapshotResponse(List.of(), Map.of(0, 9L), false));
        assertEquals(List.of("ERROR", "STALE", "ERROR", "STALE", "LIVE"), seen,
                "the new generation's LIVE is not forwarded over STALE, then is what the restore hands back");
        feed.close();
    }

    /**
     * A gap on the just-installed generation, before its recovery has marked the table live, must leave
     * the table STALE: the newer recovery's report stands, and the older one's restore stands down.
     */
    @Test
    void aGapBeforeTheRestoreLeavesTheTableStale() {
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(), Map.of(0, 3L), false);
        final List<String> seen = new ArrayList<>();
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", new MaterializedTable("t"),
                Runnable::run, (table, status) -> seen.add(status.state().name()), new FakeScheduler());
        feed.start();
        transport.gapOnSubscribe = true;

        // Recovery 1 installs generation A; A reports a gap before recovery 1 has restored the status, so
        // recovery 2 starts (its snapshot pending) — and recovery 1's restore must then stand down.
        transport.handler.onGap(0, 2, 5);

        assertEquals(2, transport.subscribes);
        assertEquals(List.of("STALE", "STALE"), seen, "recovery 2 is running, so the table is still stale");

        transport.pending.complete(new SnapshotResponse(List.of(), Map.of(0, 105L), false));
        assertEquals(3, transport.subscribes);
        assertEquals("LIVE", seen.get(seen.size() - 1), "live once recovery 2 has installed its generation");
        feed.close();
    }

    /**
     * A status listener that throws (its pool rejecting after shutdown) must not stop recovery: the STALE
     * report sits between recovery's single-flight claim and the stage that clears it (review r1).
     */
    @Test
    void aThrowingStatusListenerDoesNotStopRecovery() {
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(), Map.of(0, 7L), false);
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", new MaterializedTable("t"),
                Runnable::run, (table, status) -> {
                    throw new IllegalStateException("broadcast pool is shut down");
                }, new FakeScheduler());
        feed.start();

        transport.handler.onGap(0, 2, 5);
        assertEquals(2, transport.subscribes, "recovered despite the listener throwing");
        transport.handler.onGap(0, 8, 11);
        assertEquals(3, transport.subscribes, "and the single-flight flag was not left set");
        feed.close();
    }

    /**
     * The PRODUCTION retry scheduler really runs the retry: the other retry tests inject a fake, so a
     * default that scheduled nothing would leave every one of them green.
     */
    @Test
    void theProductionSchedulerRunsTheRetry() {
        final FakeTransport transport = new FakeTransport();
        transport.snapshot = new SnapshotResponse(List.of(), Map.of(0, 7L), false);
        transport.resubscribeError = new IllegalStateException("refused once");
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", new MaterializedTable("t"),
                Runnable::run, (table, status) -> { });
        feed.start();

        transport.handler.onGap(0, 2, 5);
        assertEquals(1, transport.subscribes);
        transport.resubscribeError = null;

        awaitUntil(() -> transport.subscribes == 2, 10_000);
        feed.close();
    }

    private static void awaitUntil(final BooleanSupplier condition, final long timeoutMs) {
        final long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                fail("condition not reached within " + timeoutMs + "ms");
            }
            Thread.onSpinWait();
        }
    }

    private static String errorsLoggedWhile(final Runnable action) {
        final Logger logger = (Logger) LoggerFactory.getLogger(SourceTableFeed.class);
        final ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        logger.addAppender(captured);
        try {
            action.run();
        } finally {
            logger.detachAppender(captured);
        }
        return captured.list.stream()
                .filter(event -> event.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage)
                .collect(Collectors.joining(" | "));
    }
}
