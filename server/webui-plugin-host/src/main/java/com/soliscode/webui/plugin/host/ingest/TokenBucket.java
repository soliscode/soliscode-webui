/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.time.Clock;

/**
 * A classic token bucket gating the absolute per-source publish rate (plugin-host.md §Inbound throttle):
 * tokens refill at {@code ratePerSec} up to {@code capacity} (the burst allowance), and each
 * {@link #tryAcquire()} consumes one if available. Time is read from an injected {@link Clock} at
 * millisecond resolution, so tests drive it deterministically with a hand-advanced clock.
 *
 * <p>Thread-safe: {@link #tryAcquire()} is synchronized (the throttle calls it from the ingest thread and
 * the drain tick).
 */
final class TokenBucket {

    private final double ratePerSec;
    private final double capacity;
    private final Clock clock;

    private double tokens;
    private long lastMillis;

    TokenBucket(final double tokensPerSec, final double burstCapacity, final Clock wallClock) {
        if (tokensPerSec <= 0) {
            throw new IllegalArgumentException("ratePerSec must be positive: " + tokensPerSec);
        }
        if (burstCapacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + burstCapacity);
        }
        this.ratePerSec = tokensPerSec;
        this.capacity = burstCapacity;
        this.clock = wallClock;
        this.tokens = burstCapacity;     // start full: an idle source may burst up to the cap once
        this.lastMillis = wallClock.millis();
    }

    /** Refill for elapsed time, then consume one token if available. */
    synchronized boolean tryAcquire() {
        final long now = clock.millis();
        final long elapsed = now - lastMillis;
        if (elapsed > 0) {
            tokens = Math.min(capacity, tokens + (elapsed / 1000.0) * ratePerSec);
            lastMillis = now;
        }
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return true;
        }
        return false;
    }
}
