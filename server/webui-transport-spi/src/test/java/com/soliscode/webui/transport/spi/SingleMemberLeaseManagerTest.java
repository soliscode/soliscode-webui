/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The default lease manager grants every lease unconditionally (single-member deployments). */
class SingleMemberLeaseManagerTest {

    @Test
    void alwaysGrantsAndStaysHeld() {
        final SourceLease lease = SingleMemberLeaseManager.INSTANCE.lease("src.x", "only-member");
        assertTrue(lease.tryAcquireOrRenew());
        assertTrue(lease.isHeld());
        assertEquals(1L, lease.epoch());
        lease.close();
        assertTrue(lease.tryAcquireOrRenew(), "still granted after close — there is no contention");
    }

    @Test
    void theTransportDefaultIsTheSingleMemberManager() {
        final Transport transport = new Transport() {
            @Override
            public RecordPublisher recordPublisher(final String tableId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public RecordSubscription subscribeRecords(final String tableId,
                    final java.util.Map<Integer, Long> fromWatermark, final RecordHandler handler) {
                throw new UnsupportedOperationException();
            }

            @Override
            public SnapshotServer snapshotServer(final String tableId, final SnapshotProvider provider) {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.util.concurrent.CompletionStage<SnapshotResponse> requestSnapshot(
                    final String adapterGroup, final String tableId, final SnapshotRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public DemandPublisher demandPublisher(final String uiServerId) {
                throw new UnsupportedOperationException();
            }

            @Override
            public DemandView demandView() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void close() {
            }
        };
        try (transport) {
            assertTrue(transport.leaseManager().lease("s", "m").tryAcquireOrRenew());
        }
    }
}
