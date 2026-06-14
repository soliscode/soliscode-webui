package com.soliscode.webui.transport.inproc;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.DemandView;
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
 * In-process {@link Transport} for monolith mode and tests (ADR-0002/0003). Records are routed to
 * subscribers via in-memory registries; per-key ordering is preserved (a key maps to one
 * partition) and {@code seq} is assigned per (table, partition) so semantics match Kafka. Delivery
 * is synchronous on the publishing thread — sufficient for the monolith; bounded-queue
 * backpressure (D3) is exercised by the Kafka impl.
 */
public final class InProcTransport implements Transport {

    private static final int PARTITIONS = 4;

    private final Map<String, CopyOnWriteArrayList<RecordHandler>> subscribers =
            new ConcurrentHashMap<>();
    private final Map<String, AtomicLong[]> seqByTable = new ConcurrentHashMap<>();
    private final Map<String, SnapshotProvider> snapshotProviders = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> demandByServer = new ConcurrentHashMap<>();

    private static int partitionOf(final RecordKey key) {
        return Math.floorMod(key.value().hashCode(), PARTITIONS);
    }

    private AtomicLong[] seqArray(final String tableId) {
        return seqByTable.computeIfAbsent(tableId, t -> {
            final AtomicLong[] arr = new AtomicLong[PARTITIONS];
            for (int i = 0; i < PARTITIONS; i++) {
                arr[i] = new AtomicLong(0);
            }
            return arr;
        });
    }

    private CopyOnWriteArrayList<RecordHandler> handlers(final String tableId) {
        return subscribers.computeIfAbsent(tableId, t -> new CopyOnWriteArrayList<>());
    }

    @Override
    public RecordPublisher recordPublisher(final String tableId) {
        final AtomicLong[] seqs = seqArray(tableId);
        final CopyOnWriteArrayList<RecordHandler> targets = handlers(tableId);
        return new RecordPublisher() {
            @Override
            public void publish(final RecordKey key, final FieldMap fields, final long srcTs) {
                final int partition = partitionOf(key);
                final long seq = seqs[partition].incrementAndGet();
                final TableRecord rec = new TableRecord(tableId, key, seq, srcTs, fields);
                for (final RecordHandler handler : targets) {
                    handler.onRecord(partition, rec);
                }
            }

            @Override
            public void status(final TableStatus status) {
                for (final RecordHandler handler : targets) {
                    handler.onStatus(status);
                }
            }

            @Override
            public void close() {
                // no-op: in-proc publishers hold no resources
            }
        };
    }

    @Override
    public RecordSubscription subscribeRecords(final String tableId, final RecordHandler handler) {
        final CopyOnWriteArrayList<RecordHandler> targets = handlers(tableId);
        targets.add(handler);
        return () -> targets.remove(handler);
    }

    @Override
    public SnapshotServer snapshotServer(final String tableId, final SnapshotProvider provider) {
        snapshotProviders.put(tableId, provider);
        return () -> snapshotProviders.remove(tableId, provider);
    }

    @Override
    public CompletionStage<SnapshotResponse> requestSnapshot(
            final String tableId, final SnapshotRequest request) {
        final SnapshotProvider provider = snapshotProviders.get(tableId);
        if (provider == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("no snapshot provider for table " + tableId));
        }
        return CompletableFuture.completedFuture(provider.snapshot(request));
    }

    @Override
    public DemandPublisher demandPublisher(final String uiServerId) {
        return new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
                demandByServer.put(uiServerId, Set.copyOf(tableIds));
            }

            @Override
            public void close() {
                demandByServer.remove(uiServerId);
            }
        };
    }

    @Override
    public DemandView demandView() {
        return () -> {
            final Set<String> union = new HashSet<>();
            for (final Set<String> demanded : demandByServer.values()) {
                union.addAll(demanded);
            }
            return Set.copyOf(union);
        };
    }

    @Override
    public void close() {
        subscribers.clear();
        seqByTable.clear();
        snapshotProviders.clear();
        demandByServer.clear();
    }
}
