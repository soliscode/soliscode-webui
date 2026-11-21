/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

/**
 * The default {@link LeaseManager} for deployments without group contention — the monolith and any
 * single-adapter setup: every lease is granted unconditionally (one member, always active, fixed epoch).
 * A multi-member transport (Kafka) overrides {@link Transport#leaseManager()} with a real contended lease.
 */
public final class SingleMemberLeaseManager implements LeaseManager {

    /** The shared instance; it holds no state. */
    public static final SingleMemberLeaseManager INSTANCE = new SingleMemberLeaseManager();

    /** The sole holding's fencing token; constant because there is never a takeover. */
    private static final long SOLE_EPOCH = 1L;

    private SingleMemberLeaseManager() {
    }

    @Override
    public SourceLease lease(final String sourceId, final String memberId) {
        return new SourceLease() {
            @Override
            public boolean tryAcquireOrRenew() {
                return true;
            }

            @Override
            public boolean isHeld() {
                return true;
            }

            @Override
            public long epoch() {
                return SOLE_EPOCH;
            }

            @Override
            public void close() {
                // Nothing to release: the sole member never contends.
            }
        };
    }
}
