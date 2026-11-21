/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.kafka;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

/** Runs the reusable plugin TCK (SUBSCRIBE + snapshot) against {@link KafkaConsumerPlugin} over Kafka. */
@Testcontainers
class KafkaConsumerPluginTckTest extends AbstractDataSourcePluginTck {

    static final int SEED_RECORDS = 25;   // ≥ the TCK's 20-delivery concurrency check
    private static final AtomicInteger TOPIC_SEQ = new AtomicInteger();

    @Container
    @SuppressWarnings("resource")
    private static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.1"));

    private String topic;

    @BeforeEach
    void seedTopic() {
        topic = "tck-" + TOPIC_SEQ.incrementAndGet();
        final Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        final List<Future<RecordMetadata>> sent = new ArrayList<>();
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            for (int i = 0; i < SEED_RECORDS; i++) {
                sent.add(producer.send(
                        new ProducerRecord<>(topic, "ROW" + i, "{\"id\":\"ROW" + i + "\",\"v\":" + i + "}")));
            }
            producer.flush();
        }
        for (final Future<RecordMetadata> future : sent) {
            try {
                future.get();   // ensure the seed is durably written before the test subscribes
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("seed interrupted", e);
            } catch (final ExecutionException e) {
                throw new IllegalStateException("seed failed", e);
            }
        }
    }

    private static String bootstrap() {
        return KAFKA.getBootstrapServers().replace("PLAINTEXT://", "");
    }

    @Override
    protected DataSourcePlugin createPlugin() {
        return new KafkaConsumerPlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of(
                "bootstrapServers", bootstrap(),
                "groupId", "tck-" + UUID.randomUUID(),   // a fresh group reads from the topic's earliest offset
                "autoOffsetReset", "earliest");
    }

    @Override
    protected TableSpec table() {
        return new TableSpec("kt", List.of("id"), TableSchema.of(
                TableSchema.column("id", FieldType.STRING),
                TableSchema.column("v", FieldType.INT64)), Map.of("topic", topic));
    }

    @Override
    protected boolean providesSnapshot() {
        return true;
    }
}
