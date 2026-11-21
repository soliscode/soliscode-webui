/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;

/**
 * The pure, deterministic state machine behind the Kafka adapter-group lease (issue #44). It folds the
 * {@code swp.lock} log — the same records whether replayed from the beginning on bootstrap or tailed live —
 * into the current tenure per source, then answers "who holds this source's lease right now?".
 *
 * <p><b>Logical clock.</b> Accept/ignore decisions never use wall-clock time (that made a bootstrap replay
 * re-judge old records against today's clock and adopt a long-past loser). Instead each record carries its
 * broker {@code LogAppendTime} timestamp {@code T}; the machine advances a per-source logical clock
 * {@code logicalT = max(T, priorLogicalT)} (clamped so a backward broker-clock step can't shrink it) and
 * evaluates lease expiry against that. Replay of a log prefix therefore yields the identical state as
 * having tailed it live — the historical "ignore the losing acquire" decisions are reproduced, not lost.
 * Wall-clock time enters only in {@link #holderIfLive} (the inherently real-time "is the holder still
 * alive?" read), tolerated by TTL ≈ 3× heartbeat.
 *
 * <p><b>Election.</b> Per source {@code current = (holder, acqOffset, lastTs)}; the epoch (fencing token)
 * is {@code acqOffset + 1}, unique per tenure and monotone (offsets are). The first ACQUIRE against a
 * free/expired lease (in log order) wins; a later ACQUIRE while a live holder exists is ignored (a loser),
 * and — because the logical clock is a fixed property of the log — that ignore is reproduced on replay. A
 * RENEW refreshes only the current holder's {@code lastTs}; when it arrives with no live holder it ADOPTS
 * the tenure (mid-tenure bootstrap recovery) using its carried {@code acqOffset}, so the epoch is stable.
 *
 * <p>This class is Kafka-free so the election logic is unit-tested deterministically; {@link KafkaLeaseManager}
 * feeds it consumed records and blocks lease handles on {@link #awaitProcessed} for the read-back.
 */
final class LockMaterializer {

    private static final System.Logger LOG = System.getLogger(LockMaterializer.class.getName());

    record Tenure(String holder, long acqOffset, long lastTs) {
    }

    private final long ttlMillis;
    private final Map<String, Tenure> current = new ConcurrentHashMap<>();
    private final Map<String, Long> logicalTs = new ConcurrentHashMap<>();
    // Highest acquisition offset (⇒ epoch) ever accepted per source — never decreases, so a stale renewal
    // carrying an OLDER tenure's acqOffset can't resurrect it below a higher epoch that already existed
    // (the fencing token must be monotone; cf. InProcLeaseManager#lastEpoch).
    private final Map<String, Long> maxAcqOffset = new ConcurrentHashMap<>();
    private final Object progressLock = new Object();
    private long lastProcessedOffset = -1L;

    LockMaterializer(final long leaseTtlMillis) {
        this.ttlMillis = leaseTtlMillis;
    }

    /**
     * Fold one lock record (key = {@code sourceId}, value already decoded) at {@code offset}, ts {@code T}. A
     * null {@code claim} (a malformed value) elects nothing but still advances the read-back watermark.
     */
    void apply(final String sourceId, final @Nullable LockClaim claim, final long offset, final long recordTs) {
        if (claim != null) {
            final long prior = logicalTs.getOrDefault(sourceId, Long.MIN_VALUE);
            final long logical = Math.max(recordTs, prior);
            if (recordTs < prior) {
                LOG.log(System.Logger.Level.WARNING,
                        () -> "swp.lock append-time went backward for " + sourceId + " (" + recordTs + " < "
                                + prior + "); clamping to preserve deterministic election");
            }
            logicalTs.put(sourceId, logical);
            elect(sourceId, claim, offset, logical);
        }
        advance(offset);
    }

    /** A record with no key: no election, but the read-back watermark still advances past it. */
    void skip(final long offset) {
        advance(offset);
    }

    private void elect(final String sourceId, final LockClaim claim, final long offset, final long logical) {
        final Tenure cur = current.get(sourceId);
        final boolean expired = cur != null && logical - cur.lastTs() >= ttlMillis;
        switch (claim.kind()) {
            case ACQUIRE -> acquire(sourceId, claim, offset, logical, cur, expired);
            case RENEW -> renew(sourceId, claim, offset, logical, cur, expired);
            case RELEASE -> release(sourceId, claim, cur);
            default -> {
                // unreachable: Kind is exhaustive
            }
        }
    }

    private void acquire(final String sourceId, final LockClaim claim, final long offset, final long logical,
            final @Nullable Tenure cur, final boolean expired) {
        // The acquisition offset IS this record's own offset (monotone) so an acquire never regresses
        // the epoch; the value's acqOffset is ignored.
        if (cur == null || expired) {
            accept(sourceId, new Tenure(claim.memberId(), offset, logical));
        }
        // else: a losing bid against a live holder — ignored (deterministically re-ignored on replay).
    }

    private void renew(final String sourceId, final LockClaim claim, final long offset, final long logical,
            final @Nullable Tenure cur, final boolean expired) {
        final long a = claim.acqOffset();
        if (cur != null && cur.holder().equals(claim.memberId()) && cur.acqOffset() == a && !expired) {
            current.put(sourceId, new Tenure(cur.holder(), cur.acqOffset(), logical)); // refresh lastTs
        } else if ((cur == null || expired)
                && a >= 0 && a < offset && a > maxAcqOffset.getOrDefault(sourceId, -1L)) {
            // Mid-tenure bootstrap: the acquisition aged out of the window; adopt the tenure with its
            // ORIGINAL epoch. Guarded 0 <= A < O (no malformed/self/future offset) AND A STRICTLY above
            // the highest epoch ever seen — so a late/duplicate renewal of a RELEASED or expired tenure
            // (a == max) can't resurrect it (it must re-ACQUIRE), and a stale older tenure can't regress
            // the fencing token.
            accept(sourceId, new Tenure(claim.memberId(), a, logical));
        }
        // else: a stale/duplicate renewal that isn't a genuine mid-tenure recovery — ignored.
    }

    private void release(final String sourceId, final LockClaim claim, final @Nullable Tenure cur) {
        // Only the current holder can free the lease; maxAcqOffset stays (it was set by the ACQUIRE
        // and never decreases, so a later stale renewal below it is still rejected by the adopt guard).
        // A RELEASE deliberately does NOT itself raise maxAcqOffset: a well-shaped-but-phantom release
        // (one referencing a tenure that was never acquired here — e.g. a truncated replay, or a
        // buggy writer) must not be able to inflate the epoch floor and reject the real holder's
        // renewals. The only cost is that a truncated replay whose window BEGINS at a release (the
        // acquisition aged out — vanishingly rare, since retention ≫ TTL) can adopt a following stale
        // zombie renewal; that is the documented split-brain residual (fence-covered, self-healing).
        if (cur != null && cur.holder().equals(claim.memberId())
                && cur.acqOffset() == claim.acqOffset()) {
            current.remove(sourceId);
        }
    }

    /** Install a new tenure and advance the never-decreasing max epoch (so no later record can regress it). */
    private void accept(final String sourceId, final Tenure tenure) {
        current.put(sourceId, tenure);
        maxAcqOffset.merge(sourceId, tenure.acqOffset(), Math::max);
    }

    /** The tenure holding {@code sourceId} iff live as of {@code nowMillis} (wall clock), else {@code null}. */
    @Nullable Tenure holderIfLive(final String sourceId, final long nowMillis) {
        final Tenure cur = current.get(sourceId);
        return cur != null && nowMillis - cur.lastTs() < ttlMillis ? cur : null;
    }

    /** Block until the consumer has folded up to {@code offset} (for the acquire/renew read-back), bounded. */
    boolean awaitProcessed(final long offset, final long timeoutMillis) {
        final long deadline = System.currentTimeMillis() + timeoutMillis;
        synchronized (progressLock) {
            while (lastProcessedOffset < offset) {
                final long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return false;
                }
                try {
                    progressLock.wait(remaining);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    private void advance(final long offset) {
        synchronized (progressLock) {
            if (offset > lastProcessedOffset) {
                lastProcessedOffset = offset;
                progressLock.notifyAll();
            }
        }
    }
}
