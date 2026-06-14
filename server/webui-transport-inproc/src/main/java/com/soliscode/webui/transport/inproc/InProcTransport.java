package com.soliscode.webui.transport.inproc;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordDelta.Clear;
import com.soliscode.webui.common.record.RecordDelta.Delete;
import com.soliscode.webui.common.record.RecordDelta.Patch;
import com.soliscode.webui.common.record.RecordDelta.Upsert;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.DemandView;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordPublisher;
import com.soliscode.webui.transport.spi.RecordSubscription;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;

/**
 * In-process {@link Transport} for monolith mode and tests (ADR-0002/0003). Keyed deltas are
 * routed to subscribers via in-memory registries; a key maps to one partition (per-key ordering)
 * and {@code seq} is assigned per (table, partition) so semantics match Kafka. Seq assignment and
 * fan-out are serialized per (table, partition) so concurrent same-key publishes never reorder.
 * Snapshot request/response and command reply land with the Kafka impl (M4/M5).
 */
public final class InProcTransport implements Transport {

    private static final int PARTITIONS = 4;

    private final Map<String, CopyOnWriteArrayList<RecordHandler>> subscribers =
            new ConcurrentHashMap<>();
    private final Map<String, AtomicLong[]> seqByTable = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> demandByServer = new ConcurrentHashMap<>();

    private static int partitionOf(final RecordKey key) {
        return Math.floorMod(key.value().hashCode(), PARTITIONS);
    }

    private static RecordKey keyOf(final RecordDelta delta) {
        return switch (delta) {
            case Upsert u -> u.key();
            case Patch p -> p.key();
            case Delete d -> d.key();
            case Clear unused -> null;
        };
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
            public void publish(final RecordDelta delta, final long srcTimestampMicros) {
                final RecordKey key = keyOf(delta);
                if (key == null) { // Clear — table-wide reset
                    for (final RecordHandler handler : targets) {
                        handler.onClear();
                    }
                    return;
                }
                final int partition = partitionOf(key);
                // Serialize seq assignment + fan-out per (table, partition) so concurrent
                // same-key publishes are delivered in a single, monotonic order.
                synchronized (seqs[partition]) {
                    final long seq = seqs[partition].incrementAndGet();
                    for (final RecordHandler handler : targets) {
                        handler.onDelta(partition, seq, srcTimestampMicros, delta);
                    }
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
        demandByServer.clear();
    }
}
