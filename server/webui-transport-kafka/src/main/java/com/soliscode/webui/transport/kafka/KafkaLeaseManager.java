/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.jspecify.annotations.Nullable;

import com.soliscode.webui.transport.spi.LeaseManager;
import com.soliscode.webui.transport.spi.SourceLease;

/**
 * The Kafka adapter-group {@link LeaseManager}: single-active election for singleton sources over the
 * {@code swp.lock} log (issue #44; plugin-host.md §adapterGroup). It owns one background consumer that folds
 * the (single-partition, delete-retention, {@code LogAppendTime}) lock topic into a {@link LockMaterializer},
 * and hands out {@link SourceLease} handles the host heartbeats. Election correctness lives in the
 * materializer; this class is the Kafka plumbing (topic ensure/verify, append, and the read-back barrier).
 *
 * <p>The producer + admin are the owning {@link KafkaTransport}'s (shared, closed by it); only the consumer
 * is this manager's to close.
 */
final class KafkaLeaseManager implements LeaseManager, AutoCloseable {

    private static final System.Logger LOG = System.getLogger(KafkaLeaseManager.class.getName());
    private static final short REPLICATION_FACTOR = 1;
    private static final Duration POLL_TIMEOUT = Duration.ofMillis(200);

    private final String bootstrapServers;
    private final String lockTopic;
    private final long ttlMillis;
    // Per-op bound on the ack wait AND the read-back (TTL/4 each). With the send() bounded at TTL/3 by
    // max.block.ms, one tryAcquireOrRenew is capped at TTL/3 + TTL/4 + TTL/4 = 5/6 TTL < TTL — so the
    // heartbeat, held under the source-controller lock, never blocks past the lease TTL.
    private final long opTimeoutMillis;
    private final long sendBlockMillis;
    private final Clock clock;
    private final Admin admin; // the transport's shared admin — used only for one-time topic ensure/verify
    private final LockMaterializer materializer;

    private final Object startLock = new Object();
    // A DEDICATED producer (not the transport's) so its max.block.ms bounds the heartbeat append — the shared
    // record-path producer's default 60 s block would hang the heartbeat under the source-controller lock.
    private @Nullable Producer<byte[], byte[]> producer; // null until started, and again once closed
    private @Nullable LockConsumer consumer;
    private volatile boolean closed;

    KafkaLeaseManager(final String servers, final String topic, final Duration ttl,
            final Clock wallClock, final Admin sharedAdmin) {
        this.bootstrapServers = servers;
        this.lockTopic = topic;
        this.ttlMillis = ttl.toMillis();
        this.opTimeoutMillis = Math.max(1L, this.ttlMillis / 4);
        this.sendBlockMillis = Math.max(1L, this.ttlMillis / 3);
        this.clock = wallClock;
        this.admin = sharedAdmin;
        this.materializer = new LockMaterializer(this.ttlMillis);
    }

    @Override
    public SourceLease lease(final String sourceId, final String memberId) {
        ensureStarted();
        return new Handle(Objects.requireNonNull(sourceId, "sourceId"),
                Objects.requireNonNull(memberId, "memberId"));
    }

    /** Create/verify the lock topic, its dedicated producer, and start the folding consumer, once. */
    private void ensureStarted() {
        synchronized (startLock) {
            if (consumer == null) {
                ensureLockTopic();
                final Producer<byte[], byte[]> p = new KafkaProducer<>(producerProps());
                // Warm the producer's cluster/topic metadata now (off the heartbeat path) so the first
                // heartbeat send doesn't spend its whole max.block.ms budget on a cold metadata fetch.
                try {
                    p.partitionsFor(lockTopic);
                } catch (final RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, () -> "lock producer metadata prewarm failed", e);
                }
                producer = p;
                final LockConsumer c = new LockConsumer();
                c.start();
                consumer = c;
            }
        }
    }

    private Properties producerProps() {
        final Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        // Bound the send() call itself (metadata fetch / buffer) at TTL/3 so that, with the ack + read-back
        // each bounded at TTL/4, one heartbeat can't block past the lease TTL. Idempotence is unnecessary —
        // a duplicated lock append is harmless.
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, Long.toString(sendBlockMillis));
        return props;
    }

    /**
     * Create the lock topic — single partition, delete retention >> TTL, {@code LogAppendTime}, unbounded
     * byte retention — or, if it exists, VERIFY those invariants and fail fast on a violation (a compacted
     * or short-retention or CreateTime lock topic would silently break the election / fencing).
     */
    private void ensureLockTopic() {
        final long retentionMs = Math.max(Duration.ofMinutes(10).toMillis(), 4 * ttlMillis);
        try {
            admin.createTopics(List.of(new NewTopic(lockTopic, 1, REPLICATION_FACTOR).configs(java.util.Map.of(
                            TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_DELETE,
                            TopicConfig.RETENTION_MS_CONFIG, Long.toString(retentionMs),
                            TopicConfig.RETENTION_BYTES_CONFIG, "-1",
                            TopicConfig.MESSAGE_TIMESTAMP_TYPE_CONFIG, "LogAppendTime"))))
                    .all().get();
        } catch (final ExecutionException e) {
            if (e.getCause() instanceof TopicExistsException) {
                verifyLockTopic();
            } else {
                throw new IllegalStateException("could not create lock topic " + lockTopic, e);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted creating lock topic " + lockTopic, e);
        }
    }

    private void verifyLockTopic() {
        try {
            final int partitions = Objects.requireNonNull(admin.describeTopics(List.of(lockTopic)).allTopicNames()
                    .get().get(lockTopic), "describeTopics answers for the topic it was asked about")
                    .partitions().size();
            checkLockTopicPartitions(lockTopic, partitions);
            final ConfigResource resource = new ConfigResource(ConfigResource.Type.TOPIC, lockTopic);
            final Config config = Objects.requireNonNull(admin.describeConfigs(List.of(resource)).all().get()
                    .get(resource), "describeConfigs answers for the resource it was asked about");
            checkLockTopicConfig(lockTopic, config, ttlMillis);
        } catch (final ExecutionException e) {
            throw new IllegalStateException("could not verify lock topic " + lockTopic, e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted verifying lock topic " + lockTopic, e);
        }
    }

    /**
     * The lock topic's first invariant, on its described partition count: one partition.
     *
     * @throws IllegalStateException when it has another count
     */
    static void checkLockTopicPartitions(final String lockTopic, final int partitions) {
        if (partitions != 1) {
            throw new IllegalStateException("lock topic " + lockTopic + " must have 1 partition, has "
                    + partitions);
        }
    }

    /**
     * The lock topic's invariants on its described config: delete-only retention, {@code LogAppendTime},
     * time retention of at least 2×TTL (or unbounded), and no byte retention.
     *
     * @throws IllegalStateException naming the first invariant the config breaks
     */
    static void checkLockTopicConfig(final String lockTopic, final Config config, final long ttlMillis) {
        final String cleanup = value(config, TopicConfig.CLEANUP_POLICY_CONFIG);
        final Set<String> policies = cleanup == null ? Set.of()
                : Arrays.stream(cleanup.split(",")).map(String::trim).collect(Collectors.toSet());
        // Must be delete-ONLY: any compaction (including `compact,delete`) can remove historical
        // acquire/renew/release records the deterministic replay depends on.
        if (policies.contains(TopicConfig.CLEANUP_POLICY_COMPACT) || !policies.contains(
                TopicConfig.CLEANUP_POLICY_DELETE)) {
            throw new IllegalStateException("lock topic " + lockTopic
                    + " must use delete-only retention (no compaction), is: " + cleanup);
        }
        final String tsType = value(config, TopicConfig.MESSAGE_TIMESTAMP_TYPE_CONFIG);
        if (!"LogAppendTime".equals(tsType)) {
            throw new IllegalStateException("lock topic " + lockTopic
                    + " must use message.timestamp.type=LogAppendTime, is: " + tsType);
        }
        final long retentionMs = parseLong(value(config, TopicConfig.RETENTION_MS_CONFIG), -1L);
        if (retentionMs >= 0 && retentionMs < 2 * ttlMillis) {
            throw new IllegalStateException("lock topic " + lockTopic + " retention.ms=" + retentionMs
                    + " is below the 2×TTL floor (" + (2 * ttlMillis) + ")");
        }
        final long retentionBytes = parseLong(value(config, TopicConfig.RETENTION_BYTES_CONFIG), -1L);
        if (retentionBytes >= 0) {
            throw new IllegalStateException("lock topic " + lockTopic + " has byte retention ("
                    + retentionBytes + ") that could truncate below the time-retention invariant");
        }
    }

    private static @Nullable String value(final Config config, final String key) {
        final var entry = config.get(key);
        return entry == null ? null : entry.value();
    }

    private static long parseLong(final @Nullable String s, final long fallback) {
        try {
            return s == null ? fallback : Long.parseLong(s.trim());
        } catch (final NumberFormatException e) {
            return fallback;
        }
    }

    /** Append a claim; returns its offset, or {@code -1} on a bounded-send failure/timeout. */
    private long append(final String sourceId, final LockClaim claim) {
        final Producer<byte[], byte[]> p = producer;
        if (closed || p == null) {
            return -1L;
        }
        try {
            // send() is bounded by max.block.ms (props) and can itself throw (e.g. producer closed under a
            // shutdown race) — hence the RuntimeException catch; the ack wait is bounded by opTimeoutMillis.
            final RecordMetadata md = p.send(new ProducerRecord<>(lockTopic, 0,
                            sourceId.getBytes(StandardCharsets.UTF_8), claim.encode()))
                    .get(opTimeoutMillis, TimeUnit.MILLISECONDS);
            return md.offset();
        } catch (final ExecutionException | TimeoutException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, () -> "lock append failed for " + sourceId, e);
            return -1L;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1L;
        }
    }

    @Override
    public void close() {
        closed = true;
        synchronized (startLock) {
            if (consumer != null) {
                consumer.close();
                consumer = null;
            }
            if (producer != null) {
                producer.close(Duration.ofSeconds(2));
                producer = null;
            }
        }
    }

    /** A per-(source, member) lease the host heartbeats; the shared materializer is the source of truth. */
    private final class Handle implements SourceLease {

        private final String source;
        private final String member;
        private volatile boolean held;
        private volatile long heldEpoch;
        private volatile long heldAcqOffset = -1L;

        private Handle(final String sourceId, final String memberId) {
            this.source = sourceId;
            this.member = memberId;
        }

        @Override
        public boolean tryAcquireOrRenew() {
            // Unverified on its own: append refuses a closed manager as well, so no test tells this
            // early return from append's guard (KafkaLeaseTest pins the outcome).
            if (closed) {
                held = false;
                return false;
            }
            final LockMaterializer.Tenure cur = materializer.holderIfLive(source, clock.millis());
            final long offset;
            if (cur != null && cur.holder().equals(member)) {
                offset = append(source, new LockClaim(member, LockClaim.Kind.RENEW, cur.acqOffset()));
            } else if (cur == null) {
                offset = append(source, new LockClaim(member, LockClaim.Kind.ACQUIRE, 0L));
            } else {
                held = false; // another member holds a live lease
                return false;
            }
            if (offset < 0 || !materializer.awaitProcessed(offset, opTimeoutMillis)) {
                held = false; // uncertain — never claim ownership on a stalled broker
                return false;
            }
            // Recompute time AFTER the read-back: a slow round-trip must not report a just-expired lease held.
            final LockMaterializer.Tenure fin = materializer.holderIfLive(source, clock.millis());
            final boolean nowHeld = fin != null && fin.holder().equals(member);
            held = nowHeld; // written before the epoch, as before
            if (fin != null && nowHeld) {
                heldAcqOffset = fin.acqOffset();
                heldEpoch = fin.acqOffset() + 1L;
            }
            return nowHeld;
        }

        @Override
        public boolean isHeld() {
            return held;
        }

        @Override
        public long epoch() {
            return heldEpoch;
        }

        @Override
        public void close() {
            // Holder-gated + shutdown-safe: only the current holder publishes RELEASE, and never after the
            // manager (its producer) is closed — so a retained handle's close during teardown is a no-op, not
            // a throw on a closed producer. append() is itself no-throw. Idempotent.
            if (held && !closed) {
                append(source, new LockClaim(member, LockClaim.Kind.RELEASE, heldAcqOffset));
            }
            held = false;
        }
    }

    /** Background folder: assigns the single partition, replays from earliest, then tails (cf. DemandConsumer). */
    private final class LockConsumer {

        private final KafkaConsumer<byte[], byte[]> kafka;
        private final Thread thread;
        private volatile boolean running = true;

        LockConsumer() {
            this.kafka = new KafkaConsumer<>(consumerProps());
            this.thread = new Thread(this::run, "kafka-lock-" + lockTopic);
            this.thread.setDaemon(true);
        }

        private Properties consumerProps() {
            final Properties props = new Properties();
            props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
            props.put(ConsumerConfig.GROUP_ID_CONFIG,
                    "lock-" + lockTopic + "-" + System.identityHashCode(this));
            props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
            props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
            return props;
        }

        void start() {
            final TopicPartition partition = new TopicPartition(lockTopic, 0);
            kafka.assign(List.of(partition));
            kafka.seekToBeginning(List.of(partition));
            thread.start();
        }

        private void run() {
            try {
                while (running) {
                    final ConsumerRecords<byte[], byte[]> records = kafka.poll(POLL_TIMEOUT);
                    for (final ConsumerRecord<byte[], byte[]> record : records) {
                        final byte[] key = record.key();
                        // A null-key record is malformed (a lock record is always keyed by sourceId) — skip
                        // its election but still ADVANCE the read-back watermark (skip()), so one bad record
                        // can't NPE-kill the consumer and strand every handle's read-back.
                        if (key == null) {
                            LOG.log(System.Logger.Level.WARNING,
                                    () -> "swp.lock record with null key at offset " + record.offset()
                                            + "; skipping");
                            // Unverified at this site: LockMaterializerTest covers skip() itself, but no test
                            // drives a keyless record through this loop (it needs a broker), so replacing
                            // this call with a bare continue would leave the suite green.
                            materializer.skip(record.offset());
                            continue;
                        }
                        materializer.apply(new String(key, StandardCharsets.UTF_8),
                                LockClaim.decode(record.value()), record.offset(), record.timestamp());
                    }
                }
            } catch (final WakeupException expected) {
                // close() called — release below.
            } catch (final RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, () -> "lock consumer loop failed", e);
            } finally {
                kafka.close();
            }
        }

        void close() {
            running = false;
            kafka.wakeup();
            try {
                thread.join(TimeUnit.SECONDS.toMillis(2));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
