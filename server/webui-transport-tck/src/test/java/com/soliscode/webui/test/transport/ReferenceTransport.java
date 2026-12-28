/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.test.transport;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordDelta.Clear;
import com.soliscode.webui.common.record.RecordDelta.Delete;
import com.soliscode.webui.common.record.RecordDelta.Patch;
import com.soliscode.webui.common.record.RecordDelta.Upsert;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.transport.spi.BusNotification;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.DemandView;
import com.soliscode.webui.transport.spi.NotificationHandler;
import com.soliscode.webui.transport.spi.NotificationPublisher;
import com.soliscode.webui.transport.spi.NotificationSubscription;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.RecordSubscription;
import com.soliscode.webui.transport.spi.SnapshotProvider;
import com.soliscode.webui.transport.spi.SnapshotRequest;
import com.soliscode.webui.transport.spi.SnapshotResponse;
import com.soliscode.webui.transport.spi.SnapshotServer;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;

/**
 * The smallest conformant transport: synchronous, in memory, under one lock. The kit cannot test itself with
 * webui-transport-inproc, whose tests depend on the kit. The {@code protected} methods are where
 * {@link TransportTckDetectsFaultsTest} breaks it.
 */
class ReferenceTransport implements Transport {

    private static final int PARTITIONS = 4;

    private final Map<String, List<RecordHandler>> records = new ConcurrentHashMap<>();
    private final Map<String, List<NotificationHandler>> notifications = new ConcurrentHashMap<>();
    private final Map<String, SnapshotProvider> providers = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> demand = new ConcurrentHashMap<>();
    private final Map<String, Map<Integer, Long>> seqs = new HashMap<>();

    /** The next seq after {@code previous} in one (table, partition). */
    protected long nextSeq(final long previous) {
        return previous + 1;
    }

    /** Delivers a table-wide reset to one subscriber. */
    protected void deliverClear(final RecordHandler handler) {
        handler.onClear();
    }

    /** Removes a closed notification subscription. */
    protected void unsubscribe(final List<NotificationHandler> handlers, final NotificationHandler handler) {
        handlers.remove(handler);
    }

    /** The demanded tables, given each UI server's set. */
    protected Set<String> union(final Iterable<Set<String>> demanded) {
        final Set<String> union = new HashSet<>();
        demanded.forEach(union::addAll);
        return union;
    }

    /** The rows a snapshot is answered with, given the provider's. */
    protected SnapshotResponse respond(final SnapshotProvider provider, final SnapshotRequest request,
            final Map<Integer, Long> watermark) {
        return new SnapshotResponse(provider.rows(request), watermark, false);
    }

    private static int partitionOf(final RecordKey key) {
        return Math.floorMod(key.value().hashCode(), PARTITIONS);
    }

    private synchronized void deliver(final String tableId, final RecordKey key, final long srcTs,
            final RecordDelta delta) {
        final int partition = partitionOf(key);
        final long seq = seqs.computeIfAbsent(tableId, id -> new HashMap<>())
                .compute(partition, (p, previous) -> nextSeq(previous == null ? 0L : previous));
        handlers(tableId).forEach(handler -> handler.onDelta(partition, seq, srcTs, delta));
    }

    private List<RecordHandler> handlers(final String tableId) {
        return records.computeIfAbsent(tableId, id -> new CopyOnWriteArrayList<>());
    }

    @Override
    public RecordPublisher recordPublisher(final String tableId) {
        return new RecordPublisher() {
            @Override
            public void publish(final RecordDelta delta, final long srcTimestampMicros) {
                switch (delta) {
                    case Upsert u -> deliver(tableId, u.key(), srcTimestampMicros, u);
                    case Patch p -> deliver(tableId, p.key(), srcTimestampMicros, p);
                    case Delete d -> deliver(tableId, d.key(), srcTimestampMicros, d);
                    case Clear _ -> handlers(tableId).forEach(handler -> deliverClear(handler));
                }
            }

            @Override
            public void status(final TableStatus status) {
                handlers(tableId).forEach(handler -> handler.onStatus(status));
            }

            @Override
            public void close() {
                // Holds nothing.
            }
        };
    }

    /** Live from the subscription on, so every delta it delivers is past a watermark taken before it. */
    @Override
    public RecordSubscription subscribeRecords(final String tableId, final Map<Integer, Long> fromWatermark,
            final RecordHandler handler) {
        handlers(tableId).add(handler);
        return () -> handlers(tableId).remove(handler);
    }

    @Override
    public SnapshotServer snapshotServer(final String tableId, final SnapshotProvider provider) {
        providers.put(tableId, provider);
        return () -> providers.remove(tableId, provider);
    }

    @Override
    public synchronized CompletionStage<SnapshotResponse> requestSnapshot(final String adapterGroup,
            final String tableId, final SnapshotRequest request) {
        final SnapshotProvider provider = providers.get(tableId);
        if (provider == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("no provider for " + tableId));
        }
        return CompletableFuture.completedFuture(
                respond(provider, request, seqs.getOrDefault(tableId, Map.of())));
    }

    @Override
    public NotificationPublisher notificationPublisher(final String adapterGroup) {
        return new NotificationPublisher() {
            @Override
            public void publish(final BusNotification notification) {
                notifications.getOrDefault(adapterGroup, List.of())
                        .forEach(handler -> handler.onNotification(notification));
            }

            @Override
            public void close() {
                // Holds nothing.
            }
        };
    }

    @Override
    public NotificationSubscription subscribeNotifications(final String uiServerId, final String adapterGroup,
            final NotificationHandler handler) {
        final List<NotificationHandler> handlers =
                notifications.computeIfAbsent(adapterGroup, id -> new CopyOnWriteArrayList<>());
        handlers.add(handler);
        return () -> unsubscribe(handlers, handler);
    }

    @Override
    public DemandPublisher demandPublisher(final String uiServerId) {
        return new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
                demand.put(uiServerId, Set.copyOf(tableIds));
            }

            @Override
            public void close() {
                demand.remove(uiServerId);
            }
        };
    }

    @Override
    public DemandView demandView() {
        return () -> union(demand.values());
    }

    @Override
    public void close() {
        records.clear();
        notifications.clear();
    }
}
