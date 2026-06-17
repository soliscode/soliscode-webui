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

    private final Map<String, Holding> holdings = new ConcurrentHashMap<>();
    private final Clock clock;
    private final long ttlMillis;

    public InProcLeaseManager(final Clock wallClock, final Duration ttl) {
        this.clock = Objects.requireNonNull(wallClock, "wallClock");
        Objects.requireNonNull(ttl, "ttl");
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("lease ttl must be positive: " + ttl);
        }
        this.ttlMillis = ttl.toMillis();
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
            synchronized (InProcLeaseManager.this) {
                final long now = clock.millis();
                final Holding current = holdings.get(source);
                final boolean free = current == null || current.expired(now);
                if (!free && !current.holder().equals(member)) {
                    held = false;
                    return false;   // another member holds a live lease
                }
                final boolean renewing = current != null && current.holder().equals(member)
                        && !current.expired(now);
                final long epoch = renewing ? current.epoch() : (current == null ? 0L : current.epoch()) + 1L;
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
            synchronized (InProcLeaseManager.this) {
                final Holding current = holdings.get(source);
                if (current != null && current.holder().equals(member)) {
                    holdings.remove(source);
                }
                held = false;
            }
        }
    }
}
