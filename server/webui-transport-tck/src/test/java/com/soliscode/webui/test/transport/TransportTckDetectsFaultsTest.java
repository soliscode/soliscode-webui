/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.test.transport;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.transport.spi.NotificationHandler;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.SnapshotProvider;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.Transport;

import static org.junit.jupiter.api.Assertions.assertThrows;

/** The kit fails a transport that breaks the contract: one fault each, against the case that must see it. */
final class TransportTckDetectsFaultsTest {

    /** The kit, run by hand against one transport rather than by JUnit. */
    private static AbstractTransportTck kitFor(final Transport transport) {
        return new AbstractTransportTck() {
            @Override
            protected Transport newTransport() {
                return transport;
            }
        };
    }

    @Test
    void aSeqThatSkipsIsSeen() {
        final AbstractTransportTck kit = kitFor(new ReferenceTransport() {
            @Override
            protected long nextSeq(final long previous) {
                return previous + 2;
            }
        });
        assertThrows(AssertionError.class, kit::concurrentPublishesKeepPerPartitionSeqContiguous);
    }

    @Test
    void aSeqThatDoesNotIncreaseIsSeen() {
        final AbstractTransportTck kit = kitFor(new ReferenceTransport() {
            @Override
            protected long nextSeq(final long previous) {
                return 1;
            }
        });
        assertThrows(AssertionError.class, kit::perKeyOrderingPreservedAndSeqAssignedPerPartition);
    }

    @Test
    void aClearDeliveredTwiceIsSeen() {
        final AbstractTransportTck kit = kitFor(new ReferenceTransport() {
            @Override
            protected void deliverClear(final RecordHandler handler) {
                handler.onClear();
                handler.onClear();
            }
        });
        assertThrows(AssertionError.class, kit::clearIsDeliveredTableWide);
    }

    @Test
    void aClosedSubscriptionStillDeliveredToIsSeen() {
        final AbstractTransportTck kit = kitFor(new ReferenceTransport() {
            @Override
            protected void unsubscribe(final List<NotificationHandler> handlers,
                    final NotificationHandler handler) {
                // Keeps delivering.
            }
        });
        assertThrows(AssertionError.class, kit::notificationStreamFansOutToSubscribersAndStopsOnClose);
    }

    @Test
    void demandOfOneServerOnlyIsSeen() {
        final AbstractTransportTck kit = kitFor(new ReferenceTransport() {
            @Override
            protected Set<String> union(final Iterable<Set<String>> demanded) {
                return demanded.iterator().next();
            }
        });
        assertThrows(AssertionError.class, kit::demandUnionsAcrossUiServers);
    }

    @Test
    void aSnapshotWithoutItsRowsIsSeen() {
        final AbstractTransportTck kit = kitFor(new ReferenceTransport() {
            @Override
            protected SnapshotResponse respond(final SnapshotProvider provider, final SnapshotRequest request,
                    final Map<Integer, Long> watermark) {
                return new SnapshotResponse(List.of(), watermark, false);
            }
        });
        assertThrows(AssertionError.class, kit::snapshotPlusPostWatermarkDeltasReconstructTheFinalState);
    }
}
