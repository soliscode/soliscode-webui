/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.record.RecordDelta;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link Transport} default methods: each epoch-carrying overload drops the epoch and delegates to its
 * unfenced twin with every other argument intact, and each optional capability (notifications, commands)
 * refuses by default rather than doing nothing.
 */
class TransportDefaultsTest {

    @Test
    void subscribeWithoutWatermarkStartsFromAnEmptyWatermark() {
        final RecordingTransport transport = new RecordingTransport();
        final RecordHandler handler = new NoOpHandler();

        final RecordSubscription subscription = transport.subscribeRecords("orders", handler);

        assertSame(transport.subscription, subscription);
        assertEquals(List.of("subscribeRecords orders {}"), transport.calls);
        assertSame(handler, transport.lastHandler);
    }

    @Test
    void subscribeWithEpochDropsTheEpochAndKeepsTheWatermark() {
        final RecordingTransport transport = new RecordingTransport();
        final RecordHandler handler = new NoOpHandler();

        final RecordSubscription subscription =
                transport.subscribeRecords("orders", Map.of(0, 7L, 3, 9L), 42L, handler);

        assertSame(transport.subscription, subscription);
        assertEquals(1, transport.calls.size());
        assertEquals(Map.of(0, 7L, 3, 9L), transport.lastWatermark);
        assertSame(handler, transport.lastHandler);
    }

    @Test
    void snapshotServerWithEpochDropsTheEpochAndKeepsTheProvider() {
        final RecordingTransport transport = new RecordingTransport();
        final SnapshotProvider provider = request -> List.of();

        final SnapshotServer server = transport.snapshotServer("orders", 5L, provider);

        assertSame(transport.snapshotServer, server);
        assertEquals(List.of("snapshotServer orders"), transport.calls);
        assertSame(provider, transport.lastProvider);
    }

    @Test
    void notificationsAreRefusedByDefault() {
        final RecordingTransport transport = new RecordingTransport();

        final UnsupportedOperationException publish = assertThrows(UnsupportedOperationException.class,
                () -> transport.notificationPublisher("group"));
        final UnsupportedOperationException subscribe = assertThrows(UnsupportedOperationException.class,
                () -> transport.subscribeNotifications("ui-1", "group", notification -> { }));

        assertEquals("notification transport not supported by this transport", publish.getMessage());
        assertEquals("notification transport not supported by this transport", subscribe.getMessage());
        assertTrue(transport.calls.isEmpty(), "a refusal reaches no abstract method");
    }

    @Test
    void commandsAreRefusedByDefault() {
        final RecordingTransport transport = new RecordingTransport();

        final UnsupportedOperationException client =
                assertThrows(UnsupportedOperationException.class, transport::commandClient);
        final UnsupportedOperationException server = assertThrows(UnsupportedOperationException.class,
                () -> transport.commandServer("group", (command, reply) -> { }));

        assertEquals("command transport not supported by this transport", client.getMessage());
        assertEquals("command transport not supported by this transport", server.getMessage());
        assertTrue(transport.calls.isEmpty(), "a refusal reaches no abstract method");
    }

    @Test
    void aTransportIsConnectedByDefault() {
        assertTrue(new RecordingTransport().isConnected());
    }

    @Test
    void theDefaultLeaseManagerIsTheSharedSingleMemberManager() {
        assertSame(SingleMemberLeaseManager.INSTANCE, new RecordingTransport().leaseManager());
    }

    /** A handler that ignores everything; the tests only check that it is passed through. */
    private static final class NoOpHandler implements RecordHandler {
        @Override
        public void onDelta(final int partition, final long seq, final long srcTimestampMicros,
                final RecordDelta delta) {
            // not delivered in these tests
        }

        @Override
        public void onClear() {
            // not delivered in these tests
        }

        @Override
        public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
            // not delivered in these tests
        }

        @Override
        public void onStatus(final TableStatus status) {
            // not delivered in these tests
        }
    }

    /** Implements only the abstract methods, recording each call, so the defaults are what is tested. */
    private static final class RecordingTransport implements Transport {
        private final List<String> calls = new ArrayList<>();
        private final RecordSubscription subscription = () -> { };
        private final SnapshotServer snapshotServer = () -> { };
        private Map<Integer, Long> lastWatermark = Map.of();
        private RecordHandler lastHandler;
        private SnapshotProvider lastProvider;

        @Override
        public RecordPublisher recordPublisher(final String tableId) {
            throw new UnsupportedOperationException();
        }

        @Override
        public RecordSubscription subscribeRecords(final String tableId, final Map<Integer, Long> fromWatermark,
                final RecordHandler handler) {
            calls.add("subscribeRecords " + tableId + " " + fromWatermark);
            lastWatermark = fromWatermark;
            lastHandler = handler;
            return subscription;
        }

        @Override
        public SnapshotServer snapshotServer(final String tableId, final SnapshotProvider provider) {
            calls.add("snapshotServer " + tableId);
            lastProvider = provider;
            return snapshotServer;
        }

        @Override
        public CompletionStage<SnapshotResponse> requestSnapshot(final String adapterGroup, final String tableId,
                final SnapshotRequest request) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException());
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
            // nothing held
        }
    }
}
