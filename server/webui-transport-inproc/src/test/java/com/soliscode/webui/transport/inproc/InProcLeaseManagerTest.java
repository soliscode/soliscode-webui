/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.inproc;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.transport.spi.SourceLease;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Adapter-group lease: single-holder election, renewal, TTL-expiry takeover, clean step-down, fencing epoch. */
class InProcLeaseManagerTest {

    private static final String SOURCE = "src.orders";
    private static final Duration TTL = Duration.ofMillis(300);

    private final MutableClock clock = new MutableClock(Instant.EPOCH);
    private final InProcLeaseManager manager = new InProcLeaseManager(clock, TTL);

    @Test
    void oneMemberAcquiresAndTheOtherStandsBy() {
        final SourceLease a = manager.lease(SOURCE, "a");
        final SourceLease b = manager.lease(SOURCE, "b");

        assertTrue(a.tryAcquireOrRenew());
        assertTrue(a.isHeld());
        assertFalse(b.tryAcquireOrRenew(), "a live holder blocks the standby");
        assertFalse(b.isHeld());
    }

    @Test
    void renewalKeepsTheSameEpoch() {
        final SourceLease a = manager.lease(SOURCE, "a");
        a.tryAcquireOrRenew();
        final long epoch = a.epoch();

        clock.advanceMillis(100);                 // within the TTL
        assertTrue(a.tryAcquireOrRenew());
        assertEquals(epoch, a.epoch(), "renewing the same tenure does not bump the fencing epoch");
    }

    @Test
    void aStandbyTakesOverAfterTheHolderLapsesAndTheEpochAdvances() {
        final SourceLease a = manager.lease(SOURCE, "a");
        final SourceLease b = manager.lease(SOURCE, "b");
        assertTrue(a.tryAcquireOrRenew());
        final long aEpoch = a.epoch();

        clock.advanceMillis(TTL.toMillis() + 1);  // a goes silent (crash): its lease expires
        assertTrue(b.tryAcquireOrRenew(), "the standby acquires the expired lease");
        assertTrue(b.epoch() > aEpoch, "a takeover advances the fencing epoch");

        assertFalse(a.tryAcquireOrRenew(), "the lapsed former holder cannot reclaim a live lease");
    }

    @Test
    void closeReleasesImmediatelyForACleanStepDown() {
        final SourceLease a = manager.lease(SOURCE, "a");
        final SourceLease b = manager.lease(SOURCE, "b");
        assertTrue(a.tryAcquireOrRenew());

        a.close();                                // graceful step-down, no waiting for the TTL
        assertTrue(b.tryAcquireOrRenew(), "a released lease is immediately acquirable");
        assertFalse(a.isHeld());
    }

    @Test
    void aFreshAcquisitionAfterCleanStepDownAdvancesTheEpoch() {
        final SourceLease a = manager.lease(SOURCE, "a");
        final SourceLease b = manager.lease(SOURCE, "b");
        assertTrue(a.tryAcquireOrRenew());
        final long aEpoch = a.epoch();

        a.close();                                // clean step-down removes the live holding
        assertTrue(b.tryAcquireOrRenew());
        assertTrue(b.epoch() > aEpoch, "fencing token must advance even after a clean step-down (no reuse)");
    }

    @Test
    void rejectsNonPositiveOrSubMillisecondTtl() {
        assertThrows(IllegalArgumentException.class, () -> new InProcLeaseManager(clock, Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> new InProcLeaseManager(clock, Duration.ofNanos(1)));
    }
}
