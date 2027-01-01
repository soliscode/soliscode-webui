/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.jspecify.annotations.Nullable;

import com.soliscode.webui.bus.generated.v1.BusSnapshotChunk;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordDelta.Clear;
import com.soliscode.webui.common.record.RecordDelta.Delete;
import com.soliscode.webui.common.record.RecordDelta.Patch;
import com.soliscode.webui.common.record.RecordDelta.Upsert;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.common.record.TableRecord;
import com.soliscode.webui.transport.spi.BusNotification;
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
import com.soliscode.webui.transport.spi.TableStatus;
import com.soliscode.webui.transport.spi.Transport;

/**
 * Kafka {@link Transport} for production two-tier mode (ADR-0003, transport-spi.md). A table's delta
 * stream is one topic ({@code <ns>.swp.records.<table>}) with {@value #PARTITIONS} partitions; a key
 * maps to one partition via {@code floorMod(key.hashCode(), N)} — the same scheme as the in-proc
 * transport, so per-key ordering and the per-(table, partition) {@code seq} are identical across both
 * implementations. The {@code seq} and source timestamp travel as Kafka headers, never in the record
 * value (which is the {@link com.soliscode.webui.bus.generated.v1.BusRecord} carrier — see {@link BusRecordCodec}).
 *
 * <p>Unlike the lossless in-proc transport, the bus can drop or replay records (retention, rebalance,
 * a misbehaving producer). The consumer tracks the per-partition {@code seq} and reports any
 * discontinuity via {@link RecordHandler#onGap} (delivering the new record after the gap) and
 * suppresses duplicates/replays ({@code seq <= last}); recovery (re-snapshot) is the caller's policy.
 *
 * <p>Snapshots are served from a locally-registered {@link SnapshotProvider}: the transport stamps the
 * per-partition high-water {@code seq} on the response, and a subscriber resumes by passing that
 * watermark so only post-snapshot deltas are delivered (seq ≤ watermark suppressed). Demand crosses
 * processes over the compacted {@code <ns>.swp.demand} topic (single partition, keyed by
 * {@code uiServerId}): a publisher writes its demanded-table set there (a tombstone on close), and a
 * per-transport background consumer materializes the per-server map that {@link #demandView} unions —
 * so {@code demandView} is eventually-consistent (it lags the topic by the consumer's poll), unlike the
 * synchronous in-proc transport. A UI server that crashes without closing leaves its last demand until
 * it restarts and overwrites/tombstones the key. Snapshot request/response routing across processes
 * (over {@code swp.snap.req/resp}) and command reply still land with the adapter app (issue #15).
 *
 * <p>Topics are namespaced per instance so independent transports (e.g. each contract-test case) never
 * share state on the same broker. This type is thread-safe: the producer and admin client are shared,
 * seq assignment is serialized per (table, partition), and each subscription owns a single-threaded
 * consumer.
 */
public final class KafkaTransport implements Transport {

    /** Default adapter-group lease TTL (plugin-host.md §adapterGroup): ≈ 3× the host's demand-poll heartbeat. */
    public static final Duration DEFAULT_LEASE_TTL = Duration.ofSeconds(15);
    /** Default cross-process snapshot request timeout (issue #44): no reply within it ⇒ no owner (fail-closed). */
    public static final Duration DEFAULT_SNAPSHOT_TIMEOUT = Duration.ofSeconds(10);

    /** Partitions per record topic; matches {@code InProcTransport} so partitioning agrees. */
    static final int PARTITIONS = 4;
    /** Per-(table, partition) monotonic seq; big-endian 8 bytes. Absent on Clear/status records. */
    static final String HEADER_SEQ = "swp.seq";
    /** Source-ingress time (micros, L1); big-endian 8 bytes. Absent on Clear/status records. */
    static final String HEADER_SRC_TS = "swp.srcTs";
    /** Present iff the record is a source-health transition; value is the {@link TableStatus.State} name. */
    static final String HEADER_STATUS_STATE = "swp.status.state";
    /**
     * Present only on a Clear record: the per-partition high-water seq as of the Clear, packed as
     * {@value #PARTITIONS} big-endian 8-byte longs (partition order 0..N-1). The consumer floors each
     * partition's seq to this value so deltas that predate the Clear but arrive after it (cross-partition
     * reordering on a partitioned log) are dropped — making Clear commutative with surrounding deltas.
     */
    static final String HEADER_CLEAR_WATERMARK = "swp.clearWm";
    /** Present iff the record is from a fenced (singleton) source: the tenure's lease epoch (#44). Absent
     *  ⇒ unfenced (reads back as 0). A subscriber discards records below its current epoch (a superseded
     *  holder's stragglers) and reports a higher one as a failover ({@link RecordHandler#onTakeover}). */
    static final String HEADER_LEASE_EPOCH = "swp.leaseEpoch";

    private static final short REPLICATION_FACTOR = 1;
    private static final Duration POLL_TIMEOUT = Duration.ofMillis(200);
    /** Rows per snapshot response chunk (bounds the Kafka message size for normal rows). */
    private static final int SNAPSHOT_CHUNK_ROWS = 1_000;
    /** Snapshot row cap: beyond it the serve fails closed (a truncated snapshot would silently drop state). */
    private static final int SNAPSHOT_MAX_ROWS = 5_000_000;
    /** Max concurrent snapshot serves — bounds the expensive full-table materialization + OS threads. */
    private static final int SNAPSHOT_SERVE_THREADS = 4;
    /** Max queued snapshot serves before overflow is discarded (bounds memory under a request storm). */
    private static final int SNAPSHOT_SERVE_QUEUE = 256;
    private static final String HEADER_SNAP_CORR = "swp.snap.corr";
    private static final String HEADER_SNAP_TABLE = "swp.snap.table";
    private static final String HEADER_SNAP_UI = "swp.snap.ui";
    private static final String HEADER_SNAP_FROM_EPOCH = "swp.snap.fromEpoch";
    /** Upper bound on the {@link #isConnected()} broker probe so readiness never blocks indefinitely. */
    private static final Duration CONNECT_PROBE_TIMEOUT = Duration.ofSeconds(2);
    private static final String HEADER_STATUS_DETAIL = "swp.status.detail";
    private static final System.Logger LOG = System.getLogger(KafkaTransport.class.getName());

    private final String bootstrapServers;
    private final String namespace;

    private final Object producerLock = new Object();
    // Each lazily created resource below is null until first use (and the closeable ones again after close).
    private volatile @Nullable Producer<byte[], byte[]> producer;
    private final Object adminLock = new Object();
    private volatile @Nullable Admin admin;

    private final ConcurrentHashMap<String, Boolean> ensuredTopics = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PartitionSeq[]> seqByTable = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<KafkaSubscription> subscriptions = new CopyOnWriteArrayList<>();
    /** The per-(ui server) demand, materialized by {@link DemandConsumer} from the compacted topic. */
    private final ConcurrentHashMap<String, Set<String>> demandByServer = new ConcurrentHashMap<>();
    // Best-effort demand-change hints (#45): fired after the materializer applies a batch of demand records,
    // so a DemandView.onChange listener (the plugin host's demand router) re-polls at once instead of waiting
    // a poll cycle. (The consumer lag remains — inherent to Kafka — but the router-poll lag on top is removed.)
    private final CopyOnWriteArrayList<Runnable> demandListeners = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, SnapshotProvider> providersByTable = new ConcurrentHashMap<>();
    /** The serving tenure's lease epoch per table (issue #44 slice 3); 0 = unfenced. */
    private final ConcurrentHashMap<String, Long> epochByTable = new ConcurrentHashMap<>();
    /** The per-table fan-out request consumers (one per registered provider), keyed by tableId. */
    private final ConcurrentHashMap<String, SnapshotRequestConsumer> snapshotRequestConsumers =
            new ConcurrentHashMap<>();
    /** In-flight snapshot requests this UI server issued, keyed by correlation id. */
    private final ConcurrentHashMap<String, PendingSnapshot> pendingSnapshots = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> ensuredNotifyGroups = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<NotificationConsumer> notificationConsumers = new CopyOnWriteArrayList<>();
    private final AtomicLong subscriberIds = new AtomicLong();

    private final Object demandLock = new Object();
    private @Nullable DemandConsumer demandConsumer;
    private final Object snapshotLock = new Object();
    private @Nullable SnapshotResponseConsumer snapshotResponseConsumer;

    private final Duration leaseTtl;
    private final String replyServerId;
    private final Duration snapshotTimeout;
    private final Object leaseLock = new Object();
    private volatile @Nullable KafkaLeaseManager leaseManagerImpl;
    // Snapshot request timeouts + off-ingest-thread serving (a slow serialize must not stall the shared
    // request consumer); lazily created so a transport that never snapshots stays thread-free.
    private final Object snapshotExecLock = new Object();
    private @Nullable ScheduledExecutorService snapshotScheduler;
    private @Nullable ExecutorService snapshotServeExecutor;

    /**
     * Production constructor: no namespace prefix.
     *
     * @param servers the {@code host:port} Kafka bootstrap string
     */
    public KafkaTransport(final String servers) {
        this(servers, "");
    }

    /**
     * A transport whose topic names carry a prefix, with the default lease TTL and snapshot timeout.
     *
     * @param servers       the {@code host:port} Kafka bootstrap string
     * @param topicNamespace topic-name prefix isolating this transport's topics on a shared broker
     *                       (empty for production; a unique value per test case).
     */
    public KafkaTransport(final String servers, final String topicNamespace) {
        this(servers, topicNamespace, DEFAULT_LEASE_TTL);
    }

    /**
     * A transport with a given lease TTL, a random {@code ui-} reply identity and the default snapshot timeout.
     *
     * @param servers the {@code host:port} Kafka bootstrap string
     * @param topicNamespace topic-name prefix isolating this transport's topics (empty for production)
     * @param ttl the adapter-group lease TTL (a test uses a short value to drive failover quickly); the
     *            host heartbeat must be ≤ {@code ttl}/3.
     * @throws IllegalArgumentException if {@code ttl} is null or shorter than one second
     */
    public KafkaTransport(final String servers, final String topicNamespace, final Duration ttl) {
        this(servers, topicNamespace, ttl, "ui-" + UUID.randomUUID().toString().replace("-", "")
                .substring(0, 12), DEFAULT_SNAPSHOT_TIMEOUT);
    }

    /**
     * The full constructor; every other one delegates here.
     *
     * @param servers the {@code host:port} Kafka bootstrap string
     * @param topicNamespace topic-name prefix isolating this transport's topics (empty for production)
     * @param ttl the adapter-group lease TTL; at least one second
     * @param serverId        this UI-server instance's reply identity — its {@code swp.snap.resp.<uiServerId>}
     *                        topic (issue #44). Must be unique per concurrently-running UI server.
     * @param snapshotTimeoutValue how long a cross-process snapshot request waits before failing closed (a
     *                        test uses a short value; the no-owner case resolves as a timeout).
     * @throws IllegalArgumentException if {@code ttl} is null or shorter than one second
     */
    public KafkaTransport(final String servers, final String topicNamespace, final Duration ttl,
            final String serverId, final Duration snapshotTimeoutValue) {
        // A floor of 1 s keeps the per-op lease bounds (send ≤ TTL/3, ack + read-back ≤ TTL/4 each) meaningful
        // — a sub-second TTL would round them to ~0 and break the "one heartbeat < TTL" guarantee — and
        // matches the design (TTL ≈ 3× the seconds-scale demand-poll heartbeat).
        if (ttl == null || ttl.toMillis() < 1000) {
            throw new IllegalArgumentException("lease TTL must be >= 1s: " + ttl);
        }
        this.bootstrapServers = servers;
        this.namespace = topicNamespace;
        this.leaseTtl = ttl;
        this.replyServerId = Objects.requireNonNull(serverId, "serverId");
        this.snapshotTimeout = Objects.requireNonNull(snapshotTimeoutValue, "snapshotTimeoutValue");
    }

    private static int partitionOf(final RecordKey key) {
        return Math.floorMod(key.value().hashCode(), PARTITIONS);
    }

    /** The delta's key, or null for a table-wide {@code Clear}. */
    private static @Nullable RecordKey keyOf(final RecordDelta delta) {
        return switch (delta) {
            case Upsert u -> u.key();
            case Patch p -> p.key();
            case Delete d -> d.key();
            case Clear ignored -> null;
        };
    }

    private String topicFor(final String tableId) {
        return namespace.isEmpty() ? "swp.records." + tableId : namespace + ".swp.records." + tableId;
    }

    /** One partition's seq counter, and the monitor that orders seq assignment with the enqueue. */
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

    private Producer<byte[], byte[]> producer() {
        Producer<byte[], byte[]> p = producer;
        if (p == null) {
            synchronized (producerLock) {
                p = producer;
                if (p == null) {
                    p = new KafkaProducer<>(producerProps());
                    producer = p;
                }
            }
        }
        return p;
    }

    private Admin admin() {
        Admin a = admin;
        if (a == null) {
            synchronized (adminLock) {
                a = admin;
                if (a == null) {
                    final Properties props = new Properties();
                    props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
                    a = Admin.create(props);
                    admin = a;
                }
            }
        }
        return a;
    }

    private Properties producerProps() {
        final Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        // Idempotence + ordered enqueue (under the per-partition lock) keeps each partition's seq
        // contiguous through retries — no reordering, no duplicate offsets.
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        return props;
    }

    /**
     * Creates the table's topic with {@value #PARTITIONS} partitions, exactly once and before any
     * caller proceeds. The creation runs inside {@code computeIfAbsent} so a concurrent first-use of
     * the same table blocks until the topic exists (rather than racing ahead to send/assign against a
     * not-yet-created topic); a creation failure leaves the table un-marked so the next call retries.
     */
    private void ensureTopic(final String tableId) {
        ensuredTopics.computeIfAbsent(tableId, t -> {
            createTopic(topicFor(t));
            return Boolean.TRUE;
        });
    }

    private void createTopic(final String topic) {
        try {
            admin().createTopics(List.of(new NewTopic(topic, PARTITIONS, REPLICATION_FACTOR)))
                    .all().get();
        } catch (final ExecutionException e) {
            if (!(e.getCause() instanceof TopicExistsException)) {
                throw new IllegalStateException("could not create topic " + topic, e);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted creating topic " + topic, e);
        }
    }

    @Override
    public RecordPublisher recordPublisher(final String tableId) {
        ensureTopic(tableId);
        final PartitionSeq[] seqs = seqArray(tableId);
        final String topic = topicFor(tableId);
        return new RecordPublisher() {
            @Override
            public void publish(final RecordDelta delta, final long srcTimestampMicros) {
                publish(delta, srcTimestampMicros, 0L); // unfenced
            }

            @Override
            public void publish(final RecordDelta delta, final long srcTimestampMicros,
                    final long leaseEpoch) {
                final RecordKey key = keyOf(delta);
                if (key == null) {
                    // Clear — one table-wide reset record (no seq) on partition 0 so a consumer reading
                    // all partitions delivers exactly one onClear. A partitioned log can't order this
                    // Clear against concurrent deltas on partitions 1..N-1, so it carries a per-partition
                    // clear-watermark (the high-water seq as of now); the consumer floors each partition
                    // to it, dropping pre-Clear deltas that arrive after the Clear. Sources publish Clear
                    // quiescently (no concurrent same-table deltas), so reading the counters un-locked
                    // captures the exact high-water. The lease epoch is carried so a superseded holder's
                    // Clear is fenced like its deltas (issue #44).
                    final Headers headers = new RecordHeaders()
                            .add(HEADER_CLEAR_WATERMARK, packWatermark(seqs));
                    addLeaseEpoch(headers, leaseEpoch);
                    send(topic, 0, null, BusRecordCodec.encode(delta), headers);
                    return;
                }
                final int partition = partitionOf(key);
                // Serialize seq assignment + enqueue per (table, partition) so concurrent same-key
                // publishes get a single monotonic order on the wire (mirrors InProcTransport).
                synchronized (seqs[partition]) {
                    final long seq = seqs[partition].value.incrementAndGet();
                    send(topic, partition, key.value(), BusRecordCodec.encode(delta),
                            deltaHeaders(seq, srcTimestampMicros, leaseEpoch));
                }
            }

            @Override
            public void status(final TableStatus status) {
                final Headers headers = new RecordHeaders()
                        .add(HEADER_STATUS_STATE, status.state().name().getBytes(StandardCharsets.UTF_8))
                        .add(HEADER_STATUS_DETAIL, status.detail().getBytes(StandardCharsets.UTF_8));
                send(topic, 0, null, new byte[0], headers);
            }

            @Override
            public void close() {
                // no-op: the producer is shared and closed by KafkaTransport.close()
            }
        };
    }

    /**
     * Test seam: publish a record with an explicit partition and seq, bypassing the per-partition
     * counter — simulates a producer/bus that skips ({@code seq} jump) or replays ({@code seq} repeat)
     * a sequence, so the consumer's gap/duplicate detection can be exercised (in-proc cannot, being
     * lossless by construction).
     */
    void injectDelta(final String tableId, final int partition, final long seq,
            final long srcTimestampMicros, final RecordDelta delta) {
        injectDelta(tableId, partition, seq, srcTimestampMicros, 0L, delta);
    }

    /** Test seam: publish a delta with an explicit seq AND lease epoch, to exercise the #44 record fence. */
    void injectDelta(final String tableId, final int partition, final long seq,
            final long srcTimestampMicros, final long leaseEpoch, final RecordDelta delta) {
        ensureTopic(tableId);
        final RecordKey key = keyOf(delta);
        send(topicFor(tableId), partition, key == null ? null : key.value(),
                BusRecordCodec.encode(delta), deltaHeaders(seq, srcTimestampMicros, leaseEpoch));
    }

    /**
     * Test seam: publish a Clear carrying an explicit per-partition clear-watermark, independent of the
     * publisher's seq counters — so the consumer's per-partition flooring (suppression of pre-Clear
     * stragglers that arrive after the Clear) can be exercised deterministically.
     */
    void injectClear(final String tableId, final long[] clearWatermark) {
        ensureTopic(tableId);
        final Headers headers = new RecordHeaders().add(HEADER_CLEAR_WATERMARK, packWatermark(clearWatermark));
        send(topicFor(tableId), 0, null, BusRecordCodec.encode(new Clear()), headers);
    }

    // Fire-and-forget: send returns a Future we deliberately don't block on — ordering and retries
    // are handled by the idempotent producer, and per-record failures surface through the callback.
    // `key` is null for an unkeyed record (a Clear, a status), and `value` for a tombstone.
    @SuppressWarnings("FutureReturnValueIgnored")
    private void send(final String topic, final int partition, final @Nullable String key,
            final byte @Nullable [] value, final Headers headers) {
        final byte[] keyBytes = key == null ? null : key.getBytes(StandardCharsets.UTF_8);
        producer().send(new ProducerRecord<>(topic, partition, keyBytes, value, headers), (md, ex) -> {
            if (ex != null) {
                LOG.log(System.Logger.Level.ERROR, () -> "bus send failed for " + topic, ex);
            }
        });
    }

    private static Headers deltaHeaders(final long seq, final long srcTimestampMicros,
            final long leaseEpoch) {
        final Headers headers = new RecordHeaders()
                .add(new RecordHeader(HEADER_SEQ, longToBytes(seq)))
                .add(new RecordHeader(HEADER_SRC_TS, longToBytes(srcTimestampMicros)));
        addLeaseEpoch(headers, leaseEpoch);
        return headers;
    }

    /** Stamp the lease epoch (issue #44), but only when fenced ({@code > 0}) — a non-singleton source's
     *  records stay header-free and read back as epoch 0 (unfenced). */
    private static void addLeaseEpoch(final Headers headers, final long leaseEpoch) {
        if (leaseEpoch != 0L) {
            headers.add(new RecordHeader(HEADER_LEASE_EPOCH, longToBytes(leaseEpoch)));
        }
    }

    /**
     * Subscribe to a table's delta stream, delivering only records with {@code seq >} the per-partition
     * watermark. The consumer assigns all partitions and reads from the beginning, but seeds each
     * partition's last-seen seq with the watermark — so already-snapshotted records (seq ≤ watermark)
     * are suppressed through the same path as duplicates, and only post-watermark deltas surface (with
     * gap detection relative to the watermark). An empty watermark (the no-arg overload) seeds 0, a
     * stateless first read of the whole retained stream. (Reading-then-suppressing rather than seeking
     * past the watermark by offset keeps it lossless without a seq→offset index; retention bounds the
     * volume scanned, and snapshot-then-deltas is the recovery story beyond retention.) A Clear already
     * reflected in the resume watermark (its clear-watermark ≤ the watermark on every partition) is
     * likewise suppressed, so resuming never replays a Clear the snapshot already accounts for.
     */
    @Override
    public RecordSubscription subscribeRecords(
            final String tableId, final Map<Integer, Long> fromWatermark, final RecordHandler handler) {
        return subscribeRecords(tableId, fromWatermark, 0L, handler);
    }

    @Override
    public RecordSubscription subscribeRecords(final String tableId, final Map<Integer, Long> fromWatermark,
            final long fromEpoch, final RecordHandler handler) {
        ensureTopic(tableId);
        final KafkaSubscription subscription =
                new KafkaSubscription(tableId, fromWatermark, fromEpoch, handler);
        subscriptions.add(subscription);
        subscription.start();
        return subscription;
    }

    @Override
    public SnapshotServer snapshotServer(final String tableId, final SnapshotProvider provider) {
        return snapshotServer(tableId, 0L, provider);
    }

    /**
     * Registers a provider and starts (once) a per-table FAN-OUT request consumer (issue #44 slice 3): a
     * unique group, {@code seekToEnd}-positioned before returning, so EVERY member that registered a
     * provider for the table sees every request for it. A stale/lower-epoch provider drops the request; the
     * valid holder responds (fenced by {@code leaseEpoch}). Closing the returned handle deregisters + stops
     * consuming — so a superseded holder (its {@code SnapshotServer} closed on step-down) stops serving.
     */
    @Override
    public SnapshotServer snapshotServer(final String tableId, final long leaseEpoch,
            final SnapshotProvider provider) {
        providersByTable.put(tableId, provider);
        epochByTable.put(tableId, leaseEpoch);
        snapshotRequestConsumers.computeIfAbsent(tableId, t -> {
            ensureEventTopic(snapReqTopic(t)); // exist before the consumer assigns + seeks to its end
            final SnapshotRequestConsumer consumer = new SnapshotRequestConsumer(t);
            consumer.start();
            return consumer;
        });
        return () -> {
            if (providersByTable.remove(tableId, provider)) {
                epochByTable.remove(tableId);
                final SnapshotRequestConsumer consumer = snapshotRequestConsumers.remove(tableId);
                if (consumer != null) {
                    consumer.close();
                }
            }
        };
    }

    /**
     * Requests a snapshot from the owning adapter over Kafka (issue #44 slice 3): ensures the reply consumer
     * + the per-table request topic, registers a correlation-keyed pending future (with a fail-closed
     * timeout), and publishes the request (headers) to {@code swp.snap.req.<tableId>}. The owner streams
     * chunks back on {@code swp.snap.resp.<uiServerId>}; the reply consumer assembles them (fencing a stale
     * responder by {@code fromEpoch}). No owner ⇒ no reply ⇒ the timeout completes exceptionally.
     * {@code adapterGroup} is not used for routing — table ids are globally unique and only owners consume.
     */
    @Override
    public CompletionStage<SnapshotResponse> requestSnapshot(
            final String adapterGroup, final String tableId, final SnapshotRequest request) {
        ensureResponseConsumer();
        ensureEventTopic(snapReqTopic(tableId));
        final String corr = UUID.randomUUID().toString();
        final PendingSnapshot pending = new PendingSnapshot(tableId, request.fromEpoch());
        pendingSnapshots.put(corr, pending);
        pending.timeout = snapshotScheduler().schedule(() -> {
            final PendingSnapshot p = pendingSnapshots.remove(corr);
            if (p != null) {
                p.future.completeExceptionally(new TimeoutException(
                        "no snapshot provider served table " + tableId + " within " + snapshotTimeout));
            }
        }, snapshotTimeout.toMillis(), TimeUnit.MILLISECONDS);
        final Headers headers = new RecordHeaders()
                .add(new RecordHeader(HEADER_SNAP_CORR, corr.getBytes(StandardCharsets.UTF_8)))
                .add(new RecordHeader(HEADER_SNAP_TABLE, tableId.getBytes(StandardCharsets.UTF_8)))
                .add(new RecordHeader(HEADER_SNAP_UI, replyServerId.getBytes(StandardCharsets.UTF_8)))
                .add(new RecordHeader(HEADER_SNAP_FROM_EPOCH, longToBytes(request.fromEpoch())));
        send(snapReqTopic(tableId), 0, corr, new byte[0], headers);
        return pending.future;
    }

    private String snapReqTopic(final String tableId) {
        return namespace.isEmpty() ? "swp.snap.req." + tableId : namespace + ".swp.snap.req." + tableId;
    }

    private String snapRespTopic(final String serverId) {
        return namespace.isEmpty() ? "swp.snap.resp." + serverId : namespace + ".swp.snap.resp." + serverId;
    }

    private void ensureResponseConsumer() {
        synchronized (snapshotLock) {
            if (snapshotResponseConsumer == null) {
                ensureEventTopic(snapRespTopic(replyServerId));
                final SnapshotResponseConsumer consumer = new SnapshotResponseConsumer();
                consumer.start();
                snapshotResponseConsumer = consumer;
            }
        }
    }

    /** Create a single-partition, delete-retention event topic (idempotent) — reused for req/resp topics. */
    private void ensureEventTopic(final String topic) {
        ensuredTopics.computeIfAbsent("event:" + topic, ignored -> {
            createEventTopic(topic);
            return Boolean.TRUE;
        });
    }

    // Each reads its field under the lock close() clears it under: read after the lock was released, a
    // close() in between handed the caller null.
    private ScheduledExecutorService snapshotScheduler() {
        synchronized (snapshotExecLock) {
            ensureSnapshotExecutorsLocked();
            return Objects.requireNonNull(snapshotScheduler, "ensureSnapshotExecutorsLocked set it, under this lock");
        }
    }

    private ExecutorService snapshotServeExecutor() {
        synchronized (snapshotExecLock) {
            ensureSnapshotExecutorsLocked();
            return Objects.requireNonNull(snapshotServeExecutor,
                    "ensureSnapshotExecutorsLocked set it, under this lock");
        }
    }

    /** Create both snapshot executors if they are not there. The caller holds {@code snapshotExecLock}. */
    private void ensureSnapshotExecutorsLocked() {
        if (snapshotScheduler == null) {
            snapshotScheduler = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "kafka-snap-timeout"));
            // BOUNDED serve concurrency AND queue (issue #44 slice 3): a full-table snapshot is expensive
            // (it materializes the row set), so a gap storm or a noisy requester must not spawn unbounded
            // concurrent serves, OS threads, OR queued tasks (many for requesters that already timed out).
            // Overflow is DISCARDED (logged) — the requester times out and retries: natural backpressure.
            snapshotServeExecutor = new ThreadPoolExecutor(SNAPSHOT_SERVE_THREADS, SNAPSHOT_SERVE_THREADS,
                    0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(SNAPSHOT_SERVE_QUEUE),
                    r -> daemon(r, "kafka-snap-serve"),
                    (r, executor) -> LOG.log(System.Logger.Level.WARNING,
                            () -> "snapshot serve rejected (overloaded); the requester will time out + retry"));
        }
    }

    private static Thread daemon(final Runnable runnable, final String name) {
        final Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    /** Serve a snapshot (off the request-consumer thread): stream the provider's rows in size-capped chunks. */
    private void serveSnapshot(final String corr, final String tableId, final String requesterId,
            final long epoch, final SnapshotProvider provider) {
        // Re-fence: a serve queued just before this holder lost the lease (its provider deregistered on
        // step-down) must NOT answer — go silent so the requester routes to the new owner (issue #44).
        if (!stillServing(tableId, provider, epoch)) {
            return;
        }
        final String respTopic = snapRespTopic(requesterId);
        final String serveId = UUID.randomUUID().toString();
        ensureEventTopic(respTopic);
        long chunkSeq = 0;
        try {
            final Map<Integer, Long> watermark = watermarkOf(tableId); // captured BEFORE reading rows
            final List<TableRecord> rows = provider.rows(new SnapshotRequest(epoch));
            // Re-fence AFTER the (possibly slow, blocking) provider read: the lease can be lost while
            // provider.rows() runs, so every send below — data, empty terminal, over-cap, error — must be
            // gated, not just the data chunks. A superseded holder answers NOTHING (issue #44 slice 3).
            if (!stillServing(tableId, provider, epoch)) {
                return;
            }
            if (rows.size() > SNAPSHOT_MAX_ROWS) {
                sendChunk(respTopic, corr, serveId, chunkSeq, List.of(), true, Map.of(), epoch, true,
                        "snapshot exceeds " + SNAPSHOT_MAX_ROWS + " rows");
                return;
            }
            final int n = rows.size();
            for (int i = 0; i < n; i += SNAPSHOT_CHUNK_ROWS) {
                if (!stillServing(tableId, provider, epoch)) {
                    return; // superseded mid-stream — stop; the requester sees no terminal and re-routes
                }
                final int end = Math.min(i + SNAPSHOT_CHUNK_ROWS, n);
                final boolean last = end == n;
                sendChunk(respTopic, corr, serveId, chunkSeq++, rows.subList(i, end), last,
                        last ? watermark : Map.of(), epoch, false, "");
            }
            if (n == 0) { // an empty snapshot still needs a terminal chunk carrying the watermark
                sendChunk(respTopic, corr, serveId, chunkSeq, List.of(), true, watermark, epoch, false, "");
            }
        } catch (final RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, () -> "snapshot serve failed for " + tableId, e);
            if (stillServing(tableId, provider, epoch)) { // don't let a superseded holder even signal an error
                sendChunk(respTopic, corr, serveId, chunkSeq, List.of(), true, Map.of(), epoch, true,
                        e.toString());
            }
        }
    }

    /**
     * Whether this transport still holds the exact registration + epoch it accepted the request under. A
     * step-down deregisters the provider (and drops its epoch), so a serve queued on the executor just before
     * the lease was lost fails this check and stays silent — the superseded-holder fence extends to in-flight
     * serves, not just newly-arriving requests (issue #44 slice 3).
     */
    private boolean stillServing(final String tableId, final SnapshotProvider provider, final long epoch) {
        // Identity, not equals: the question is whether THIS registration is still the one served.
        @SuppressWarnings("ReferenceEquality")
        final boolean sameRegistration = providersByTable.get(tableId) == provider;
        return sameRegistration && epochByTable.getOrDefault(tableId, -1L) == epoch;
    }

    private void sendChunk(final String respTopic, final String corr, final String serveId, final long chunkSeq,
            final List<TableRecord> rows, final boolean last, final Map<Integer, Long> highWater,
            final long epoch, final boolean error, final String errorMessage) {
        send(respTopic, 0, corr,
                BusSnapshotCodec.encode(corr, serveId, chunkSeq, rows, last, highWater, epoch, error, errorMessage),
                new RecordHeaders());
    }

    /**
     * Captures the per-partition high-water seq under the same per-partition lock publish holds (like the
     * in-proc oracle), so the counter is never read between an increment and its matching enqueue — a
     * provider fed on the publish path reflects every record up to the watermark.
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

    /**
     * Publishes this UI server's demand onto the compacted {@code swp.demand} topic, keyed by
     * {@code uiServerId} so compaction keeps only its latest set; {@link DemandPublisher#close()} writes a
     * tombstone (null value) to retract it. The local materializer is started here too so a single-process
     * publisher reads its own writes back (eventually).
     */
    @Override
    public DemandPublisher demandPublisher(final String uiServerId) {
        ensureDemandInfra();
        return new DemandPublisher() {
            @Override
            public void demand(final Set<String> tableIds) {
                publishDemand(uiServerId, encodeDemand(tableIds));
            }

            @Override
            public void close() {
                publishDemand(uiServerId, null);   // tombstone: retract this server's demand
            }
        };
    }

    /**
     * The union of demanded tables across UI servers, from the locally-materialized view of the compacted
     * topic. Eventually consistent: it reflects demand the background consumer has processed so far, so a
     * just-published change may take a poll cycle to appear (the plugin host's demand router re-polls).
     */
    @Override
    public DemandView demandView() {
        ensureDemandInfra();
        return new DemandView() {
            @Override
            public Set<String> demandedTables() {
                final Set<String> union = new HashSet<>();
                for (final Set<String> demanded : demandByServer.values()) {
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

    /** Notify demand-change listeners after the materializer applied a batch; a listener failure is contained. */
    private void fireDemandChanged() {
        for (final Runnable listener : demandListeners) {
            try {
                listener.run();
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "demand-change listener failed", e);
            }
        }
    }

    /** Ensure the compacted demand topic exists and the materializing consumer is running. Once only. */
    private void ensureDemandInfra() {
        synchronized (demandLock) {
            if (demandConsumer == null) {
                createCompactedTopic(demandTopic());
                final DemandConsumer consumer = new DemandConsumer();
                consumer.start();
                demandConsumer = consumer;
            }
        }
    }

    private void publishDemand(final String uiServerId, final byte @Nullable [] value) {
        // Single partition (0): total order, trivial materialization. value == null is a compaction tombstone.
        send(demandTopic(), 0, uiServerId, value, new RecordHeaders());
    }

    private String demandTopic() {
        return namespace.isEmpty() ? "swp.demand" : namespace + ".swp.demand";
    }

    /** Sorted, newline-joined table ids; empty set → empty value. Table ids never contain {@code '\n'}. */
    private static byte[] encodeDemand(final Set<String> tableIds) {
        return String.join("\n", new TreeSet<>(tableIds)).getBytes(StandardCharsets.UTF_8);
    }

    /** Package-private so {@code KafkaDemandCodecTest} can pin the duplicate tolerance directly (#195). */
    static Set<String> decodeDemand(final byte[] value) {
        final String joined = new String(value, StandardCharsets.UTF_8);
        // NOT Set.of(...), which throws IllegalArgumentException on a duplicate element. Today's
        // encodeDemand builds from a TreeSet and cannot emit one, but this is a compacted topic any
        // producer version can write to, and a decoder that throws on a value it merely dislikes is
        // how one record took the whole demand plane down (#195).
        return joined.isEmpty()
                ? Set.of()
                : Arrays.stream(joined.split("\n")).collect(Collectors.toUnmodifiableSet());
    }

    private void createCompactedTopic(final String topic) {
        try {
            admin().createTopics(List.of(new NewTopic(topic, 1, REPLICATION_FACTOR)
                            .configs(Map.of(TopicConfig.CLEANUP_POLICY_CONFIG,
                                    TopicConfig.CLEANUP_POLICY_COMPACT))))
                    .all().get();
        } catch (final ExecutionException e) {
            if (!(e.getCause() instanceof TopicExistsException)) {
                throw new IllegalStateException("could not create topic " + topic, e);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted creating topic " + topic, e);
        }
    }

    @Override
    public NotificationPublisher notificationPublisher(final String adapterGroup) {
        final String topic = notifyTopic(adapterGroup);
        return new NotificationPublisher() {
            @Override
            public void publish(final BusNotification notification) {
                // Lazily create the topic on the FIRST publish (like the record path) — never at
                // notificationPublisher() time, so wiring the sink at adapter start doesn't block on the
                // broker. Single partition (0): total order for this low-volume event stream. Key =
                // notification id (the log key; the client dedupes on it after an at-least-once redelivery).
                ensureNotifyTopic(adapterGroup);
                send(topic, 0, notification.id(), BusNotificationCodec.encode(notification),
                        new RecordHeaders());
            }

            @Override
            public void close() {
                // no-op: the producer is shared and closed by KafkaTransport.close()
            }
        };
    }

    @Override
    public NotificationSubscription subscribeNotifications(
            final String uiServerId, final String adapterGroup, final NotificationHandler handler) {
        ensureNotifyTopic(adapterGroup);
        final NotificationConsumer consumer = new NotificationConsumer(uiServerId, adapterGroup, handler);
        notificationConsumers.add(consumer);
        consumer.start();
        return consumer;
    }

    private String notifyTopic(final String adapterGroup) {
        return namespace.isEmpty() ? "swp.notify." + adapterGroup : namespace + ".swp.notify." + adapterGroup;
    }

    /** Ensure the (single-partition, delete-retention) notification topic for a group exists. Once only. */
    private void ensureNotifyTopic(final String adapterGroup) {
        ensuredNotifyGroups.computeIfAbsent(adapterGroup, g -> {
            createEventTopic(notifyTopic(g));
            return Boolean.TRUE;
        });
    }

    /** A single-partition (total-order), delete-retention topic for a low-volume event stream. */
    private void createEventTopic(final String topic) {
        try {
            admin().createTopics(List.of(new NewTopic(topic, 1, REPLICATION_FACTOR))).all().get();
        } catch (final ExecutionException e) {
            if (!(e.getCause() instanceof TopicExistsException)) {
                throw new IllegalStateException("could not create topic " + topic, e);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted creating topic " + topic, e);
        }
    }

    /**
     * Bounded broker liveness probe (the "bus connected" readiness signal): a {@code describeCluster}
     * capped at {@link #CONNECT_PROBE_TIMEOUT}. Returns {@code false} rather than throwing on any
     * failure or timeout so it can never block or break {@code /health/ready}.
     */
    @Override
    public boolean isConnected() {
        try {
            admin().describeCluster().nodes()
                    .get(CONNECT_PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (final Exception e) {
            LOG.log(System.Logger.Level.DEBUG, () -> "bus liveness probe failed", e);
            return false;
        }
    }

    /**
     * Adapter-group single-active election over Kafka (issue #44): a {@link KafkaLeaseManager} backed by the
     * single-partition, delete-retention, {@code LogAppendTime} {@code swp.lock} log. Lazily created once
     * (its folding consumer + topic ensure/verify) and shared across sources — the epoch it hands out is the
     * fencing token for the record path (slice 2). Reuses this transport's producer + admin.
     */
    private String lockTopic() {
        return namespace.isEmpty() ? "swp.lock" : namespace + ".swp.lock";
    }

    @Override
    public LeaseManager leaseManager() {
        KafkaLeaseManager m = leaseManagerImpl;
        if (m == null) {
            synchronized (leaseLock) {
                m = leaseManagerImpl;
                if (m == null) {
                    // The lease uses this transport's shared admin for the one-time topic ensure/verify, but
                    // its OWN producer (bounded max.block.ms) so a broker stall can't hang the heartbeat.
                    m = new KafkaLeaseManager(bootstrapServers, lockTopic(), leaseTtl, Clock.systemUTC(),
                            admin());
                    leaseManagerImpl = m;
                }
            }
        }
        return m;
    }

    @Override
    public void close() {
        closeConsumers();
        failPendingSnapshots();
        closeExecutorsAndClients();
    }

    /** The lease, demand, subscription, notification and snapshot consumers, in that order. */
    private void closeConsumers() {
        synchronized (leaseLock) {
            if (leaseManagerImpl != null) {
                leaseManagerImpl.close(); // closes only its consumer; the producer/admin are closed below
                leaseManagerImpl = null;
            }
        }
        synchronized (demandLock) {
            if (demandConsumer != null) {
                demandConsumer.close();
                demandConsumer = null;
            }
        }
        for (final KafkaSubscription subscription : subscriptions) {
            subscription.close();
        }
        subscriptions.clear();
        for (final NotificationConsumer consumer : notificationConsumers) {
            consumer.close();
        }
        notificationConsumers.clear();
        for (final SnapshotRequestConsumer consumer : snapshotRequestConsumers.values()) {
            consumer.close();
        }
        snapshotRequestConsumers.clear();
        synchronized (snapshotLock) {
            if (snapshotResponseConsumer != null) {
                snapshotResponseConsumer.close();
                snapshotResponseConsumer = null;
            }
        }
    }

    /** Every snapshot still awaiting its response fails: the transport that would deliver it is gone. */
    private void failPendingSnapshots() {
        for (final PendingSnapshot pending : pendingSnapshots.values()) {
            if (pending.timeout != null) {
                pending.timeout.cancel(false);
            }
            pending.future.completeExceptionally(new IllegalStateException("transport closed"));
        }
        pendingSnapshots.clear();
    }

    /** The snapshot executors, then the producer, then the admin client. */
    private void closeExecutorsAndClients() {
        synchronized (snapshotExecLock) {
            if (snapshotScheduler != null) {
                snapshotScheduler.shutdownNow();
                snapshotScheduler = null;
            }
            if (snapshotServeExecutor != null) {
                snapshotServeExecutor.shutdownNow();
                snapshotServeExecutor = null;
            }
        }
        synchronized (producerLock) {
            if (producer != null) {
                producer.close();
                producer = null;
            }
        }
        synchronized (adminLock) {
            if (admin != null) {
                admin.close();
                admin = null;
            }
        }
    }

    private static byte[] longToBytes(final long value) {
        return ByteBuffer.allocate(Long.BYTES).putLong(value).array();
    }

    private static long bytesToLong(final byte[] bytes) {
        return ByteBuffer.wrap(bytes).getLong();
    }

    /** Packs the current per-partition seqs into {@value #PARTITIONS} big-endian longs (partition order). */
    private static byte[] packWatermark(final PartitionSeq[] seqs) {
        final long[] values = new long[PARTITIONS];
        for (int p = 0; p < PARTITIONS; p++) {
            values[p] = seqs[p].value.get();
        }
        return packWatermark(values);
    }

    private static byte[] packWatermark(final long[] values) {
        final ByteBuffer buffer = ByteBuffer.allocate(PARTITIONS * Long.BYTES);
        for (int p = 0; p < PARTITIONS; p++) {
            buffer.putLong(values[p]);
        }
        return buffer.array();
    }

    /**
     * Reads the packed clear-watermark back into a per-partition array (inverse of {@link #packWatermark}).
     * Length is validated by the caller ({@code clearWatermarkOf}); the {@code remaining()} bound is a
     * belt-and-suspenders guard.
     */
    private static long[] unpackWatermark(final byte[] bytes) {
        final ByteBuffer buffer = ByteBuffer.wrap(bytes);
        final long[] watermark = new long[PARTITIONS];
        for (int p = 0; p < PARTITIONS && buffer.remaining() >= Long.BYTES; p++) {
            watermark[p] = buffer.getLong();
        }
        return watermark;
    }

    /**
     * One table's consumer: assigns all partitions, reads from the start, detects gaps/duplicates, and
     * suppresses everything at or below the per-partition watermark it was opened with (snapshot resume)
     * — including a Clear whose clear-watermark that resume watermark already covers, so a Clear already
     * reflected in the applied snapshot is not replayed onto the resumed subscriber (which would wipe it).
     */
    private final class KafkaSubscription implements RecordSubscription {

        private final String tableId;
        private final RecordHandler handler;
        private final KafkaConsumer<byte[], byte[]> consumer;
        private final long[] lastSeq = new long[PARTITIONS];
        // The watermark this subscription was opened with (the snapshot resume point). lastSeq mutates
        // as deltas arrive; this stays fixed, so a replayed Clear can be tested against the snapshot the
        // caller actually applied — not against how far the live stream has since advanced.
        private final long[] initialWatermark = new long[PARTITIONS];
        // True iff this subscription resumed from a snapshot (a non-empty watermark). A stateless first
        // read (the no-arg overload → empty map) has applied no snapshot, so it must see every Clear; only
        // a resume suppresses a Clear the snapshot already reflects. The two are otherwise indistinguishable
        // when the watermark is all-zeros (a table whose only event so far is a Clear).
        private final boolean resumedFromSnapshot;
        private final Thread thread;
        private volatile boolean running = true;
        // The highest lease epoch seen on this subscription (issue #44); seeded from the subscribe-time
        // fromEpoch. Touched only on the single consumer thread (deliver), so a plain field is safe.
        private long currentEpoch;

        KafkaSubscription(final String table, final Map<Integer, Long> fromWatermark,
                final long fromEpoch, final RecordHandler recordHandler) {
            this.tableId = table;
            this.handler = recordHandler;
            this.currentEpoch = fromEpoch;
            this.resumedFromSnapshot = !fromWatermark.isEmpty();
            for (int p = 0; p < PARTITIONS; p++) {
                this.lastSeq[p] = fromWatermark.getOrDefault(p, 0L);
                this.initialWatermark[p] = this.lastSeq[p];
            }
            this.consumer = new KafkaConsumer<>(consumerProps());
            this.thread = new Thread(this::run, "kafka-sub-" + tableId + "-" + subscriberIds.incrementAndGet());
            this.thread.setDaemon(true);
        }

        private Properties consumerProps() {
            final Properties props = new Properties();
            props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            props.put(ConsumerConfig.GROUP_ID_CONFIG, "sub-" + topicFor(tableId) + "-" + subscriberIds.get());
            props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
            props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
            return props;
        }

        void start() {
            final String topic = topicFor(tableId);
            final List<TopicPartition> partitions = new ArrayList<>(PARTITIONS);
            for (int i = 0; i < PARTITIONS; i++) {
                partitions.add(new TopicPartition(topic, i));
            }
            // Manual assignment + seek-to-beginning: deterministic, no consumer-group rebalance latency.
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            thread.start();
        }

        private void run() {
            try {
                while (running) {
                    final ConsumerRecords<byte[], byte[]> records = consumer.poll(POLL_TIMEOUT);
                    for (final ConsumerRecord<byte[], byte[]> record : records) {
                        // NOT per-record contained, deliberately — see #196. `deliver` advances
                        // lastSeq and currentEpoch BEFORE calling the handler, so swallowing a
                        // handler failure here would leave the watermark past a record the
                        // subscriber never received: no gap, no re-snapshot, and a table that
                        // diverges silently instead of stopping. A freeze is worse than an error
                        // and better than wrong data, so containment here waits on the reordering.
                        deliver(record);
                    }
                }
            } catch (final WakeupException expected) {
                // close() was called — fall through and release the consumer.
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, () -> "consumer loop failed for " + tableId, e);
            } finally {
                consumer.close();
            }
        }

        private void deliver(final ConsumerRecord<byte[], byte[]> record) {
            final Header stateHeader = record.headers().lastHeader(HEADER_STATUS_STATE);
            if (stateHeader != null) {
                deliverStatus(record, stateHeader);
                return;
            }
            final RecordDelta delta;
            try {
                delta = BusRecordCodec.decode(record.value());
            } catch (final IllegalArgumentException malformed) {
                LOG.log(System.Logger.Level.WARNING,
                        () -> "dropping malformed bus record on " + tableId, malformed);
                return;
            }
            if (!passesEpochFence(record)) {
                return;
            }
            if (delta instanceof Clear) {
                deliverClear(record);
                return;
            }
            final int partition = record.partition();
            final long seq = readLong(record.headers(), HEADER_SEQ);
            final long srcTs = readLong(record.headers(), HEADER_SRC_TS);
            if (seq <= lastSeq[partition]) {
                return; // duplicate / replay — suppress
            }
            final long expected = lastSeq[partition] + 1;
            if (seq > expected) {
                handler.onGap(partition, expected, seq);
            }
            lastSeq[partition] = seq;
            handler.onDelta(partition, seq, srcTs, delta);
        }

        private void deliverStatus(final ConsumerRecord<byte[], byte[]> record, final Header stateHeader) {
            final TableStatus.State state =
                    TableStatus.State.valueOf(new String(stateHeader.value(), StandardCharsets.UTF_8));
            final Header detail = record.headers().lastHeader(HEADER_STATUS_DETAIL);
            final String text = detail == null ? "" : new String(detail.value(), StandardCharsets.UTF_8);
            handler.onStatus(new TableStatus(state, text));
        }

        /**
         * The lease-epoch fence (issue #44), applied to deltas AND Clear (before the Clear branch, so a
         * superseded holder's stale Clear can't wipe state / mutate lastSeq). Epoch 0 = unfenced.
         *
         * @return false when the record is consumed here: a straggler discarded, or a takeover signalled
         */
        private boolean passesEpochFence(final ConsumerRecord<byte[], byte[]> record) {
            final long epoch = readLong(record.headers(), HEADER_LEASE_EPOCH);
            if (epoch != 0L && epoch < currentEpoch) {
                return false; // a superseded (lower-epoch) holder's straggler — discard, touch nothing
            }
            if (epoch > currentEpoch) {
                final boolean takeover = currentEpoch != 0L; // 0 → first-epoch adoption, not a failover
                currentEpoch = epoch;
                if (takeover) {
                    // A singleton source failed over to a new adapter process (its seqs reset). The record's
                    // own seq is below the stale watermark and would be dropped anyway; the subscriber
                    // re-establishes from the new holder (SourceTableFeed re-snapshots + resubscribes at this
                    // epoch, which is authoritative cross-Kafka once snapshot routing lands, #44 slice 3).
                    handler.onTakeover(epoch);
                    return false;
                }
                // adopt-first-epoch: fall through and process this record normally.
            }
            return true;
        }

        private void deliverClear(final ConsumerRecord<byte[], byte[]> record) {
            final long[] watermark = clearWatermarkOf(record);
            if (watermark != null) {
                if (resumedFromSnapshot && covers(initialWatermark, watermark)) {
                    // This Clear is already reflected in the snapshot we resumed from (its
                    // clear-watermark is ≤ the resume watermark on every partition): the post-Clear
                    // rows are in the applied snapshot. Replaying onClear would wipe them while the
                    // rebuilding deltas (seq ≤ watermark) are suppressed below — silent loss. So drop
                    // it; lastSeq already covers this watermark (seeded from the same resume point). A
                    // stateless reader (no snapshot) is excluded — it must see every Clear.
                    return;
                }
                // Floor every partition to the clear-watermark so pre-Clear deltas that arrive after
                // it (read in another partition's order) are suppressed as "duplicates".
                for (int p = 0; p < PARTITIONS; p++) {
                    lastSeq[p] = Math.max(lastSeq[p], watermark[p]);
                }
            }
            handler.onClear();
        }

        private long readLong(final Headers headers, final String name) {
            final Header header = headers.lastHeader(name);
            return header == null ? 0L : bytesToLong(header.value());
        }

        /**
         * The clear-watermark a Clear carries, or {@code null} if absent or malformed (logged). A wrong
         * length is internal corruption / version skew that {@code packWatermark} can't produce; we drop
         * the watermark and deliver the Clear conservatively rather than crash the consumer thread or
         * floor partitions with garbage from a short header's zero-fill.
         */
        private long @Nullable [] clearWatermarkOf(final ConsumerRecord<byte[], byte[]> record) {
            final Header header = record.headers().lastHeader(HEADER_CLEAR_WATERMARK);
            if (header == null) {
                return null;
            }
            final byte[] bytes = header.value();
            if (bytes.length != PARTITIONS * Long.BYTES) {
                LOG.log(System.Logger.Level.WARNING,
                        () -> "ignoring malformed clear-watermark (" + bytes.length + " bytes) on " + tableId);
                return null;
            }
            return unpackWatermark(bytes);
        }

        /** True iff {@code watermark} is ≥ {@code other} on every partition (dominates/covers it). */
        private boolean covers(final long[] watermark, final long[] other) {
            for (int p = 0; p < PARTITIONS; p++) {
                if (watermark[p] < other[p]) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public void close() {
            if (!running) {
                return;
            }
            running = false;
            consumer.wakeup();
            try {
                thread.join(5_000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static @Nullable String headerString(final Headers headers, final String name) {
        final Header header = headers.lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    /**
     * A per-table FAN-OUT consumer of {@code swp.snap.req.<tableId>} on the adapter side (issue #44 slice 3).
     * A UNIQUE group (manual assign, seek-to-end) so EVERY member that registered a provider for the table
     * sees every request; a stale/lower-epoch provider drops it and the valid holder responds. The serve
     * runs off this thread (a slow serialize must not stall request intake). At-most-once (no commit): a
     * request that predates this consumer's start position is missed and the requester times out + retries.
     */
    private final class SnapshotRequestConsumer {

        private final String tableId;
        private final KafkaConsumer<byte[], byte[]> consumer;
        private final Thread thread;
        private volatile boolean running = true;

        SnapshotRequestConsumer(final String table) {
            this.tableId = table;
            final Properties props = new Properties();
            props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            props.put(ConsumerConfig.GROUP_ID_CONFIG,
                    "snap-req-" + snapReqTopic(table) + "-" + System.identityHashCode(this));
            props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
            props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
            this.consumer = new KafkaConsumer<>(props);
            this.thread = new Thread(this::run, "kafka-snap-req-" + table);
            this.thread.setDaemon(true);
        }

        void start() {
            final TopicPartition partition = new TopicPartition(snapReqTopic(tableId), 0);
            consumer.assign(List.of(partition));
            consumer.seekToEnd(List.of(partition));
            consumer.position(partition); // resolve the end now — no request published after start slips ahead
            thread.start();
        }

        private void run() {
            try {
                while (running) {
                    final ConsumerRecords<byte[], byte[]> records = consumer.poll(POLL_TIMEOUT);
                    for (final ConsumerRecord<byte[], byte[]> record : records) {
                        try {
                            handleRequest(record.headers());
                        } catch (final RuntimeException e) {
                            // Isolate a poisoned request: one bad record must not kill the consumer (which
                            // would silently stop this holder from serving every future snapshot).
                            LOG.log(System.Logger.Level.WARNING,
                                    () -> "dropping a bad snapshot request for " + tableId, e);
                        }
                    }
                }
            } catch (final WakeupException expected) {
                // close() called — release below.
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, () -> "snapshot request consumer failed for " + tableId, e);
            } finally {
                consumer.close();
            }
        }

        private void handleRequest(final Headers headers) {
            final String corr = headerString(headers, HEADER_SNAP_CORR);
            final String requesterId = headerString(headers, HEADER_SNAP_UI);
            final long fromEpoch = readLong(headers, HEADER_SNAP_FROM_EPOCH);
            if (corr == null || requesterId == null || !tableId.equals(headerString(headers, HEADER_SNAP_TABLE))) {
                return; // malformed / not this table
            }
            final long epoch = epochByTable.getOrDefault(tableId, 0L);
            final SnapshotProvider provider = providersByTable.get(tableId);
            if (provider == null || epoch < fromEpoch) {
                return; // deregistered concurrently, or a stale/lower-epoch holder — a valid holder responds
            }
            snapshotServeExecutor().execute(() -> serveSnapshot(corr, tableId, requesterId, epoch, provider));
        }

        private long readLong(final Headers headers, final String name) {
            final Header header = headers.lastHeader(name);
            return header == null ? 0L : bytesToLong(header.value());
        }

        void close() {
            if (!running) {
                return;
            }
            running = false;
            consumer.wakeup();
            try {
                thread.join(5_000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * The per-UI-server consumer of {@code swp.snap.resp.<uiServerId>} (issue #44 slice 3): assembles reply
     * chunks into the {@link PendingSnapshot} keyed by correlation id, fencing a stale responder by epoch and
     * deduping an at-least-once redelivery by {@code serve_id}.
     */
    private final class SnapshotResponseConsumer {

        private final KafkaConsumer<byte[], byte[]> consumer;
        private final Thread thread;
        private volatile boolean running = true;

        SnapshotResponseConsumer() {
            final Properties props = new Properties();
            props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            props.put(ConsumerConfig.GROUP_ID_CONFIG,
                    "snap-resp-" + snapRespTopic(replyServerId) + "-" + System.identityHashCode(this));
            props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
            props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
            this.consumer = new KafkaConsumer<>(props);
            this.thread = new Thread(this::run, "kafka-snap-resp-" + replyServerId);
            this.thread.setDaemon(true);
        }

        void start() {
            final TopicPartition partition = new TopicPartition(snapRespTopic(replyServerId), 0);
            consumer.assign(List.of(partition));
            consumer.seekToEnd(List.of(partition));
            consumer.position(partition);
            thread.start();
        }

        private void run() {
            try {
                while (running) {
                    final ConsumerRecords<byte[], byte[]> records = consumer.poll(POLL_TIMEOUT);
                    for (final ConsumerRecord<byte[], byte[]> record : records) {
                        try {
                            handleChunk(record.value());
                        } catch (final RuntimeException e) {
                            // Isolate a poisoned chunk: one bad record must not kill the consumer (which stays
                            // non-null, so no future requestSnapshot would ever restart it — routing dies).
                            LOG.log(System.Logger.Level.WARNING, () -> "dropping a bad snapshot chunk", e);
                        }
                    }
                }
            } catch (final WakeupException expected) {
                // close() called — release below.
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, () -> "snapshot response consumer failed", e);
            } finally {
                consumer.close();
            }
        }

        private void handleChunk(final byte[] value) {
            final BusSnapshotChunk chunk;
            try {
                chunk = BusSnapshotCodec.decode(value);
            } catch (final IllegalArgumentException malformed) {
                LOG.log(System.Logger.Level.WARNING, () -> "dropping malformed snapshot chunk", malformed);
                return;
            }
            final PendingSnapshot pending = pendingSnapshots.get(chunk.getCorrelationId());
            if (pending == null) {
                return; // unknown / already-completed / timed-out correlation
            }
            if (pending.accept(chunk)) { // terminal
                pendingSnapshots.remove(chunk.getCorrelationId(), pending);
                if (pending.timeout != null) {
                    pending.timeout.cancel(false);
                }
            }
        }

        void close() {
            if (!running) {
                return;
            }
            running = false;
            consumer.wakeup();
            try {
                thread.join(5_000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * An in-flight snapshot request: accumulates reply chunks (epoch-aware, single response-consumer thread).
     * Package-visible so {@code PendingSnapshotTest} can drive {@link #accept} deterministically (the chunk
     * gap / epoch-relock / serve dedup paths are impractical to induce over a real broker).
     */
    static final class PendingSnapshot {

        final CompletableFuture<SnapshotResponse> future = new CompletableFuture<>();
        private final String tableId;
        private final long fromEpoch;
        private final List<TableRecord> rows = new ArrayList<>();
        private @Nullable String lockedServeId; // null until the first chunk locks a serve
        private long lockedEpoch = -1L;
        private long expectedSeq;
        private volatile @Nullable ScheduledFuture<?> timeout; // set just after construction

        PendingSnapshot(final String table, final long from) {
            this.tableId = table;
            this.fromEpoch = from;
        }

        /** Fold a chunk; returns {@code true} iff this completed the future (terminal). Single-threaded. */
        boolean accept(final BusSnapshotChunk chunk) {
            if (chunk.getLeaseEpoch() < fromEpoch) {
                return false; // a stale/lower-epoch responder slipped through — drop
            }
            if (lockedServeId == null || chunk.getLeaseEpoch() > lockedEpoch) {
                lockedServeId = chunk.getServeId(); // lock the first serve, or a HIGHER-epoch serve wins (reset)
                lockedEpoch = chunk.getLeaseEpoch();
                rows.clear();
                expectedSeq = 0L;
            } else if (!chunk.getServeId().equals(lockedServeId)) {
                return false; // a different serve at the same/lower epoch — drop
            }
            if (chunk.getChunkSeq() < expectedSeq) {
                return false; // a duplicate redelivery of an already-folded chunk (at-least-once) — ignore
            }
            if (chunk.getChunkSeq() > expectedSeq) {
                // A chunk was dropped (send failed / broker loss): fail CLOSED rather than silently complete a
                // partial snapshot whose watermark would suppress replay of the missing rows (issue #44).
                future.completeExceptionally(new IllegalStateException("snapshot chunk gap for " + tableId
                        + ": expected seq " + expectedSeq + ", got " + chunk.getChunkSeq()));
                return true;
            }
            expectedSeq++;
            if (chunk.getError()) {
                future.completeExceptionally(new IllegalStateException(
                        "snapshot serve failed for " + tableId + ": " + chunk.getErrorMessage()));
                return true;
            }
            try {
                rows.addAll(BusSnapshotCodec.rows(tableId, chunk));
            } catch (final RuntimeException malformed) {
                // A malformed row set (conversion failed / a non-Upsert row) — fail CLOSED rather than leave
                // the pending open for a later terminal to complete it with rows missing (issue #44).
                future.completeExceptionally(new IllegalStateException(
                        "malformed snapshot chunk for " + tableId, malformed));
                return true;
            }
            if (chunk.getLast()) {
                future.complete(new SnapshotResponse(List.copyOf(rows), chunk.getHighWaterMap(), false,
                        lockedEpoch));
                return true;
            }
            return false;
        }
    }

    /**
     * A UI-side consumer of one adapter group's notification stream. Unlike {@link KafkaSubscription},
     * notifications are events (not table state): no seq/gap/watermark — assign the single partition, seek
     * to the END (deliver only notifications published after subscribe; historical backfill is the UI's
     * {@code NotificationService.recent()}, not the bus), and decode each to {@link BusNotification}. Each
     * consumer independently reads every notification (fan-out per UI instance).
     */
    private final class NotificationConsumer implements NotificationSubscription {

        private final String adapterGroup;
        private final KafkaConsumer<byte[], byte[]> consumer;
        private final NotificationHandler handler;
        private final Thread thread;
        private volatile boolean running = true;

        NotificationConsumer(final String uiServerId, final String group, final NotificationHandler h) {
            this.adapterGroup = group;
            this.handler = h;
            final Properties props = new Properties();
            props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            props.put(ConsumerConfig.GROUP_ID_CONFIG, "notify-" + notifyTopic(group) + "-" + uiServerId);
            props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
            props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
            this.consumer = new KafkaConsumer<>(props);
            this.thread = new Thread(this::run,
                    "kafka-notify-" + group + "-" + subscriberIds.incrementAndGet());
            this.thread.setDaemon(true);
        }

        void start() {
            final TopicPartition partition = new TopicPartition(notifyTopic(adapterGroup), 0);
            consumer.assign(List.of(partition));
            consumer.seekToEnd(List.of(partition));
            // seekToEnd is lazy; resolve the end offset NOW so start() returns with the consumer positioned
            // at the current log end — a notification published after subscribe can't slip in ahead of it.
            consumer.position(partition);
            thread.start();
        }

        private void run() {
            try {
                while (running) {
                    final ConsumerRecords<byte[], byte[]> records = consumer.poll(POLL_TIMEOUT);
                    for (final ConsumerRecord<byte[], byte[]> record : records) {
                        try {
                            handler.onNotification(BusNotificationCodec.decode(record.value()));
                        } catch (final IllegalArgumentException malformed) {
                            LOG.log(System.Logger.Level.WARNING,
                                    () -> "dropping malformed bus notification on "
                                            + notifyTopic(adapterGroup), malformed);
                        }
                    }
                }
            } catch (final WakeupException expected) {
                // close() was called — fall through and release the consumer.
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR,
                        () -> "notification consumer loop failed for " + adapterGroup, e);
            } finally {
                consumer.close();
            }
        }

        @Override
        public void close() {
            if (!running) {
                return;
            }
            running = false;
            consumer.wakeup();
            try {
                thread.join(5_000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Materializes the compacted {@code swp.demand} topic into {@link #demandByServer}: one consumer per
     * transport, manually assigned to the single partition and reading from the beginning so it sees the
     * compacted latest-per-key. Each record is {@code uiServerId → demanded set}; a null value (tombstone)
     * retracts the server. Manual assignment (no consumer group) means every transport on the broker
     * materializes the full topic independently — none steals another's partition.
     */
    private final class DemandConsumer {

        /** Backoff after a failed poll: the realistic causes are persistent, so a tight retry spins. */
        private static final Duration POLL_RETRY_BACKOFF = Duration.ofSeconds(1);

        private final KafkaConsumer<byte[], byte[]> consumer;
        private final Thread thread;
        /** Demand records this consumer could not apply — a durable poison record shows up as a number. */
        private final AtomicLong badRecords = new AtomicLong();
        private volatile boolean running = true;

        DemandConsumer() {
            this.consumer = new KafkaConsumer<>(demandConsumerProps());
            this.thread = new Thread(this::run, "kafka-demand-" + demandTopic());
            this.thread.setDaemon(true);
        }

        private Properties demandConsumerProps() {
            final Properties props = new Properties();
            props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            // Per-instance group; with manual assign + no commit it never shares a partition assignment.
            props.put(ConsumerConfig.GROUP_ID_CONFIG,
                    "demand-" + demandTopic() + "-" + System.identityHashCode(this));
            props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
            props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
            return props;
        }

        void start() {
            final TopicPartition partition = new TopicPartition(demandTopic(), 0);
            consumer.assign(List.of(partition));
            consumer.seekToBeginning(List.of(partition));
            thread.start();
        }

        private void run() {
            try {
                while (running) {
                    try {
                        pollOnce();
                    } catch (final WakeupException wake) {
                        throw wake;   // close() — the one legitimate way out of this loop
                    } catch (final RuntimeException e) {
                        // The loop must not be able to end while `running` (#195). Per-record
                        // containment covers the records; this covers everything else a poll can
                        // throw — an authorization failure, an invalid topic, an offset reset — none
                        // of which should cost an adapter its whole demand plane with no restart and
                        // no health signal. Backed off rather than retried tight, because the
                        // realistic causes are persistent and poll() returns immediately when it
                        // throws, so a bare retry would spin a core.
                        LOG.log(System.Logger.Level.ERROR,
                                () -> "demand poll failed; retrying in " + POLL_RETRY_BACKOFF, e);
                        LockSupport.parkNanos(POLL_RETRY_BACKOFF.toNanos());
                    }
                }
            } catch (final WakeupException expected) {
                // close() was called — fall through and release the consumer.
            } finally {
                consumer.close();
            }
        }

        /** One poll and its batch, so the loop above is only about surviving them. */
        private void pollOnce() {
            final ConsumerRecords<byte[], byte[]> records = consumer.poll(POLL_TIMEOUT);
            boolean changed = false;
            for (final ConsumerRecord<byte[], byte[]> record : records) {
                // The key decode is inside the guard too. A null key would throw here, and a guard
                // starting one line later would let exactly that record past the thing written to
                // contain it. Defence in depth rather than a live hazard: the topic is compacted and
                // a compacted topic rejects a null key at produce time, which is also why no test
                // can reach this branch — the broker will not accept the record that triggers it.
                try {
                    final String uiServerId = new String(record.key(), StandardCharsets.UTF_8);
                    if (record.value() == null) {
                        demandByServer.remove(uiServerId);
                    } else {
                        demandByServer.put(uiServerId, decodeDemand(record.value()));
                    }
                    changed = true;
                } catch (final RuntimeException e) {
                    // Isolate a poisoned demand record (#195). A WARM process keeps the entry it
                    // already had, which is the recoverable direction: a stale demand leaves that
                    // server's sources open, whereas dropping it retracts demand and takes the data
                    // out from under live subscriptions.
                    //
                    // On a COLD start the asymmetry runs the other way and is worth saying out loud:
                    // the topic is compacted, so a poisoned record may be the ONLY record for its
                    // key, and there is no previous entry to stand — that server's demand is simply
                    // absent until it republishes. Two adapters can then disagree, one stale and one
                    // absent. Neither direction is repairable from inside this loop, which is why
                    // the record is counted as well as logged: a durable poison record must be
                    // visible as a number someone can alarm on, not one line at startup.
                    badRecords.incrementAndGet();
                    LOG.log(System.Logger.Level.WARNING,
                            () -> "dropping a bad demand record at offset " + record.offset()
                                    + " (" + badRecords.get() + " so far); any previous demand"
                                    + " for its server stands", e);
                }
            }
            if (changed) {
                fireDemandChanged(); // hint after applying the batch — a listener failure can't kill the loop
            }
        }

        void close() {
            if (!running) {
                return;
            }
            running = false;
            consumer.wakeup();
            try {
                thread.join(5_000);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
