/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.time.Clock;
import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.datasource.spi.SubscriptionListener;

/**
 * Per-source inbound throttle (plugin-host.md §Inbound throttle): owns the source-wide
 * {@link TokenBucket} (the absolute per-source cap) and {@link ThrottleMetrics}, both shared across the
 * source's tables, and mints a {@link ThrottlingListener} per table subscription. Constructed once per
 * source from its {@link ThrottleConfig}; only when {@code config.enabled()}.
 *
 * <p>Aggregate model: the per-key limit bounds the steady-state source rate to
 * {@code maxUpdatesPerSecPerKey × (active keys)} — the doc's "rate = maxUpdatesPerSecPerKey ×
 * active-key estimate" — without a single shared bucket, and with exact per-key fairness. The shared
 * {@link TokenBucket} (configured via {@code maxUpdatesPerSec}) is the explicit absolute cap and the only
 * thing that bounds a <em>burst of many distinct new keys</em> (each new key's first update would
 * otherwise publish immediately); operators wanting hard aggregate/burst protection set it.
 */
public final class SourceThrottle {

    private final ThrottleConfig config;
    private final Clock clock;
    private final @Nullable TokenBucket sourceBucket;     // null when no absolute per-source cap is configured
    private final ThrottleMetrics metrics = new ThrottleMetrics();

    /**
     * A throttle for one source; the absolute cap's bucket exists only when {@code maxUpdatesPerSec > 0},
     * with a one-second burst allowance.
     *
     * @param throttleConfig the source's policy
     * @param wallClock      the clock the buckets and per-key intervals read
     */
    public SourceThrottle(final ThrottleConfig throttleConfig, final Clock wallClock) {
        this.config = Objects.requireNonNull(throttleConfig, "config");
        this.clock = Objects.requireNonNull(wallClock, "clock");
        // Absolute per-source cap: rate = maxUpdatesPerSec, with a one-second burst allowance.
        this.sourceBucket = throttleConfig.maxUpdatesPerSec() > 0
                ? new TokenBucket(throttleConfig.maxUpdatesPerSec(), throttleConfig.maxUpdatesPerSec(), wallClock)
                : null;
    }

    /**
     * A throttling listener wrapping {@code downstream} (the table's ingest bridge). Not yet started.
     *
     * @param downstream the listener admitted updates are passed to
     * @return a listener sharing this source's absolute cap and metrics; call
     *         {@link ThrottlingListener#start} to run its drain
     */
    public ThrottlingListener newListener(final SubscriptionListener downstream) {
        return new ThrottlingListener(downstream, config, sourceBucket, metrics, clock);
    }

    /**
     * Running coalesced/dropped totals for this source (for metrics + tests).
     *
     * @return the counters shared by every listener this throttle minted
     */
    public ThrottleMetrics metrics() {
        return metrics;
    }
}
