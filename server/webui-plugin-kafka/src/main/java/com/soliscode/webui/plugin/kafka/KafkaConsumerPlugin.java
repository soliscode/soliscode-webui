/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.kafka;

import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.jspecify.annotations.Nullable;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.Capability;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.HealthStatus;
import com.soliscode.webui.datasource.spi.PluginContext;
import com.soliscode.webui.datasource.spi.PluginDescriptor;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.Subscription;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.Version;

/**
 * Consumes an external Kafka topic as a keyed record stream (plugin-spi.md). SUBSCRIBE runs a dedicated
 * poll loop on a host virtual thread: each record's JSON value becomes a row keyed by the record key
 * (a null value is a tombstone → onDelete). A per-topic last-value cache, updated before each delivery,
 * backs {@code snapshot} (read-your-own-emits). The topic comes from
 * {@code TableSpec.sourceOptions["topic"]}; the broker/group/offset-reset come from config.
 *
 * <p>The snapshot reflects the live subscription's cache; a cold snapshot with no active subscription is
 * empty (a topic-replay snapshot is a later refinement). {@code KafkaConsumer} is single-threaded, so each
 * subscription owns its consumer and is closed via {@code wakeup()}.
 */
public final class KafkaConsumerPlugin implements DataSourcePlugin {

    private static final System.Logger LOG = System.getLogger(KafkaConsumerPlugin.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();

    private record ActiveConsumer(KafkaConsumer<String, String> consumer, AtomicBoolean closed) {
    }

    /** What {@link #init} read: one object, so a use before init is one check rather than four nulls. */
    private record Settings(PluginContext ctx, String bootstrapServers, String groupId, String autoOffsetReset) {
    }

    private volatile HealthStatus health = HealthStatus.down("not started");
    private final Set<ActiveConsumer> active = ConcurrentHashMap.newKeySet();
    private final Map<String, Map<RecordKey, FieldMap>> cachesByTopic = new ConcurrentHashMap<>();
    private final AtomicBoolean stopped = new AtomicBoolean(true);
    private @Nullable Settings settings;   // null until init()

    /**
     * The public no-arg constructor the host instantiates this plugin with, at discovery and on each
     * (re)start. It holds no configuration until the host calls {@link #init}.
     */
    public KafkaConsumerPlugin() {
        // Nothing to set up: init() reads the configuration.
    }

    @Override
    public PluginDescriptor descriptor() {
        return new PluginDescriptor("soliscode.kafka-consumer", Version.of(0, 1, 0), Version.of(0, 1, 0),
                Set.of(Capability.SUBSCRIBE));
    }

    @Override
    public void init(final PluginContext context) {
        this.settings = new Settings(context,
                context.config().getString("bootstrapServers").orElseThrow(
                        () -> new IllegalStateException("kafka-consumer plugin requires 'bootstrapServers'")),
                context.config().getString("groupId", "soliscode-kafka-consumer"),
                context.config().getString("autoOffsetReset", "earliest"));
    }

    private Settings settings() {
        final Settings initialised = settings;
        if (initialised == null) {
            throw new IllegalStateException("kafka-consumer plugin used before init()");
        }
        return initialised;
    }

    @Override
    public void start() {
        stopped.set(false);
        health = HealthStatus.up();
    }

    @Override
    public void stop() {
        stopped.set(true);   // fence: a subscribe racing with stop sees this and tears itself down
        active.forEach(this::tearDown);
        active.clear();
        cachesByTopic.clear();
        health = HealthStatus.down("stopped");
    }

    private void tearDown(final ActiveConsumer consumer) {
        consumer.closed().set(true);
        consumer.consumer().wakeup();   // interrupt a blocking poll; the loop's finally closes the consumer
    }

    @Override
    public HealthStatus health() {
        return health;
    }

    private static String requireTopic(final TableSpec table) {
        final String topic = table.sourceOptions().get("topic");
        if (topic == null || topic.isBlank()) {
            throw new IllegalStateException("table '" + table.tableId() + "' has no sourceOptions[topic]");
        }
        return topic;
    }

    @Override
    public Subscription subscribe(final TableSpec table, final SubscriptionListener listener) {
        if (stopped.get()) {
            throw new IllegalStateException("kafka-consumer plugin is not running");
        }
        final String topic = requireTopic(table);
        final Settings config = settings();
        final Map<RecordKey, FieldMap> cache = cachesByTopic.computeIfAbsent(topic, t -> new ConcurrentHashMap<>());
        // a unique group per subscription so every subscriber sees the whole topic (no partition sharing)
        final String consumerGroup = config.groupId() + "-" + UUID.randomUUID();
        final KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerProps(config, consumerGroup));
        consumer.subscribe(List.of(topic));
        final ActiveConsumer handle = new ActiveConsumer(consumer, new AtomicBoolean());
        active.add(handle);
        if (stopped.get()) {        // raced with stop(): clean up the consumer we just registered
            tearDown(handle);
            active.remove(handle);
            throw new IllegalStateException("kafka-consumer plugin stopped during subscribe");
        }
        config.ctx().scheduler().execute(() -> pollLoop(handle, listener, cache));
        return () -> {
            handle.closed().set(true);
            consumer.wakeup();
            active.remove(handle);
        };
    }

    private void pollLoop(final ActiveConsumer handle, final SubscriptionListener listener,
            final Map<RecordKey, FieldMap> cache) {
        try {
            while (!handle.closed().get()) {
                final ConsumerRecords<String, String> records = handle.consumer().poll(Duration.ofMillis(500));
                for (final ConsumerRecord<String, String> record : records) {
                    if (handle.closed().get()) {
                        return;   // closing mid-batch: skip the commit below so the batch is re-read on restart
                    }
                    if (record.key() == null) {
                        continue;   // a keyed source ignores keyless records
                    }
                    deliver(record, listener, cache);
                }
                if (!records.isEmpty()) {
                    handle.consumer().commitSync();   // the whole batch was delivered → advance the offset
                }
            }
        } catch (final WakeupException e) {
            // expected on close
        } catch (final RuntimeException e) {
            // a poll/commit failure ends this consumer; report DOWN so supervision restarts the source
            health = HealthStatus.down("kafka consume failed: " + e.getMessage());
            LOG.log(Level.WARNING, () -> "kafka consume loop failed: " + e.getMessage());
        } finally {
            handle.consumer().close();
        }
    }

    private static void deliver(final ConsumerRecord<String, String> record, final SubscriptionListener listener,
            final Map<RecordKey, FieldMap> cache) {
        final RecordKey key = RecordKey.of(record.key());
        try {
            if (record.value() == null) {
                cache.remove(key);
                listener.onDelete(key);   // tombstone
            } else {
                final FieldMap row = toFieldMap(record.value());
                cache.put(key, row);       // update the cache before delivering (read-your-own-emits)
                listener.onRecord(key, row);
            }
        } catch (final RuntimeException e) {
            // contain a downstream listener failure per-delivery so it doesn't break the consume loop
            LOG.log(Level.WARNING, () -> "listener threw for key " + key + "; contained: " + e.getMessage());
        }
    }

    @Override
    public SnapshotResult snapshot(final TableSpec table, final SnapshotRequest request) {
        final Map<RecordKey, FieldMap> cache = cachesByTopic.getOrDefault(requireTopic(table), Map.of());
        final List<Map.Entry<RecordKey, FieldMap>> rows = new ArrayList<>();
        boolean truncated = false;
        for (final Map.Entry<RecordKey, FieldMap> entry : new LinkedHashMap<>(cache).entrySet()) {
            if (request.filter().isPresent() && !request.filter().get().evaluate(entry.getValue())) {
                continue;
            }
            if (rows.size() >= request.maxRows()) {
                truncated = true;
                break;
            }
            rows.add(Map.entry(entry.getKey(), entry.getValue()));
        }
        final boolean wasTruncated = truncated;
        return new SnapshotResult() {
            @Override
            public Iterator<Map.Entry<RecordKey, FieldMap>> rows() {
                return rows.iterator();
            }

            @Override
            public boolean truncated() {
                return wasTruncated;
            }

            @Override
            public void close() {
            }
        };
    }

    private static Map<String, Object> consumerProps(final Settings config, final String consumerGroup) {
        final Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, config.bootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, consumerGroup);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, config.autoOffsetReset());
        // manual commit: only offsets for fully-delivered batches are committed (no skip on close mid-batch)
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        return props;
    }

    static FieldMap toFieldMap(final String value) {
        final JsonNode node;
        try {
            node = JSON.readTree(value);
        } catch (final JsonProcessingException e) {
            return FieldMap.builder().string("value", value).build();   // non-JSON payload → single column
        }
        if (!node.isObject()) {
            return FieldMap.builder().string("value", value).build();
        }
        final FieldMap.Builder builder = FieldMap.builder();
        node.properties().forEach(entry -> {
            final JsonNode field = entry.getValue();
            final String name = entry.getKey();
            if (field.isTextual()) {
                builder.string(name, field.asText());
            } else if (field.isBoolean()) {
                builder.bool(name, field.asBoolean());
            } else if (field.isIntegralNumber() && field.canConvertToLong()) {
                builder.int64(name, field.asLong());
            } else if (field.isNumber()) {
                builder.float64(name, field.asDouble());
            } else if (!field.isNull()) {
                builder.string(name, field.toString());
            }
        });
        return builder.build();
    }
}
