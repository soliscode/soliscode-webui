package com.soliscode.webui.conflation;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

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
 * <p>M1.5/M1.6 v1 keeps the contract correct with a per-subscription lock on the
 * accept/flush boundary; the design's lock-free single-producer "claim" hand-off, per-view cadence
 * timer wheel, frame size caps, ORDERED-class FIFOs, and the lane-pressure degradation ladder are
 * later milestones. Output frames ride {@link Lane#DATA} via {@link LaneWriter} in the gateway
 * (M1.7).
 */
public final class ConflationScheduler implements AutoCloseable {

    private static final Logger LOG = System.getLogger(ConflationScheduler.class.getName());

    private final FlushSink downstream;
    private final Map<Integer, SubState> subscriptions = new ConcurrentHashMap<>();
    private ScheduledExecutorService timer;

    public ConflationScheduler(final FlushSink sink) {
        this.downstream = Objects.requireNonNull(sink, "sink");
    }

    /** Registers a subscription and returns the sink the view engine feeds (one per subscription). */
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

    public void deregister(final int subId) {
        final SubState state = subscriptions.remove(subId);
        if (state != null) {
            synchronized (state) {
                state.active = false;
            }
        }
    }

    /**
     * Atomically accepts a batch of deltas for one subscription under a single lock, so a concurrent
     * flush cannot observe a partial batch (used to seed a subscription without interleaving).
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
     * is advanced (and the dirty set cleared) <em>only after</em> the downstream delivery succeeds —
     * a failed flush retains the dirty state so the next flush resends the latest values (D2; no
     * lost value). The lock is held across delivery in v1 (the lock-free claim hand-off is deferred).
     */
    public void flush(final int subId) {
        final SubState state = subscriptions.get(subId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            if (!state.active) {
                return;
            }
            final List<ViewDelta> batch = state.computeBatch();
            if (batch.isEmpty()) {
                return;
            }
            try {
                downstream.onFlush(subId, batch);
            } catch (final RuntimeException e) {
                // Delivery failed: do not commit — the dirty state is retained and retried (D2).
                LOG.log(Level.WARNING, "conflation flush sink failed for sub " + subId + "; will retry", e);
                return;
            }
            state.commit();
        }
    }

    public void flushAll() {
        for (final Integer subId : subscriptions.keySet()) {
            flush(subId);
        }
    }

    /** Starts a single global cadence timer flushing all subscriptions (v1; per-view wheel later). */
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
        exec.scheduleAtFixedRate(this::flushAll, cadenceMillis, cadenceMillis, TimeUnit.MILLISECONDS);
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
            if (differs(previous.get(column), current.get(column))) {
                builder.put(column, current.get(column));
            }
        }
        return builder.build();
    }

    private static boolean differs(final Object a, final Object b) {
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

        /** Computes the net delta batch without mutating the client mirror (idempotent until commit). */
        List<ViewDelta> computeBatch() {
            final List<ViewDelta> out = new ArrayList<>();
            if (!clientTotalInit || clientTotal != total) {
                out.add(new ViewDelta.TotalRows(total));
            }
            for (final RecordKey key : dirty) {
                final boolean onClient = clientRows.containsKey(key);
                final boolean present = rows.containsKey(key);
                if (!onClient && present) {
                    out.add(new ViewDelta.Enter(ranks.get(key), key, rows.get(key)));
                } else if (onClient && !present) {
                    out.add(new ViewDelta.Leave(clientRanks.get(key), key));
                } else if (onClient) {
                    final int newRank = ranks.get(key);
                    final int oldRank = clientRanks.get(key);
                    final FieldMap newFields = rows.get(key);
                    final FieldMap oldFields = clientRows.get(key);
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
            return out;
        }

        /** Advances the client mirror to the engine mirror for all dirty keys, then clears dirty. */
        void commit() {
            for (final RecordKey key : dirty) {
                if (rows.containsKey(key)) {
                    clientRows.put(key, rows.get(key));
                    clientRanks.put(key, ranks.get(key));
                } else {
                    clientRows.remove(key);
                    clientRanks.remove(key);
                }
            }
            clientTotal = total;
            clientTotalInit = true;
            dirty.clear();
        }
    }
}
