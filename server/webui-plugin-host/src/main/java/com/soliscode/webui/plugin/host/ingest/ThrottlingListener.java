/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.time.Clock;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.ScheduledHandle;
import com.soliscode.webui.datasource.spi.Scheduler;
import com.soliscode.webui.datasource.spi.SubscriptionListener;

/**
 * The inbound-throttle stage (plugin-host.md §Inbound throttle): a {@link SubscriptionListener} decorator
 * in front of the {@link SourceIngestBridge}. Each keyed update either publishes immediately (when within
 * the per-key rate and the per-source token budget), merges last-value into a pending per-key entry that
 * the drain tick flushes (when {@code coalesce}), or is dropped-counted (when {@code coalesce=false}).
 * {@code onClear} is a barrier: it drops all pending and forwards the reset.
 *
 * <p>Rate model: per-key rate is enforced by a minimum inter-publish interval per key; the absolute
 * per-source cap by a shared {@link TokenBucket}. <em>Both</em> the immediate path and the drain go
 * through {@link #admits}, so the drain never lets a coalesced key exceed its per-key rate or the source
 * cap — it just retries a still-saturated key on the next tick (last value preserved meanwhile).
 *
 * <p>One listener wraps one per-activation bridge. {@link #close()} cancels the drain and abandons the
 * pending buffer — so a deactivated instance's coalesced-but-unpublished updates are dropped (fenced),
 * never flushed over a fresh instance. The token bucket and {@link ThrottleMetrics} are per-source and
 * outlive activations. Thread-safe: all state is guarded by {@code lock}, which serializes ingest calls
 * with the drain.
 */
public final class ThrottlingListener implements SubscriptionListener, AutoCloseable {

    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private final SubscriptionListener downstream;
    private final ThrottleConfig config;
    private final @Nullable TokenBucket sourceBucket;     // null when no absolute per-source cap is set
    private final ThrottleMetrics metrics;
    private final Clock clock;
    private final long perKeyIntervalNanos;     // 0 when no per-key rate is set

    private final Object lock = new Object();
    private final Map<RecordKey, RecordDelta> pending = new LinkedHashMap<>();
    // Last publish time (nanos) per key, tracked only when a per-key rate applies; pruned in the drain.
    private final Map<RecordKey, Long> lastPublishNanos = new LinkedHashMap<>();

    private volatile @Nullable ScheduledHandle drain;   // null until a coalescing start()
    private boolean closed;

    /**
     * Throttles what reaches {@code downstreamListener}, by the table's config and the source's bucket.
     *
     * @param downstreamListener where the throttled deltas go
     * @param throttleConfig     the per-table throttle settings
     * @param bucket             the per-source token bucket, or null when no absolute per-source cap is
     *                           configured
     * @param throttleMetrics    where drops and coalescing are counted
     * @param wallClock          the clock the per-key intervals are measured on
     */
    public ThrottlingListener(final SubscriptionListener downstreamListener, final ThrottleConfig throttleConfig,
            final @Nullable TokenBucket bucket, final ThrottleMetrics throttleMetrics, final Clock wallClock) {
        this.downstream = Objects.requireNonNull(downstreamListener, "downstream");
        this.config = Objects.requireNonNull(throttleConfig, "config");
        this.sourceBucket = bucket;
        this.metrics = Objects.requireNonNull(throttleMetrics, "metrics");
        this.clock = Objects.requireNonNull(wallClock, "clock");
        // Nanosecond interval so the per-key rate stays accurate at any rate (ms flooring would, e.g., let
        // 600/s through at 1000/s and clamp 500_000/s to 1000/s).
        this.perKeyIntervalNanos = throttleConfig.maxUpdatesPerSecPerKey() > 0
                ? Math.max(1L, NANOS_PER_SECOND / throttleConfig.maxUpdatesPerSecPerKey())
                : 0L;
    }

    /**
     * Start the coalescing drain on {@code scheduler}. No drain when {@code coalesce=false} (nothing buffers).
     *
     * @param scheduler the source's scheduler, which runs a drain tick every {@code drainInterval}
     */
    public void start(final Scheduler scheduler) {
        if (config.coalesce()) {
            drain = scheduler.scheduleAtFixedRate(this::drainTick, config.drainInterval(), config.drainInterval());
        }
    }

    @Override
    public void onRecord(final RecordKey key, final FieldMap fields) {
        offer(key, new RecordDelta.Upsert(key, fields));
    }

    @Override
    public void onPatch(final RecordKey key, final FieldMap changed) {
        offer(key, new RecordDelta.Patch(key, changed));
    }

    @Override
    public void onDelete(final RecordKey key) {
        offer(key, new RecordDelta.Delete(key));
    }

    @Override
    public void onClear() {
        synchronized (lock) {
            // Barrier: pre-reset updates are moot, so drop the buffer rather than flush it, then reset.
            pending.clear();
            lastPublishNanos.clear();
            downstream.onClear();
        }
    }

    @Override
    public void close() {
        final ScheduledHandle handle = drain;
        if (handle != null) {
            handle.cancel();
        }
        synchronized (lock) {
            closed = true;
            pending.clear();   // fence: a leaving instance's unpublished updates are abandoned, never flushed
        }
    }

    private void offer(final RecordKey key, final RecordDelta delta) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            final long now = nowNanos();
            // Fairness under an absolute source cap: once any key is waiting, new updates queue too, so the
            // shared token budget is dispensed FIFO by the drain rather than letting a hot key monopolize it
            // and starve a quiet key's last value. (Per-key-only sources have no shared budget to contend
            // for, so each key stays independent — no queueing.)
            final boolean queueForFairness = sourceBucket != null && config.coalesce() && !pending.isEmpty();
            if (!queueForFairness && admits(key, now)) {
                publishAndStamp(key, delta, now);
            } else if (config.coalesce()) {
                pending.merge(key, delta, ThrottlingListener::coalesce);
                metrics.recordCoalesced();
            } else {
                metrics.recordDropped();
            }
        }
    }

    /** Flush every pending key whose rate now admits it; keep the rest (still saturated) for a later tick. */
    private void drainTick() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            final long now = nowNanos();
            pruneStalePerKeyStamps(now);
            final Iterator<Map.Entry<RecordKey, RecordDelta>> it = pending.entrySet().iterator();
            while (it.hasNext()) {
                final Map.Entry<RecordKey, RecordDelta> entry = it.next();
                if (admits(entry.getKey(), now)) {
                    publishAndStamp(entry.getKey(), entry.getValue(), now);
                    it.remove();
                }
            }
        }
    }

    // Caller holds lock. Per-key interval first (so we never spend a source token on a key we'd shelve),
    // then the absolute per-source token. Short-circuit keeps the token unconsumed when the key is capped.
    private boolean admits(final RecordKey key, final long now) {
        return perKeyAdmits(key, now) && (sourceBucket == null || sourceBucket.tryAcquire());
    }

    private boolean perKeyAdmits(final RecordKey key, final long now) {
        if (perKeyIntervalNanos == 0) {
            return true;
        }
        final Long last = lastPublishNanos.get(key);
        return last == null || (now - last) >= perKeyIntervalNanos;
    }

    private void publishAndStamp(final RecordKey key, final RecordDelta delta, final long now) {
        publish(delta);
        if (perKeyIntervalNanos > 0) {     // only the per-key limiter consults these stamps
            lastPublishNanos.put(key, now);
        }
    }

    // Drop per-key stamps that no longer affect admission (older than one interval) and aren't pending, so
    // the map stays bounded by the actively-updating key set rather than every key ever seen.
    private void pruneStalePerKeyStamps(final long now) {
        if (perKeyIntervalNanos == 0) {
            return;
        }
        lastPublishNanos.entrySet().removeIf(e ->
                (now - e.getValue()) >= perKeyIntervalNanos && !pending.containsKey(e.getKey()));
    }

    private long nowNanos() {
        final var instant = clock.instant();
        return instant.getEpochSecond() * NANOS_PER_SECOND + instant.getNano();
    }

    private void publish(final RecordDelta delta) {
        switch (delta) {
            case RecordDelta.Upsert upsert -> downstream.onRecord(upsert.key(), upsert.fields());
            case RecordDelta.Patch patch -> downstream.onPatch(patch.key(), patch.changed());
            case RecordDelta.Delete delete -> downstream.onDelete(delete.key());
            case RecordDelta.Clear ignored -> downstream.onClear();
        }
    }

    /** Merge a newer delta onto the pending one for a key (last-value): the latest full row/delete wins. */
    static RecordDelta coalesce(final RecordDelta existing, final RecordDelta incoming) {
        return switch (incoming) {
            case RecordDelta.Upsert upsert -> upsert;       // a full row supersedes whatever was pending
            case RecordDelta.Delete delete -> delete;       // a delete supersedes whatever was pending
            case RecordDelta.Patch patch -> switch (existing) {
                case RecordDelta.Upsert eu -> new RecordDelta.Upsert(eu.key(), eu.fields().merge(patch.changed()));
                case RecordDelta.Patch ep -> new RecordDelta.Patch(ep.key(), ep.changed().merge(patch.changed()));
                // Patch after a pending delete: the row was being removed, so the patch starts a fresh row
                // (an Upsert of just these fields) rather than merging onto stale pre-delete columns.
                case RecordDelta.Delete ed -> new RecordDelta.Upsert(ed.key(), patch.changed());
                case RecordDelta.Clear ignored -> patch;
            };
            case RecordDelta.Clear clear -> clear;          // not expected per-key (Clear is a barrier)
        };
    }
}
