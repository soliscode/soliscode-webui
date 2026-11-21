/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.conflation;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.view.ViewDelta;
import com.soliscode.webui.view.ViewDeltaSink;

/**
 * Per-connection keyed last-value conflation (ADR-0014, conflation-scheduler.md). Each subscription
 * absorbs its view-delta stream into per-key last-value state plus an insertion-ordered dirty set;
 * a flush emits the minimal net {@link ViewDelta} batch that carries every key's <em>latest</em>
 * value (and any net rank/total change) since the previous flush — converting update rate into
 * frame rate without ever dropping a key's final value (D2).
 *
 * <p>M1.5/M1.6 v1 keeps the contract correct with locks rather than the design's lock-free
 * single-producer "claim" hand-off; the per-view cadence timer wheel, frame size caps, ORDERED-class
 * FIFOs, and the lane-pressure degradation ladder are later milestones. Output frames ride
 * {@link Lane#DATA} via {@link LaneWriter} in the gateway (M1.7).
 *
 * <p><strong>Lock order (#245).</strong> Two locks, and the rule between them is what keeps this class
 * out of every caller's lock cycle:
 * <ul>
 *   <li>Each subscription's state is a <em>LEAF</em> lock: nothing outside this class is ever called
 *       while it is held. That matters because the view engine feeds {@link #acceptAll} while holding
 *       a <em>table</em> monitor ({@code ViewInstance} emits under {@code synchronized (table)}), so
 *       anything a state lock held would be reachable from every table's ingest. It once held the
 *       downstream delivery, which took the session's send lock, and that closed two cycles: the
 *       flush timer against a resume dropping the same subscription, and
 *       table &rarr; state &rarr; send lock &rarr; table.</li>
 *   <li>{@code flushLock}, one per scheduler, is held across {@link FlushSink#onFlush}. It serialises
 *       this scheduler's flushes and makes {@link #deregister} wait for an in-flight delivery, which is
 *       the guarantee callers rely on: once {@code deregister} returns, nothing more is delivered for
 *       that subscription. A caller holding a lock the sink takes must therefore take
 *       {@code flushLock} FIRST, via {@link #excludingFlushes}.</li>
 * </ul>
 * The sink is called holding {@code flushLock} only, so the order seen from outside is
 * <em>caller's locks &rarr; flushLock &rarr; sink's locks</em>, and a state lock never appears in it.
 */
public final class ConflationScheduler implements AutoCloseable {

    private static final Logger LOG = System.getLogger(ConflationScheduler.class.getName());

    private final FlushSink downstream;
    private final Map<Integer, SubState> subscriptions = new ConcurrentHashMap<>();
    // Held across delivery; see the class javadoc. Never taken under a state lock.
    private final Object flushLock = new Object();
    // The thread inside FlushSink#onFlush, guarded by flushLock. flushLock is a monitor, so it is
    // reentrant — which `deregister` needs (a resume holds it and drops) and a nested FLUSH must not
    // get: an inner flush would settle its newer snapshot first and the outer one would then overwrite
    // the client mirror with an older one, a lost value (D2). Unreachable today; refused, not assumed.
    private @Nullable Thread delivering;
    // Failures in the current streak, per subscription (#257). A failure that repeats does so on every
    // tick, so only the first of a streak is logged with its stack trace; success logs the recovery.
    // Guarded by flushLock: every read and write is under it, so a report cannot land on the NEXT
    // registration of a reused sub id (a re-SUBSCRIBE deregisters and registers the same id).
    private final Map<Integer, Integer> failureStreaks = new HashMap<>();
    private @Nullable ScheduledExecutorService timer;

    /**
     * Creates a scheduler with no subscriptions and no cadence timer; {@link #start} starts the timer.
     *
     * @param sink where each flushed batch is delivered, always called holding {@code flushLock}
     */
    public ConflationScheduler(final FlushSink sink) {
        this.downstream = Objects.requireNonNull(sink, "sink");
    }

    /**
     * Registers a subscription and returns the sink the view engine feeds (one per subscription).
     *
     * @param subId the client's subscription id; registering an id again replaces its state, and the
     *     previous registration's sink then feeds nothing that is ever flushed
     * @return the sink that absorbs this subscription's deltas until it is deregistered
     */
    public ViewDeltaSink register(final int subId) {
        final SubState state = new SubState();
        subscriptions.put(subId, state);
        return delta -> {
            synchronized (state) {
                if (state.active) {
                    state.accept(delta);
                }
            }
        };
    }

    /**
     * Stops a subscription. Waits for an in-flight delivery of it to finish, so once this returns no
     * further {@link FlushSink#onFlush} for {@code subId}'s current registration happens (a later
     * {@link #register} of the same id is a new subscription).
     *
     * @param subId the subscription to stop; an id that is not registered is a no-op
     */
    public void deregister(final int subId) {
        synchronized (flushLock) {
            failureStreaks.remove(subId);
            final SubState state = subscriptions.remove(subId);
            if (state != null) {
                synchronized (state) {
                    state.active = false;
                }
            }
        }
    }

    /**
     * Runs {@code body} with this scheduler's flushes excluded: none is in flight while it runs and
     * none starts until it returns. For a caller that must hold a lock the sink also takes (a session's
     * send lock) while it deregisters — taking {@code flushLock} first keeps the order
     * flushLock &rarr; sink's locks that every flush uses.
     *
     * @param body the work to run on the calling thread while flushes are excluded
     */
    public void excludingFlushes(final Runnable body) {
        synchronized (flushLock) {
            body.run();
        }
    }

    /**
     * Whether the current thread holds {@code flushLock} — for callers asserting their lock order.
     *
     * @return {@code true} if the calling thread holds {@code flushLock}
     */
    public boolean flushesHeldByCurrentThread() {
        return Thread.holdsLock(flushLock);
    }

    /**
     * Atomically accepts a batch of deltas for one subscription under a single lock, so a concurrent
     * flush cannot observe a partial batch (used to seed a subscription without interleaving).
     *
     * @param subId the subscription the deltas belong to; if it is not registered they are ignored
     * @param deltas the deltas to absorb, in order
     */
    public void acceptAll(final int subId, final List<ViewDelta> deltas) {
        final SubState state = subscriptions.get(subId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            if (state.active) {
                for (final ViewDelta delta : deltas) {
                    state.accept(delta);
                }
            }
        }
    }

    /**
     * Flushes one subscription's accumulated dirty state to the downstream sink. The client mirror
     * advances to what was SENT, and only after the delivery succeeds; a failed delivery puts the sent
     * keys back in the dirty set so the next flush resends their latest values (D2, no lost value).
     *
     * <p>The state lock is NOT held across delivery (see the class javadoc): the batch is computed
     * under it, delivered under {@code flushLock} alone, and settled under it again. A delta accepted
     * while the batch is in flight re-dirties its key, and the next flush diffs it against what was
     * actually sent, never against what was current when this one settled.
     *
     * <p>A {@link RuntimeException} from the sink is reported, not thrown; an {@link Error} from it
     * propagates after the claimed keys are restored.
     *
     * @param subId the subscription to flush; an unregistered or inactive one, or one with nothing dirty,
     *     is a no-op
     * @throws IllegalStateException if called from inside a delivery on this scheduler
     */
    public void flush(final int subId) {
        synchronized (flushLock) {
            if (delivering == Thread.currentThread()) {
                throw new IllegalStateException("flush re-entered from inside a delivery (sub " + subId + ")");
            }
            // Looked up and checked UNDER flushLock: a deregister that returned before this point has
            // already removed or deactivated it, which is what makes its guarantee hold.
            final SubState state = subscriptions.get(subId);
            if (state == null) {
                return;
            }
            final InFlight inFlight;
            synchronized (state) {
                if (!state.active) {
                    return;
                }
                inFlight = state.claim();
            }
            if (inFlight == null) {
                return;
            }
            boolean delivered = false;
            delivering = Thread.currentThread();
            try {
                downstream.onFlush(subId, inFlight.batch());
                delivered = true;
            } catch (final RuntimeException e) {
                reportFailure(subId, e);
            } finally {
                delivering = null;
                // In `finally`, not only after the catch: an Error escaping the sink must still put the
                // claimed keys back, or they would be neither sent nor dirty.
                synchronized (state) {
                    if (delivered) {
                        state.settle(inFlight);
                    } else {
                        state.restore(inFlight);
                    }
                }
            }
            if (delivered) {
                final Integer failed = failureStreaks.remove(subId);
                if (failed != null) {
                    LOG.log(Level.INFO, "conflation flush for sub " + subId + " recovered after " + failed
                            + " failed attempt(s)");
                }
            }
        }
    }

    /**
     * Flushes every subscription, one at a time; {@code flushLock} is released between them.
     *
     * <p>This is the cadence timer's task, and a periodic task that throws is CANCELLED for good: the
     * session would never flush on its cadence again, and nothing would say so (#257). So each
     * subscription is isolated and nothing escapes: an {@code Error} from the sink (which {@link #flush}
     * restores and rethrows for explicit callers), or anything thrown outside the sink, is reported and
     * that subscription is retried on the next tick while the others carry on.
     */
    public void flushAll() {
        for (final Integer subId : subscriptions.keySet()) {
            // flushLock across the flush AND its report (reentrant; `flush` takes it anyway): released
            // between them, a deregister + register of the same id could run in the gap and inherit this
            // failure. UNCOVERED by a test: the gap cannot be forced without a hook in production code.
            synchronized (flushLock) {
                try {
                    flush(subId);
                } catch (final Throwable t) {   // the timer must outlive any one subscription's failure
                    reportFailure(subId, t);
                }
            }
        }
    }

    /**
     * Logs the FIRST failure of a streak with its trace; later ones only count (see the field). Caller
     * holds flushLock. Never throws: it runs inside the timer's catch, where a throw (an OOM building
     * the message, a failing log backend) would cancel the timer after all.
     */
    private void reportFailure(final int subId, final Throwable t) {
        try {
            if (failureStreaks.merge(subId, 1, Integer::sum) == 1) {
                LOG.log(t instanceof Error ? Level.ERROR : Level.WARNING, "conflation flush failed for sub "
                        + subId + "; retrying every tick, further failures are not logged until it recovers", t);
            }
        } catch (final Throwable ignored) {   // see the javadoc: nothing may escape the timer task
            // Nothing safer to do: the next tick retries the subscription regardless.
        }
    }

    /** Whether {@code subId} is in a failure streak (for tests). */
    boolean failing(final int subId) {
        synchronized (flushLock) {
            return failureStreaks.containsKey(subId);
        }
    }

    /**
     * Starts a single global cadence timer flushing all subscriptions (v1; per-view wheel later).
     *
     * @param cadenceMillis the period between {@link #flushAll} runs, in milliseconds
     * @throws IllegalArgumentException if {@code cadenceMillis} is not positive
     * @throws IllegalStateException if the timer has already been started
     */
    public void start(final long cadenceMillis) {
        if (cadenceMillis <= 0) {
            throw new IllegalArgumentException("cadence must be positive");
        }
        if (timer != null) {
            throw new IllegalStateException("scheduler already started");
        }
        final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(runnable -> {
            final Thread thread = new Thread(runnable, "conflation-flush");
            thread.setDaemon(true);
            return thread;
        });
        this.timer = exec;
        // The future is not kept: close() stops the task with shutdownNow, and nothing can complete it
        // exceptionally, since flushAll catches every subscription's Throwable and reportFailure never throws.
        final var _ = exec.scheduleAtFixedRate(this::flushAll, cadenceMillis, cadenceMillis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }

    private static FieldMap changedFields(final FieldMap previous, final FieldMap current) {
        final FieldMap.Builder builder = FieldMap.builder();
        for (final String column : current.columns()) {
            final Object value = Objects.requireNonNull(current.get(column),
                    "a FieldMap holds no null values, and column comes from its own columns()");
            if (differs(previous.get(column), value)) {
                builder.put(column, value);
            }
        }
        return builder.build();
    }

    private static boolean differs(final @Nullable Object a, final Object b) {
        if (a instanceof final byte[] ba && b instanceof final byte[] bb) {
            return !Arrays.equals(ba, bb);
        }
        return !Objects.equals(a, b);
    }

    /**
     * One subscription's conflation state: {@code rows}/{@code ranks} mirror the engine's latest
     * view; {@code clientRows}/{@code clientRanks} mirror what the client last received. A flush
     * emits the diff for each dirty key, then advances the client mirror to match.
     */
    private static final class SubState {

        private final Map<RecordKey, FieldMap> rows = new HashMap<>();
        private final Map<RecordKey, Integer> ranks = new HashMap<>();
        private final Map<RecordKey, FieldMap> clientRows = new HashMap<>();
        private final Map<RecordKey, Integer> clientRanks = new HashMap<>();
        private final Set<RecordKey> dirty = new LinkedHashSet<>();
        private long total;
        private long clientTotal;
        private boolean clientTotalInit;
        private boolean active = true;

        void accept(final ViewDelta delta) {
            switch (delta) {
                case ViewDelta.Enter enter -> {
                    rows.put(enter.key(), enter.fields());
                    ranks.put(enter.key(), enter.rank());
                    dirty.add(enter.key());
                }
                case ViewDelta.Patch patch -> {
                    rows.merge(patch.key(), patch.changed(), FieldMap::merge);
                    ranks.put(patch.key(), patch.rank());
                    dirty.add(patch.key());
                }
                case ViewDelta.Leave leave -> {
                    rows.remove(leave.key());
                    ranks.remove(leave.key());
                    dirty.add(leave.key());
                }
                case ViewDelta.Move move -> {
                    ranks.put(move.key(), move.toRank());
                    dirty.add(move.key());
                }
                case ViewDelta.TotalRows totalRows -> total = totalRows.total();
            }
        }

        /**
         * Computes the net delta batch and CLAIMS it: the dirty keys move into the returned snapshot
         * (with each key's row and rank as sent, and the total), and the dirty set starts empty, so a
         * delta accepted during delivery is recorded as a fresh change. Null when there is nothing to send.
         */
        @Nullable InFlight claim() {
            final List<ViewDelta> out = new ArrayList<>();
            if (!clientTotalInit || clientTotal != total) {
                out.add(new ViewDelta.TotalRows(total));
            }
            for (final RecordKey key : dirty) {
                // No map here holds a null value, so a null row is an absent one.
                final FieldMap newFields = rows.get(key);
                final FieldMap oldFields = clientRows.get(key);
                if (newFields == null) {
                    if (oldFields != null) {
                        out.add(new ViewDelta.Leave(rankOf(clientRanks, key), key));
                    }
                } else if (oldFields == null) {
                    out.add(new ViewDelta.Enter(rankOf(ranks, key), key, newFields));
                } else {
                    final int newRank = rankOf(ranks, key);
                    final int oldRank = rankOf(clientRanks, key);
                    if (!oldFields.columns().equals(newFields.columns())) {
                        out.add(new ViewDelta.Enter(newRank, key, newFields));
                    } else {
                        if (oldRank != newRank) {
                            out.add(new ViewDelta.Move(oldRank, newRank, key));
                        }
                        if (!oldFields.equals(newFields)) {
                            out.add(new ViewDelta.Patch(newRank, key, changedFields(oldFields, newFields)));
                        }
                    }
                }
            }
            if (out.isEmpty()) {
                return null;
            }
            // What the client will hold for each claimed key once this batch lands: its row and rank
            // now, or absent. FieldMap is immutable, so holding the reference is holding the value.
            final Map<RecordKey, @Nullable Sent> sent = new LinkedHashMap<>();
            for (final RecordKey key : dirty) {
                final FieldMap row = rows.get(key);
                sent.put(key, row != null ? new Sent(row, rankOf(ranks, key)) : null);
            }
            dirty.clear();
            return new InFlight(out, sent, total);
        }

        /**
         * A held row's rank. Every write that puts a row (Enter, Patch; settle on the client side)
         * puts its rank beside it, and a Leave removes both, so a key with a row has a rank.
         */
        private static int rankOf(final Map<RecordKey, Integer> ranksByKey, final RecordKey key) {
            return Objects.requireNonNull(ranksByKey.get(key), "a key with a row has a rank");
        }

        /** The batch landed: the client mirror becomes what was SENT, not what is current now. */
        void settle(final InFlight inFlight) {
            for (final Map.Entry<RecordKey, @Nullable Sent> entry : inFlight.sent().entrySet()) {
                final Sent value = entry.getValue();
                if (value != null) {
                    clientRows.put(entry.getKey(), value.fields());
                    clientRanks.put(entry.getKey(), value.rank());
                } else {
                    clientRows.remove(entry.getKey());
                    clientRanks.remove(entry.getKey());
                }
            }
            clientTotal = inFlight.total();
            clientTotalInit = true;
        }

        /** The batch did not land: its keys are dirty again, ahead of any dirtied during delivery. */
        void restore(final InFlight inFlight) {
            final Set<RecordKey> merged = new LinkedHashSet<>(inFlight.sent().keySet());
            merged.addAll(dirty);
            dirty.clear();
            dirty.addAll(merged);
        }
    }

    /** One claimed batch: what was sent, and per key what the client holds if it lands (null = absent). */
    private record InFlight(List<ViewDelta> batch, Map<RecordKey, @Nullable Sent> sent, long total) { }

    /** A key's row and rank as sent. */
    private record Sent(FieldMap fields, int rank) { }
}
