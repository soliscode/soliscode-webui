/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host.ingest;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Token-bucket math: start-full burst, depletion, time-based refill, and the capacity ceiling. */
class TokenBucketTest {

    private final MutableClock clock = new MutableClock(Instant.EPOCH);

    @Test
    void startsFullThenDepletesThenRefills() {
        final TokenBucket bucket = new TokenBucket(10, 10, clock);   // 10/s, burst 10
        for (int i = 0; i < 10; i++) {
            assertTrue(bucket.tryAcquire(), "the bucket starts full (capacity tokens)");
        }
        assertFalse(bucket.tryAcquire(), "empty once the burst is spent");

        clock.advanceMillis(100);                                    // +0.1 s ⇒ +1 token at 10/s
        assertTrue(bucket.tryAcquire());
        assertFalse(bucket.tryAcquire());
    }

    @Test
    void refillIsCappedAtCapacity() {
        final TokenBucket bucket = new TokenBucket(10, 10, clock);
        for (int i = 0; i < 10; i++) {
            assertTrue(bucket.tryAcquire());
        }
        clock.advanceMillis(10_000);                                 // would add 100 tokens; capped at 10
        for (int i = 0; i < 10; i++) {
            assertTrue(bucket.tryAcquire());
        }
        assertFalse(bucket.tryAcquire());
    }

    @Test
    void rejectsNonPositiveRateOrCapacity() {
        assertThrows(IllegalArgumentException.class, () -> new TokenBucket(0, 10, clock));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucket(10, 0, clock));
    }
}
