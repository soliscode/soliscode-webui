/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.inproc;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordDelta.Clear;
import com.soliscode.webui.common.record.RecordDelta.Delete;
import com.soliscode.webui.common.record.RecordDelta.Patch;
import com.soliscode.webui.common.record.RecordDelta.Upsert;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.transport.spi.BusNotification;
import com.soliscode.webui.transport.spi.CommandClient;
import com.soliscode.webui.transport.spi.CommandEnvelope;
import com.soliscode.webui.transport.spi.CommandHandler;
import com.soliscode.webui.transport.spi.CommandReply;
import com.soliscode.webui.transport.spi.CommandServer;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.DemandView;
import com.soliscode.webui.transport.spi.LeaseManager;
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
import com.soliscode.webui.transport.spi.TableScope;
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;

/**
 * In-process {@link Transport} for monolith mode and tests (ADR-0002/0003). Keyed deltas are
 * routed to subscribers via in-memory registries; a key maps to one partition (per-key ordering)
 * and {@code seq} is assigned per (table, partition) so semantics match Kafka. Seq assignment and
 * fan-out are serialized per (table, partition) so concurrent same-key publishes never reorder.
 * Snapshots are served from a locally-registered {@link SnapshotProvider} with the watermark captured
 * from the seq counters; command reply lands with the Command Router (M5).
 */
public final class InProcTransport implements Transport {

    private static final System.Logger LOG = System.getLogger(InProcTransport.class.getName());
    private static final int PARTITIONS = 4;
    /** Default lease TTL when none is given; tests inject a clock + short TTL to drive failover. */
    private static final Duration DEFAULT_LEASE_TTL = Duration.ofSeconds(10);

    private final Map<String, CopyOnWriteArrayList<RecordHandler>> subscribers =
            new ConcurrentHashMap<>();
    private final Map<String, PartitionSeq[]> seqByTable = new ConcurrentHashMap<>();
    private final Map<String, Set<TableScope>> demandByServer = new ConcurrentHashMap<>();
    // Best-effort demand-change hints (#45): fired after demandByServer mutates so a DemandView.onChange
    // listener (the plugin host's demand router) can re-poll promptly instead of waiting a poll cycle.
    private final CopyOnWriteArrayList<Runnable> demandListeners = new CopyOnWriteArrayList<>();
    private final Map<String, SnapshotProvider> providersByTable = new ConcurrentHashMap<>();
    /** The serving tenure's lease epoch per table (issue #44); 0 = unfenced. */
    private final Map<String, Long> epochByTable = new ConcurrentHashMap<>();
    private final Map<String, CommandHandler> commandHandlersByGroup = new ConcurrentHashMap<>();
    // adapterGroup -> the UI subscribers of that group's notification stream (fan-out to all).
    private final Map<String, CopyOnWriteArrayList<NotificationHandler>> notificationHandlersByGroup =
            new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Consumer<CommandReply>> replyConsumers = new CopyOnWriteArrayList<>();
    // commands dispatch off the caller thread so send() returns at acceptance (not execution) — like the bus
    private final ExecutorService commandExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final InProcLeaseManager leaseManager;

    /** Production/default: system clock, default lease TTL. */
    public InProcTransport() {
        this(Clock.systemUTC(), DEFAULT_LEASE_TTL);
    }

    /**
     * Test seam: an injectable clock + lease TTL so two-host adapter failover is deterministic.
     *
     * @param clock the clock the transport's {@link InProcLeaseManager} measures lease expiry on
     * @param leaseTtl how long an acquire or renew holds a lease; at least one millisecond
     * @throws IllegalArgumentException if {@code leaseTtl} is shorter than one millisecond
     */
    public InProcTransport(final Clock clock, final Duration leaseTtl) {
        this.leaseManager = new InProcLeaseManager(clock, leaseTtl);
    }

    private static int partitionOf(final RecordKey key) {
        return Math.floorMod(key.value().hashCode(), PARTITIONS);
    }

    /** The delta's key, or null for a {@code Clear}, which is table-wide. */
    private static @Nullable RecordKey keyOf(final RecordDelta delta) {
        return switch (delta) {
            case Upsert u -> u.key();
            case Patch p -> p.key();
            case Delete d -> d.key();
            case Clear _ -> null;
        };
    }

    /** One partition's seq counter, and the monitor that orders seq assignment with delivery. */
    private static final class PartitionSeq {
        private final AtomicLong value = new AtomicLong();
    }

    private PartitionSeq[] seqArray(final String tableId) {
        return seqByTable.computeIfAbsent(tableId, t -> {
            final PartitionSeq[] arr = new PartitionSeq[PARTITIONS];
            for (int i = 0; i < PARTITIONS; i++) {
                arr[i] = new PartitionSeq();
            }
            return arr;
        });
    }

    private CopyOnWriteArrayList<RecordHandler> handlers(final String tableId) {
        return subscribers.computeIfAbsent(tableId, t -> new CopyOnWriteArrayList<>());
    }

    @Override
    public RecordPublisher recordPublisher(final String tableId) {
        final PartitionSeq[] seqs = seqArray(tableId);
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
                    final long seq = seqs[partition].value.incrementAndGet();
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

    /**
     * The watermark is unused here: the in-proc transport delivers live from the point of
     * subscription (no retained log to replay), so a handler only ever sees records published after it
     * registers — which in the snapshot-then-deltas flow are exactly the post-watermark deltas. (The
     * Subscription Manager registers before taking the snapshot so the window between snapshot and
     * subscribe carries no loss; subscription-manager.md.)
     */
    @Override
    public RecordSubscription subscribeRecords(
            final String tableId, final Map<Integer, Long> fromWatermark, final RecordHandler handler) {
        final CopyOnWriteArrayList<RecordHandler> targets = handlers(tableId);
        targets.add(handler);
        return () -> targets.remove(handler);
    }

    @Override
    public SnapshotServer snapshotServer(final String tableId, final SnapshotProvider provider) {
        return snapshotServer(tableId, 0L, provider);
    }

    @Override
    public SnapshotServer snapshotServer(final String tableId, final long leaseEpoch,
            final SnapshotProvider provider) {
        providersByTable.put(tableId, provider);
        epochByTable.put(tableId, leaseEpoch);
        return () -> {
            if (providersByTable.remove(tableId, provider)) {
                epochByTable.remove(tableId);
            }
        };
    }

    /**
     * Serves from the locally-registered provider (single process — {@code adapterGroup} is not used
     * for routing). The per-partition watermark is captured from the current seq counters before the
     * provider's rows are read, so the rows reflect every record up to the watermark. The registered lease
     * epoch fences a stale request (issue #44): a request whose {@code fromEpoch} exceeds the provider's
     * epoch is rejected, and the served epoch is stamped on the response.
     */
    @Override
    public CompletionStage<SnapshotResponse> requestSnapshot(
            final String adapterGroup, final String tableId, final SnapshotRequest request) {
        final SnapshotProvider provider = providersByTable.get(tableId);
        final long epoch = epochByTable.getOrDefault(tableId, 0L);
        if (provider == null || epoch < request.fromEpoch()) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("no snapshot provider at epoch >= " + request.fromEpoch()
                            + " for table " + tableId));
        }
        final Map<Integer, Long> watermark = watermarkOf(tableId);
        return CompletableFuture.completedFuture(
                new SnapshotResponse(provider.rows(request), watermark, false, epoch));
    }

    /**
     * Captures the per-partition high-water seq under the same per-partition lock publish holds while it
     * assigns the seq and fans out — so the counter is never read between an increment and its matching
     * delivery. A provider fed off this transport's stream (the common case) has therefore applied every
     * record up to the captured watermark, upholding "rows reflect everything up to the watermark" so a
     * watermark subscriber never has a sub-watermark delta silently dropped. (The locks are taken one
     * partition at a time, never nested, so this can't deadlock against publish.)
     */
    private Map<Integer, Long> watermarkOf(final String tableId) {
        final PartitionSeq[] seqs = seqArray(tableId);
        final Map<Integer, Long> watermark = new HashMap<>(PARTITIONS);
        for (int p = 0; p < PARTITIONS; p++) {
            synchronized (seqs[p]) {
                watermark.put(p, seqs[p].value.get());
            }
        }
        return watermark;
    }

    @Override
    public CommandClient commandClient() {
        return new CommandClient() {
            @Override
            public CompletionStage<Void> send(final String adapterGroup, final CommandEnvelope command) {
                final CommandHandler handler = commandHandlersByGroup.get(adapterGroup);
                if (handler == null) {
                    return CompletableFuture.failedFuture(
                            new IllegalStateException("no command server for adapter group '" + adapterGroup + "'"));
                }
                // accepted for delivery: run the handler off the caller thread; the reply arrives later
                commandExecutor.execute(() ->
                        handler.handle(command, reply -> replyConsumers.forEach(consumer -> consumer.accept(reply))));
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public AutoCloseable onReply(final Consumer<CommandReply> handler) {
                replyConsumers.add(handler);
                return () -> replyConsumers.remove(handler);
            }
        };
    }

    @Override
    public CommandServer commandServer(final String adapterGroup, final CommandHandler handler) {
        if (commandHandlersByGroup.putIfAbsent(adapterGroup, handler) != null) {
            throw new IllegalStateException("a command server is already registered for group '"
                    + adapterGroup + "'");
        }
        return () -> commandHandlersByGroup.remove(adapterGroup, handler);
    }

    @Override
    public DemandPublisher demandPublisher(final String uiServerId) {
        return new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
                final Set<TableScope> scopes = new LinkedHashSet<>();
                for (final String tableId : tableIds) {
                    scopes.add(TableScope.unscoped(tableId));
                }
                demandScopes(scopes);
            }

            @Override
            public void demandScopes(final Set<TableScope> scopes) {
                demandByServer.put(uiServerId, Set.copyOf(scopes));
                fireDemandChanged();
            }

            @Override
            public void close() {
                demandByServer.remove(uiServerId);
                fireDemandChanged();
            }
        };
    }

    /** Notify demand-change listeners AFTER a mutation; a listener failure is contained (best-effort hint). */
    private void fireDemandChanged() {
        for (final Runnable listener : demandListeners) {
            try {
                listener.run();
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "demand-change listener failed", e);
            }
        }
    }

    @Override
    public DemandView demandView() {
        return new DemandView() {
            @Override
            public Set<String> demandedTables() {
                final Set<String> union = new HashSet<>();
                for (final Set<TableScope> demanded : demandByServer.values()) {
                    for (final TableScope scope : demanded) {
                        union.add(scope.tableId());
                    }
                }
                return Set.copyOf(union);
            }

            @Override
            public Set<TableScope> demandedScopes() {
                final Set<TableScope> union = new HashSet<>();
                for (final Set<TableScope> demanded : demandByServer.values()) {
                    union.addAll(demanded);
                }
                return Set.copyOf(union);
            }

            @Override
            public AutoCloseable onChange(final Runnable listener) {
                demandListeners.add(listener);
                return () -> demandListeners.remove(listener);
            }
        };
    }

    @Override
    public NotificationPublisher notificationPublisher(final String adapterGroup) {
        final CopyOnWriteArrayList<NotificationHandler> targets =
                notificationHandlersByGroup.computeIfAbsent(adapterGroup, key -> new CopyOnWriteArrayList<>());
        return new NotificationPublisher() {
            @Override
            public void publish(final BusNotification notification) {
                for (final NotificationHandler handler : targets) {
                    handler.onNotification(notification); // fan-out to every UI subscriber of the group
                }
            }

            @Override
            public void close() {
                // The registry is subscriber-owned; a publisher close leaves subscribers intact.
            }
        };
    }

    @Override
    public NotificationSubscription subscribeNotifications(
            final String uiServerId, final String adapterGroup, final NotificationHandler handler) {
        final CopyOnWriteArrayList<NotificationHandler> targets =
                notificationHandlersByGroup.computeIfAbsent(adapterGroup, key -> new CopyOnWriteArrayList<>());
        targets.add(handler);
        return () -> targets.remove(handler);
    }

    @Override
    public LeaseManager leaseManager() {
        return leaseManager;
    }

    @Override
    public void close() {
        subscribers.clear();
        seqByTable.clear();
        demandByServer.clear();
        providersByTable.clear();
        commandHandlersByGroup.clear();
        notificationHandlersByGroup.clear();
        replyConsumers.clear();
        commandExecutor.shutdownNow();
    }
}
