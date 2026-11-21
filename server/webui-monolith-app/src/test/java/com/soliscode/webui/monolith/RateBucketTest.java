/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The session's per-frame-kind bucket: full at start, refilled at the rate, capped at the rate. */
class RateBucketTest {

    @Test
    void startsFullThenRefillsAtTheRateUpToItsCapacity() {
        final AtomicLong now = new AtomicLong();
        final RateBucket bucket = new RateBucket(() -> 2.0, now::get);
        assertTrue(bucket.tryTake());
        assertTrue(bucket.tryTake());
        assertFalse(bucket.tryTake(), "two per second, both spent");

        now.addAndGet(500_000_000L);
        assertTrue(bucket.tryTake(), "half a second refills one");
        assertFalse(bucket.tryTake());

        now.addAndGet(60_000_000_000L);
        assertTrue(bucket.tryTake());
        assertTrue(bucket.tryTake());
        assertFalse(bucket.tryTake(), "an idle minute refills to the rate, not beyond");
    }

    @Test
    void readsTheRateAtEveryCall() {
        final AtomicLong now = new AtomicLong();
        final double[] rate = {1.0};
        final RateBucket bucket = new RateBucket(() -> rate[0], now::get);
        assertTrue(bucket.tryTake());
        rate[0] = 4.0;
        now.addAndGet(500_000_000L);
        assertTrue(bucket.tryTake(), "the new rate refills two in half a second");
        assertTrue(bucket.tryTake());
        assertFalse(bucket.tryTake());
    }
}
