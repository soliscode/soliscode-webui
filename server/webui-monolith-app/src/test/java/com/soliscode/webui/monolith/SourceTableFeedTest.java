package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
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

/** A source table's bus drain recovers a detected gap by re-snapshotting + resuming from the watermark (#45). */
class SourceTableFeedTest {

    /** A minimal transport: captures the subscribed handler + watermark and serves a configured snapshot. */
    private static final class FakeTransport implements Transport {
        private RecordHandler handler;
        private Map<Integer, Long> lastWatermark;
        private long lastFromEpoch;
        private int subscribes;
        private final List<Boolean> closed = new ArrayList<>();
        private SnapshotResponse snapshot;
        private RuntimeException snapshotError;
        private CompletableFuture<SnapshotResponse> pending; // if set, requestSnapshot returns this (async)
        private RuntimeException resubscribeError; // if set, every subscribe after the first throws it

        @Override
        public RecordSubscription subscribeRecords(final String tableId, final Map<Integer, Long> fromWatermark,
                final RecordHandler recordHandler) {
            return subscribeRecords(tableId, fromWatermark, 0L, recordHandler);
        }

        @Override
        public RecordSubscription subscribeRecords(final String tableId, final Map<Integer, Long> fromWatermark,
                final long fromEpoch, final RecordHandler recordHandler) {
            if (resubscribeError != null && subscribes > 0) {
                throw resubscribeError;
            }
            this.handler = recordHandler;
            this.lastWatermark = fromWatermark;
            this.lastFromEpoch = fromEpoch;
            this.subscribes++;
            final int index = closed.size();
            closed.add(false);
            return () -> closed.set(index, true);
        }

        @Override
        public CompletionStage<SnapshotResponse> requestSnapshot(final String adapterGroup, final String tableId,
                final SnapshotRequest request) {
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
        final SourceTableFeed feed = new SourceTableFeed(transport, "grp", "t", target, Runnable::run);
        feed.start();

        transport.handler.onGap(0, 2, 5);
        // Best-effort: even without a snapshot, resubscribe so the table keeps healing from live deltas.
        assertEquals(2, transport.subscribes, "re-subscribed despite the snapshot failure");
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

        superseded.onStatus(TableStatus.error("from the old subscription"));

        assertEquals(List.of(), seen, "a superseded generation's health must not reach anyone");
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

        assertTrue(logged.contains("was not resumed") && logged.contains("transport refused the subscription"),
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

        assertTrue(logged.contains("was not resumed") && logged.contains("recovery executor is shut down"),
                "the rejected recovery is reported with its cause: " + logged);
        feed.close();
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
