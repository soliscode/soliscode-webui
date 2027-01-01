/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.inproc;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import com.soliscode.webui.transport.spi.LeaseManager;
import com.soliscode.webui.transport.spi.SourceLease;

/**
 * In-process {@link LeaseManager} backing adapter-group failover for multiple {@code DefaultPluginHost}s
 * sharing one {@link InProcTransport} in a single JVM (the two-tier code path under test). A shared
 * registry holds, per source, the current holder + TTL expiry + epoch; the holder must
 * {@link SourceLease#tryAcquireOrRenew() heartbeat} before the TTL lapses or a standby takes over —
 * the same contract the Kafka compacted-lock-topic lease will satisfy.
 *
 * <p>Time comes from an injected {@link Clock} so a test drives failover deterministically: advance the
 * clock past the TTL to simulate a crashed (silent) holder, or {@link SourceLease#close()} for a clean
 * step-down.
 */
public final class InProcLeaseManager implements LeaseManager {

    private record Holding(String holder, long expiresAtMillis, long epoch) {
        boolean expired(final long now) {
            return now >= expiresAtMillis;
        }
    }

    /** Guards every change to {@link #holdings} and {@link #lastEpoch}. */
    private final Object lock = new Object();
    private final Map<String, Holding> holdings = new ConcurrentHashMap<>();
    // Highest epoch ever issued per source — never removed, so the fencing token keeps advancing across a
    // clean close()/re-acquire (otherwise the next holder could reuse a departed holder's epoch).
    private final Map<String, Long> lastEpoch = new ConcurrentHashMap<>();
    private final Clock clock;
    private final long ttlMillis;

    /**
     * Creates a lease registry with no holders.
     *
     * @param wallClock the source of the current time, in epoch milliseconds, that expiries are measured on
     * @param ttl how long an acquire or renew holds the lease, truncated to whole milliseconds
     * @throws IllegalArgumentException if {@code ttl} is shorter than one millisecond
     */
    public InProcLeaseManager(final Clock wallClock, final Duration ttl) {
        this.clock = Objects.requireNonNull(wallClock, "wallClock");
        this.ttlMillis = Objects.requireNonNull(ttl, "ttl").toMillis();
        if (ttlMillis <= 0) {
            // Rejects negative, zero, and sub-millisecond TTLs (which would round to an already-expired lease).
            throw new IllegalArgumentException("lease ttl must be >= 1 ms: " + ttl);
        }
    }

    @Override
    public SourceLease lease(final String sourceId, final String memberId) {
        return new Handle(Objects.requireNonNull(sourceId, "sourceId"),
                Objects.requireNonNull(memberId, "memberId"));
    }

    private final class Handle implements SourceLease {

        private final String source;
        private final String member;
        private volatile boolean held;
        private volatile long heldEpoch;

        private Handle(final String sourceId, final String memberId) {
            this.source = sourceId;
            this.member = memberId;
        }

        @Override
        public boolean tryAcquireOrRenew() {
            synchronized (lock) {
                final long now = clock.millis();
                final Holding current = holdings.get(source);
                final Holding live = current == null || current.expired(now) ? null : current;
                if (live != null && !live.holder().equals(member)) {
                    held = false;
                    return false;   // another member holds a live lease
                }
                // Past that check a live holding is ours, so `live != null` is a renewal. Renew keeps the
                // tenure's epoch; any fresh acquisition (including re-acquiring after our own lapse, or
                // after a close) advances the monotone per-source counter so the token never repeats.
                final long epoch = live != null ? live.epoch() : lastEpoch.getOrDefault(source, 0L) + 1L;
                lastEpoch.put(source, epoch);
                holdings.put(source, new Holding(member, now + ttlMillis, epoch));
                held = true;
                heldEpoch = epoch;
                return true;
            }
        }

        @Override
        public boolean isHeld() {
            return held;
        }

        @Override
        public long epoch() {
            return heldEpoch;
        }

        @Override
        public void close() {
            synchronized (lock) {
                final Holding current = holdings.get(source);
                if (current != null && current.holder().equals(member)) {
                    holdings.remove(source);
                }
                held = false;
            }
        }
    }
}
