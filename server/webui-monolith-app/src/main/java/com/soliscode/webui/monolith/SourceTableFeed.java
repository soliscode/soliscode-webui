/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordSubscription;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;
import com.soliscode.webui.view.MaterializedTable;

/**
 * Drains one source table's bus delta stream into its {@link MaterializedTable} and RECOVERS a detected
 * gap by re-snapshotting (#45): the transport never papers over loss, so on {@link RecordHandler#onGap}
 * the feed requests a point-in-time snapshot, applies it as a {@code Clear} + the snapshot rows, and
 * resubscribes from the snapshot's per-partition high-water so only post-snapshot deltas replay
 * (transport-spi.md §snapshot-then-deltas). This makes the materialized table — and any virtual table
 * {@link MaterializedTable#tap tapping} it — self-heal across a gap rather than diverge silently.
 *
 * <p><b>Retained-log transports only.</b> Resuming from the snapshot high-water assumes the transport
 * retains records past that watermark, so a delta produced in the snapshot→resubscribe window is replayed
 * (the Kafka transport). The in-proc transport does NOT retain (it delivers live from the subscribe point,
 * ignoring the watermark) — but it also never reports a gap, so an in-proc source table never enters this
 * path and the non-retained window is unreachable. Gap recovery is thus a two-tier (Kafka) concern; wiring
 * a feed on the in-proc monolith is inert (never triggered), not lossy.
 *
 * <p>Robust for the ASYNC (Kafka) transport, whose {@code onGap} is followed by the gap record's own
 * {@code onDelta} and whose {@code close()} joins the delivery thread. Each subscription is a generation
 * bound to an {@code epoch}; a recovery bumps the epoch, so every stale-generation callback (the trailing
 * onDelta, any late delivery) is fenced OFF rather than applied after the snapshot reset. The old
 * subscription is closed from the snapshot-completion thread (never the delivery thread, so no self-join),
 * and the snapshot request is time-bounded so a hung request can't freeze the table.
 *
 * <p><b>A recovery that fails is retried, and said</b> (#331, subscription-manager.md §Failure modes). From
 * the gap until a replacement generation is installed the feed reports the table {@code STALE} to its
 * status listener, overriding the source's own health; once a generation is installed it restores the
 * health the source last reported ({@code LIVE} if it never reported any). A recovery that cannot install
 * a generation (the transport refuses the subscription, or the recovery executor rejects the stage)
 * leaves the table {@code STALE} and is retried from a fresh snapshot after a capped exponential backoff,
 * for as long as the feed is open: a frozen table that heals itself once the transport accepts again is
 * the point, so there is no attempt limit that would leave it frozen. A failed SNAPSHOT is not such a
 * failure: the stream is resumed from its start, a generation is installed, and nothing is retried.
 */
final class SourceTableFeed implements AutoCloseable {

    /** The delay before the first retry of a failed recovery; each further failure doubles it. */
    static final long FIRST_RETRY_DELAY_MILLIS = 1_000;
    /** The longest delay between two retries of a failed recovery. */
    static final long MAX_RETRY_DELAY_MILLIS = 30_000;
    private static final Logger LOG = LoggerFactory.getLogger(SourceTableFeed.class);
    private static final long SNAPSHOT_TIMEOUT_SECONDS = 10;
    /** Recovery runs off the delivery thread (a daemon) — some transports complete requestSnapshot inline,
     *  and closing the old subscription there would self-join the very thread that reported the gap. The
     *  same thread TIMES the retries of a failed recovery, but does not run them (see the retry scheduler). */
    private static final ScheduledExecutorService DEFAULT_RECOVERY_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                final Thread thread = new Thread(runnable, "vtable-source-recovery");
                thread.setDaemon(true);
                return thread;
            });
    /** A retry runs recover(), whose requestSnapshot can block (Kafka: topic creation, a producer send bounded
     *  only by max.block.ms) — exactly while the broker is down, which is when retries happen. Run on the
     *  shared recovery thread, one feed's retry would queue every other feed's recovery behind it, so the
     *  shared thread only times it and each retry starts on a virtual thread of its own. */
    private static final RetryScheduler DEFAULT_RETRY_SCHEDULER = (task, delayMillis) -> {
        final var _ = DEFAULT_RECOVERY_EXECUTOR.schedule(
                () -> Thread.ofVirtual().name("vtable-source-recovery-retry").start(task),
                delayMillis, TimeUnit.MILLISECONDS);
    };

    private final Transport transport;
    private final String adapterGroup;
    private final String tableId;
    private final MaterializedTable target;
    private final Executor recoveryExecutor;
    private final RetryScheduler retryScheduler;
    // The current generation. A callback from a handler bound to a stale epoch is ignored — this fences the
    // old subscription's trailing/late deltas from applying after a recovery reset.
    private final AtomicLong epoch = new AtomicLong();
    // The current singleton-source lease epoch (issue #44) — DISTINCT from the generation `epoch` above.
    // A record below it is a superseded holder's straggler (fenced in the transport); a higher one is a
    // failover (onTakeover). Updated monotonically because subscribe() can briefly run two generations, so a
    // stale generation's lower takeover must never clobber a higher one. Seeds each (re)subscription's fence.
    private final AtomicLong leaseEpoch = new AtomicLong();
    private final AtomicBoolean recovering = new AtomicBoolean();
    // Consecutive recoveries that failed to install a generation; sets the next retry's delay.
    private final AtomicInteger failedRecoveries = new AtomicInteger();
    private volatile boolean closed;
    // Guarded by this; null before the first subscribe and after close.
    private @Nullable RecordSubscription subscription;

    /** Told when the source's health for this table changes, so it can reach live subscriptions. */
    private final BiConsumer<String, TableStatus> statusListener;
    // Serialises every call to the listener with the state it is decided from. The listener keeps only the
    // LAST status it is told, so two forwards racing (the source's on the delivery thread, the feed's own
    // on the recovery thread) must not reorder: a restore that read the old source health and forwarded it
    // after a newer one would leave the stale value standing. The listener hands off to a pool and never
    // calls back into this feed, so holding the lock across the call cannot deadlock. It can THROW (the
    // pool rejecting after shutdown), so every call goes through notifyListener, which contains it.
    private final Object statusLock = new Object();
    // Guarded by statusLock: the health the source last reported, or null if it has reported none.
    private @Nullable TableStatus sourceStatus;
    // Guarded by statusLock: true from a gap until a replacement generation is installed — the feed's own
    // STALE stands in for the source's health meanwhile.
    private boolean degraded;

    SourceTableFeed(final Transport busTransport, final String group, final String table,
            final MaterializedTable materializedTarget) {
        this(busTransport, group, table, materializedTarget, DEFAULT_RECOVERY_EXECUTOR);
    }

    /**
     * As above, but told when the source's health changes.
     *
     * <p>The listener exists because until now this class RECEIVED source health and logged it: the
     * adapter published it, the client decoded `TABLE_STATUS` and drove staleness UX from it, doc 08
     * documented the frame — and no server code ever sent one. A signal with a receiver, a codec
     * entry, a document and no sender looks exactly like a working feature from either end.
     */
    SourceTableFeed(final Transport busTransport, final String group, final String table,
            final MaterializedTable materializedTarget,
            final BiConsumer<String, TableStatus> onStatus) {
        this(busTransport, group, table, materializedTarget, DEFAULT_RECOVERY_EXECUTOR, onStatus);
    }

    /** Test/policy seam: run recovery on {@code executor} (production uses a shared off-delivery daemon). */
    SourceTableFeed(final Transport busTransport, final String group, final String table,
            final MaterializedTable materializedTarget, final Executor executor) {
        this(busTransport, group, table, materializedTarget, executor, (id, status) -> { });
    }

    SourceTableFeed(final Transport busTransport, final String group, final String table,
            final MaterializedTable materializedTarget, final Executor executor,
            final BiConsumer<String, TableStatus> onStatus) {
        this(busTransport, group, table, materializedTarget, executor, onStatus, DEFAULT_RETRY_SCHEDULER);
    }

    /** Test seam: also schedule the retries of a failed recovery on {@code retries}. */
    SourceTableFeed(final Transport busTransport, final String group, final String table,
            final MaterializedTable materializedTarget, final Executor executor,
            final BiConsumer<String, TableStatus> onStatus, final RetryScheduler retries) {
        this.retryScheduler = retries;
        this.statusListener = onStatus;
        this.transport = busTransport;
        this.adapterGroup = group;
        this.tableId = table;
        this.target = materializedTarget;
        this.recoveryExecutor = executor;
    }

    /** Begin draining the table's stream from the start (the demand-driven source replays catch-up). */
    void start() {
        subscribe(Map.of());
    }

    private void recover() {
        if (closed || !recovering.compareAndSet(false, true)) {
            // Closed, or a recovery is already running (the stale generation's further gaps are fenced anyway).
            return;
        }
        // Fence the current generation NOW, so the gap record's trailing onDelta (Kafka delivers onGap then
        // onDelta) and any other late delivery from the old subscription are ignored, not applied after the
        // snapshot. The old subscription is left running until the snapshot completes and is then closed off
        // the delivery thread (avoiding Kafka's self-join).
        epoch.incrementAndGet();
        // From here until a replacement generation is installed the table is not being kept current, and
        // clients are told so (subscription-manager.md: STALE, then fresh data). AFTER the epoch bump, so a
        // concurrent markRecovered from the previous recovery either sees the bump and stands down, or
        // forwards its restore first and is overwritten by this STALE (both hold statusLock).
        markDegraded("recovering after a gap");
        // The minimum lease epoch we will accept a snapshot from (issue #44 slice 3): a reply from a holder
        // whose tenure is below this is a superseded singleton's — fence it out and resume from the stream,
        // where its stragglers are already discarded by the record-level fence.
        final long expectedEpoch = leaseEpoch.get();
        requestSnapshot(expectedEpoch)
                .orTimeout(SNAPSHOT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                // On the recovery executor, NOT the delivery thread: some transports complete requestSnapshot
                // inline, and subscribe() closes the old subscription (which may join the delivery thread).
                // handleAsync, NOT whenCompleteAsync: the stage must complete with THIS action's outcome. With
                // whenComplete a failed snapshot — handled below by resuming the stream — still completed the
                // stage exceptionally, so `exceptionally` retried a recovery that had succeeded: a fresh
                // resubscribe-from-start every second, fencing the live generation each time (review r1).
                .handleAsync((response, error) -> {
                    if (closed) {
                        recovering.set(false);
                        return null;
                    }
                    Map<Integer, Long> watermark = Map.of();
                    try {
                        if (error != null) {
                            // No snapshot (source down / request timed out): resume the raw stream so the
                            // table keeps healing from live deltas rather than freezing.
                            LOG.warn("snapshot for {} failed; resuming the stream from start: {}",
                                    tableId, error.toString());
                        } else if (response.leaseEpoch() < expectedEpoch) {
                            // A superseded holder answered (its epoch < what we've already seen). Don't apply
                            // its rows; resume from the stream — the new owner's deltas heal the table.
                            LOG.warn("snapshot for {} came from a superseded holder (epoch {} < expected {});"
                                    + " resuming from stream", tableId, response.leaseEpoch(), expectedEpoch);
                        } else {
                            // Adopt the serving tenure's epoch BEFORE resubscribe seeds its fence, so the new
                            // owner's live deltas sit AT the expected epoch (not re-read as another takeover).
                            leaseEpoch.getAndUpdate(cur -> Math.max(cur, response.leaseEpoch()));
                            target.apply(new RecordDelta.Clear());
                            for (final TableRecord row : response.rows()) {
                                target.apply(new RecordDelta.Upsert(row.key(), row.fields()));
                            }
                            watermark = response.highWaterSeqByPartition();
                            LOG.info("re-snapshotted {} after a gap: {} rows, watermark {}, epoch {}",
                                    tableId, response.rows().size(), watermark, response.leaseEpoch());
                        }
                    } catch (final RuntimeException e) {
                        // A snapshot-apply failure (e.g. a view sink threw) must not wedge the feed with
                        // recovering stuck true and no live subscription — resume from the stream start.
                        LOG.warn("applying the snapshot for {} failed; resuming from start: {}",
                                tableId, e.toString());
                        watermark = Map.of();
                    }
                    // Clear BEFORE exposing the replacement subscription (an immediate gap on it — Kafka may
                    // deliver the gap record's onDelta right after resubscribe — then re-recovers rather than
                    // being single-flight-dropped), and ALWAYS: the catch above guarantees we reach here.
                    recovering.set(false);
                    final long installed = subscribe(watermark);
                    failedRecoveries.set(0);
                    markRecovered(installed);
                    return null;
                }, recoveryExecutor)
                // Only what the stage above cannot catch reaches here: a throw from subscribe() (the
                // transport refusing the fresh subscription), or the recovery executor rejecting the stage
                // so it never ran. Either way the epoch has already fenced the old subscription and no new
                // one is installed, so the table stops updating. It stays STALE, and the whole recovery is
                // retried after a backoff. `recovering` is cleared first, so the retry is not
                // single-flight-dropped.
                .exceptionally(failure -> {
                    recovering.set(false);
                    scheduleRetry(failure);
                    return null;
                });
    }

    /**
     * The snapshot request as a stage that always completes. A transport that THROWS rather than returning
     * a failed stage would otherwise escape recover() onto the delivery thread with {@code recovering} left
     * true and the old generation fenced: the table frozen, and every later gap single-flight-dropped.
     */
    private CompletableFuture<SnapshotResponse> requestSnapshot(final long expectedEpoch) {
        final CompletionStage<SnapshotResponse> stage;
        try {
            stage = transport.requestSnapshot(adapterGroup, tableId, new SnapshotRequest(expectedEpoch));
        } catch (final RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
        return stage.toCompletableFuture();
    }

    /** Retry a recovery that installed no generation, after a delay that doubles per consecutive failure. */
    private void scheduleRetry(final Throwable failure) {
        if (closed) {
            return;
        }
        final int attempt = failedRecoveries.incrementAndGet();
        final long delayMillis = retryDelayMillis(attempt);
        markDegraded("recovering after a gap failed; retrying");
        LOG.error("recovering {} after a gap failed (attempt {}); its stream is not live, retrying in {} ms: {}",
                tableId, attempt, delayMillis, failure.toString());
        try {
            retryScheduler.schedule(this::recover, delayMillis);
        } catch (final RuntimeException e) {
            // Nothing will retry it now; the table stays STALE, which is the truth.
            LOG.error("could not schedule the retry of {}'s recovery; it stays stale until a resubscribe: {}",
                    tableId, e.toString());
        }
    }

    /**
     * The delay before retry {@code attempt} (1-based): {@link #FIRST_RETRY_DELAY_MILLIS}, doubling, capped
     * at {@link #MAX_RETRY_DELAY_MILLIS}.
     */
    static long retryDelayMillis(final int attempt) {
        final int doublings = Math.min(Math.max(attempt - 1, 0), 30);
        return Math.min(FIRST_RETRY_DELAY_MILLIS << doublings, MAX_RETRY_DELAY_MILLIS);
    }

    /** Report the table STALE in place of the source's health, until {@link #markRecovered}. */
    private void markDegraded(final String detail) {
        synchronized (statusLock) {
            degraded = true;
            notifyListener(TableStatus.stale(detail));
        }
    }

    /**
     * Generation {@code installed} is live: hand the table back to the health the source last reported —
     * unless a newer recovery has started since (the epoch moved), whose STALE must stand.
     */
    private void markRecovered(final long installed) {
        synchronized (statusLock) {
            if (!degraded || installed != epoch.get()) {
                return;
            }
            degraded = false;
            notifyListener(sourceStatus != null ? sourceStatus : TableStatus.live());
        }
    }

    /**
     * Tell the listener, containing a throw. Recovery calls this between its single-flight claim and the
     * stage that clears it, so an escaping throw would leave the table frozen with no retry — the failure
     * this class exists to prevent. Caller holds statusLock.
     */
    private void notifyListener(final TableStatus status) {
        try {
            statusListener.accept(tableId, status);
        } catch (final RuntimeException e) {
            LOG.warn("reporting {} for {} failed: {}", status.state(), tableId, e.toString());
        }
    }

    /** The source reported health on the current generation: remember it, and forward it unless degraded. */
    private void onSourceStatus(final TableStatus status) {
        synchronized (statusLock) {
            sourceStatus = status;
            if (!degraded) {
                notifyListener(status);
            }
        }
    }

    /**
     * Subscribe a fresh generation from {@code watermark} and close the prior subscription (off-delivery).
     *
     * @return the generation installed, or {@code -1} if the feed is closed and nothing was installed
     */
    private synchronized long subscribe(final Map<Integer, Long> watermark) {
        if (closed) {
            return -1; // a concurrent close() won the race — do not (re-)install a subscription
        }
        final long generation = epoch.get();
        // Seed the fresh subscription's fence with the current lease epoch, so the (post-failover) new
        // holder's records are AT the expected epoch — not seen as a takeover again, which would loop.
        final RecordSubscription next =
                transport.subscribeRecords(tableId, watermark, leaseEpoch.get(), handler(generation));
        // Install the new generation BEFORE closing the old one. Closing first let a throwing close() skip
        // the assignment, leaving `next` live, delivering, and referenced by nothing, so close() could
        // never stop it.
        final RecordSubscription previous = subscription;
        subscription = next;
        if (previous != null) {
            try {
                previous.close();
            } catch (final RuntimeException e) {
                // Its generation is already fenced, so nothing it still delivers applies; the new one is live.
                LOG.warn("closing the superseded subscription of {} failed: {}", tableId, e.toString());
            }
        }
        return generation;
    }

    /** A record handler bound to {@code generation}; its callbacks are fenced once the epoch moves past it. */
    private RecordHandler handler(final long generation) {
        return new RecordHandler() {
            @Override
            public void onDelta(final int partition, final long seq, final long srcTimestampMicros,
                    final RecordDelta delta) {
                if (generation == epoch.get()) {
                    target.apply(delta);
                }
            }

            @Override
            public void onClear() {
                if (generation == epoch.get()) {
                    target.apply(new RecordDelta.Clear());
                }
            }

            @Override
            public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
                if (generation != epoch.get()) {
                    return; // a stale generation's gap — the current generation is already (re)established
                }
                LOG.warn("bus gap on {} partition {}: expected {} got {} — re-snapshotting",
                        tableId, partition, expectedSeq, gotSeq);
                recover();
            }

            @Override
            public void onTakeover(final long newEpoch) {
                if (generation != epoch.get()) {
                    return; // a stale generation's takeover — the current generation is already established
                }
                // Monotonic: two subscription generations can briefly overlap, so a lower epoch must not
                // clobber a higher one; only a genuinely higher epoch drives a recovery.
                final long prev = leaseEpoch.getAndUpdate(cur -> Math.max(cur, newEpoch));
                if (newEpoch <= prev) {
                    return;
                }
                LOG.warn("singleton takeover on {}: lease epoch {} → {} — re-snapshotting from the new holder",
                        tableId, prev, newEpoch);
                recover();
            }

            @Override
            public void onStatus(final TableStatus status) {
                if (generation != epoch.get()) {
                    // A superseded generation's health. Status carries no ordering of its own, so a late
                    // one from a replaced subscription is the health a client would end up believing.
                    return;
                }
                LOG.info("source status for {}: {}", tableId, status.state());
                // ...and FORWARD it. Until now this method logged and stopped: the adapter published
                // source health, the client decoded `TABLE_STATUS` and drove staleness UX from it, doc
                // 08 documented the frame — and no server code ever sent one. A signal with a
                // receiver, a codec entry, a document and no sender looks exactly like a working
                // feature from either end.
                onSourceStatus(status);
            }
        };
    }

    /** Runs {@code task} once, after {@code delayMillis}. */
    @FunctionalInterface
    interface RetryScheduler {
        /**
         * Schedule {@code task}.
         *
         * @param task the task
         * @param delayMillis how long to wait first
         * @throws RejectedExecutionException if the task cannot be scheduled
         */
        void schedule(Runnable task, long delayMillis);
    }

    @Override
    public void close() {
        closed = true;
        epoch.incrementAndGet(); // fence any in-flight generation so a late callback / recovery is a no-op
        synchronized (this) {
            if (subscription != null) {
                subscription.close();
                subscription = null;
            }
        }
    }
}
