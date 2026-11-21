/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/**
 * A session's per-frame-kind token bucket (SUBSCRIBE, REFRESH, ACTION_PARAMS_GET): capacity and refill
 * rate are both the rate, read at every call so a changed limit applies to the next frame. It starts full.
 *
 * <p>Not thread-safe, by design: each bucket is touched only from its session's single-threaded message
 * path. Distinct from the plugin host's {@code TokenBucket}, which is shared across threads and has a
 * separate burst capacity.
 */
final class RateBucket {

    private final DoubleSupplier rate;
    private final LongSupplier nanos;
    private double tokens;
    private long lastNanos;

    RateBucket(final DoubleSupplier perSecond) {
        this(perSecond, System::nanoTime);
    }

    /** With the clock a test drives. */
    RateBucket(final DoubleSupplier perSecond, final LongSupplier nanoClock) {
        this.rate = perSecond;
        this.nanos = nanoClock;
        this.tokens = perSecond.getAsDouble();
        this.lastNanos = nanoClock.getAsLong();
    }

    /** Refill for the time since the last call, then take one token if there is one. */
    boolean tryTake() {
        final double perSecond = rate.getAsDouble();
        final long now = nanos.getAsLong();
        tokens = Math.min(perSecond, tokens + (now - lastNanos) / 1e9 * perSecond);
        lastNanos = now;
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return true;
        }
        return false;
    }
}
