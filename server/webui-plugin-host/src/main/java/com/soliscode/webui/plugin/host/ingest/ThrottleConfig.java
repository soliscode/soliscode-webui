/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.time.Duration;
import java.util.Objects;

/**
 * Per-source inbound-throttle policy, from metadata {@code inboundThrottle} (doc 07; plugin-host.md
 * §Inbound throttle). The host caps how fast a source pushes records onto the bus, protecting the bus
 * and cluster (C4) at the source before fan-out multiplies cost.
 *
 * <p>Two independent rate limits, each disabled when {@code 0}:
 * <ul>
 *   <li>{@code maxUpdatesPerSecPerKey} — the per-key publish rate (metadata's primary knob);</li>
 *   <li>{@code maxUpdatesPerSec} — an absolute per-source cap across all keys.</li>
 * </ul>
 * When an update exceeds either limit it is, per {@code coalesce}, either merged (last-value) into a
 * pending per-key entry that a drain tick ({@code drainInterval}, default 100 ms) flushes, or
 * dropped-counted ({@code coalesce=false} — an explicit metadata choice, never silent).
 *
 * @param maxUpdatesPerSecPerKey per-key rate limit (updates/sec); {@code 0} = unlimited
 * @param maxUpdatesPerSec       absolute per-source rate limit (updates/sec); {@code 0} = unlimited
 * @param coalesce               merge over-rate updates (true) vs. drop-count them (false)
 * @param drainInterval          how often coalesced updates flush; must be positive
 */
public record ThrottleConfig(int maxUpdatesPerSecPerKey, int maxUpdatesPerSec, boolean coalesce,
        Duration drainInterval) {

    /** Default coalescing drain cadence (plugin-host.md §Inbound throttle). */
    public static final Duration DEFAULT_DRAIN_INTERVAL = Duration.ofMillis(100);

    /**
     * Validates the policy.
     *
     * @throws IllegalArgumentException when either rate is negative or {@code drainInterval} is not positive
     */
    public ThrottleConfig {
        Objects.requireNonNull(drainInterval, "drainInterval");
        if (maxUpdatesPerSecPerKey < 0) {
            throw new IllegalArgumentException("maxUpdatesPerSecPerKey must be >= 0: " + maxUpdatesPerSecPerKey);
        }
        if (maxUpdatesPerSec < 0) {
            throw new IllegalArgumentException("maxUpdatesPerSec must be >= 0: " + maxUpdatesPerSec);
        }
        if (drainInterval.isNegative() || drainInterval.isZero()) {
            throw new IllegalArgumentException("drainInterval must be positive: " + drainInterval);
        }
    }

    /**
     * No throttling — every update publishes immediately. The default for a source without a policy.
     *
     * @return a policy with both limits off
     */
    public static ThrottleConfig unlimited() {
        return new ThrottleConfig(0, 0, true, DEFAULT_DRAIN_INTERVAL);
    }

    /**
     * The metadata shape: a per-key rate with the coalesce/drop choice, default drain cadence.
     *
     * @param maxUpdatesPerSecPerKey per-key rate limit (updates/sec); {@code 0} = unlimited
     * @param coalesce               merge over-rate updates (true) vs. drop-count them (false)
     * @return a policy with no absolute per-source cap and the {@link #DEFAULT_DRAIN_INTERVAL}
     * @throws IllegalArgumentException when {@code maxUpdatesPerSecPerKey} is negative
     */
    public static ThrottleConfig perKey(final int maxUpdatesPerSecPerKey, final boolean coalesce) {
        return new ThrottleConfig(maxUpdatesPerSecPerKey, 0, coalesce, DEFAULT_DRAIN_INTERVAL);
    }

    /**
     * Whether either rate limit is active; when false the host skips the throttle stage entirely.
     *
     * @return true when either limit is above {@code 0}
     */
    public boolean enabled() {
        return maxUpdatesPerSecPerKey > 0 || maxUpdatesPerSec > 0;
    }
}
