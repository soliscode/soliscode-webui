/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.transport.spi.SourceLease;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Kafka adapter-group lease over a real broker (issue #44): two independent transports sharing the
 * {@code swp.lock} topic — as two adapter processes would — elect exactly one active member, advance the
 * fencing epoch on takeover, release cleanly, and let a freshly-started transport recover the live holder
 * by replaying the log. Short TTL keeps the expiry-driven cases quick.
 */
@Tag("integration")
class KafkaLeaseTest {

    private static final Duration TTL = Duration.ofSeconds(2);
    private static final String SOURCE = "src.singleton";

    private final String namespace = "ns" + UUID.randomUUID().toString().replace("-", "");

    private KafkaTransport transport() {
        return new KafkaTransport(KafkaTestBroker.bootstrapServers(), namespace, TTL);
    }

    @Test
    void electsExactlyOneHolderRejectsContendersAndSetsTheEpoch() {
        try (KafkaTransport a = transport(); KafkaTransport b = transport()) {
            final SourceLease leaseA = a.leaseManager().lease(SOURCE, "member-A");
            final SourceLease leaseB = b.leaseManager().lease(SOURCE, "member-B");

            assertTrue(leaseA.tryAcquireOrRenew(), "the first member acquires the free lease");
            assertEquals(1L, leaseA.epoch(), "epoch = acquisition offset (0) + 1");
            assertFalse(leaseB.tryAcquireOrRenew(), "a contender cannot steal A's live lease");
            assertFalse(leaseB.isHeld());

            assertTrue(leaseA.tryAcquireOrRenew(), "A renews and keeps holding");
            assertEquals(1L, leaseA.epoch(), "renewal keeps the epoch");
        }
    }

    @Test
    void advancesTheEpochOnTakeoverAfterTheTtlLapses() {
        try (KafkaTransport a = transport(); KafkaTransport b = transport()) {
            final SourceLease leaseA = a.leaseManager().lease(SOURCE, "member-A");
            final SourceLease leaseB = b.leaseManager().lease(SOURCE, "member-B");
            assertTrue(leaseA.tryAcquireOrRenew());
            final long epochA = leaseA.epoch();

            // A stops heartbeating (a crash); after the TTL a standby takes over with a HIGHER epoch.
            park(TTL.toMillis() + 750L);
            assertTrue(leaseB.tryAcquireOrRenew(), "the standby acquires the expired lease");
            assertTrue(leaseB.epoch() > epochA, "takeover advances the fencing epoch (" + leaseB.epoch()
                    + " > " + epochA + ")");
            assertFalse(leaseA.tryAcquireOrRenew(), "the old holder can no longer renew — B holds");
        }
    }

    @Test
    void releasesOnCloseSoAStandbyAcquiresWithoutWaitingTheTtl() {
        try (KafkaTransport a = transport(); KafkaTransport b = transport()) {
            final SourceLease leaseA = a.leaseManager().lease(SOURCE, "member-A");
            final SourceLease leaseB = b.leaseManager().lease(SOURCE, "member-B");
            assertTrue(leaseA.tryAcquireOrRenew());

            leaseA.close(); // graceful step-down: publishes RELEASE
            // No TTL wait — B acquires as soon as it observes the release.
            assertTrue(awaitAcquire(leaseB), "the standby acquires immediately after a clean release");
            assertTrue(leaseB.epoch() > 1L, "the re-acquisition is a fresh tenure with a higher epoch");
        }
    }

    @Test
    void aFreshTransportRecoversTheLiveHolderByReplay() {
        try (KafkaTransport a = transport()) {
            final SourceLease leaseA = a.leaseManager().lease(SOURCE, "member-A");
            assertTrue(leaseA.tryAcquireOrRenew());
            leaseA.tryAcquireOrRenew(); // a renewal, so the tenure is fresh in the log

            // A brand-new transport (a just-started adapter) replays swp.lock from the beginning and must see
            // A as the live holder — so its own member does NOT wrongly steal the lease.
            try (KafkaTransport late = transport()) {
                final SourceLease leaseC = late.leaseManager().lease(SOURCE, "member-C");
                assertFalse(leaseC.tryAcquireOrRenew(), "a late-joining member observes A's live tenure");
                assertFalse(leaseC.isHeld());
            }
        }
    }

    /**
     * A handle outlives its manager: once the transport is closed, the handle neither acquires nor claims
     * to hold, even though its tenure is still live in the log. This pins the outcome, not the handle's
     * own closed check: {@code append} refuses a closed manager too, and {@code close} drops the producer,
     * so dropping the handle's check alone survives.
     */
    @Test
    void aHandleOfAClosedManagerNeitherAcquiresNorHolds() {
        final SourceLease lease;
        try (KafkaTransport a = transport()) {
            lease = a.leaseManager().lease(SOURCE, "member-A");
            assertTrue(lease.tryAcquireOrRenew(), "precondition: A holds while its transport is open");
        }
        assertFalse(lease.tryAcquireOrRenew(), "a closed manager's handle cannot renew");
        assertFalse(lease.isHeld(), "and does not claim to hold");
    }

    /**
     * Liveness is judged AFTER the read-back: a lease that has lapsed by the time the round trip returns is
     * not reported held, though the member's own acquire was folded. Modelled with a wall clock that leaps
     * past the TTL between the pre-send look and the post-read-back look. Mutation: report the pre-send
     * judgement → true.
     */
    @Test
    void aLeaseThatLapsesDuringTheReadBackIsNotReportedHeld() {
        final AtomicInteger reads = new AtomicInteger();
        final Clock leaping = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(final ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                // The first read is the pre-send look; every later one is a TTL and more on.
                final long skew = reads.getAndIncrement() == 0 ? 0L : 10 * TTL.toMillis();
                return Instant.now().plusMillis(skew);
            }
        };
        try (Admin admin = Admin.create(Map.<String, Object>of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KafkaTestBroker.bootstrapServers()));
                KafkaLeaseManager manager = new KafkaLeaseManager(KafkaTestBroker.bootstrapServers(),
                        namespace + ".swp.lock", TTL, leaping, admin)) {
            final SourceLease lease = manager.lease(SOURCE, "member-A");
            assertFalse(lease.tryAcquireOrRenew(), "a lease lapsed by the read-back is not held");
            assertFalse(lease.isHeld());
            assertEquals(2, reads.get(), "precondition: the clock was read before the send and after");
        }
    }

    /** Poll acquire briefly — the standby must observe the release through its consumer first. */
    private static boolean awaitAcquire(final SourceLease lease) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (lease.tryAcquireOrRenew()) {
                return true;
            }
            park(100L);
        }
        return false;
    }

    private static void park(final long millis) {
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(millis));
    }
}
