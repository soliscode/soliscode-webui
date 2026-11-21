/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.kafka;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.datasource.spi.SnapshotRequest;
import com.soliscode.webui.datasource.spi.SnapshotResult;
import com.soliscode.webui.datasource.spi.SubscriptionListener;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.datasource.spi.support.SimplePluginContext;
import com.soliscode.webui.datasource.spi.support.VirtualThreadScheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Container-free checks of the Kafka plugin's JSON mapping and validation paths. */
class KafkaConsumerPluginUnitTest {

    @Test
    void toFieldMapParsesAJsonObject() {
        final FieldMap row = KafkaConsumerPlugin.toFieldMap(
                "{\"s\":\"hi\",\"i\":7,\"d\":1.5,\"b\":true,\"nested\":{\"x\":1}}");
        assertEquals("hi", row.getString("s"));
        assertEquals(7L, row.getLong("i"));
        assertEquals(1.5, row.getDouble("d"));
        assertEquals(true, row.getBool("b"));
        assertEquals(true, row.getString("nested").contains("\"x\""));
    }

    @Test
    void toFieldMapWrapsNonObjectPayloads() {
        assertEquals("plain text", KafkaConsumerPlugin.toFieldMap("plain text").getString("value"));
        assertEquals("[1,2]", KafkaConsumerPlugin.toFieldMap("[1,2]").getString("value"));
    }

    @Test
    void initRequiresBootstrapServers() {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler()) {
            final KafkaConsumerPlugin plugin = new KafkaConsumerPlugin();
            assertThrows(IllegalStateException.class,
                    () -> plugin.init(new SimplePluginContext("k", Map.of(), scheduler)));
        }
    }

    @Test
    void subscribeRequiresATopicSourceOption() {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler()) {
            final KafkaConsumerPlugin plugin = started(scheduler);
            final TableSpec noTopic = new TableSpec("t", List.of("id"),
                    TableSchema.of(TableSchema.column("id", FieldType.STRING)), Map.of());
            assertThrows(IllegalStateException.class, () -> plugin.subscribe(noTopic, new NoopListener()));
        }
    }

    @Test
    void subscribeBeforeInitIsRefusedByName() {
        final KafkaConsumerPlugin plugin = new KafkaConsumerPlugin();
        plugin.start();   // out of order: the host always inits first
        final TableSpec table = new TableSpec("t", List.of("id"),
                TableSchema.of(TableSchema.column("id", FieldType.STRING)), Map.of("topic", "none"));
        final IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> plugin.subscribe(table, new NoopListener()));
        assertEquals("kafka-consumer plugin used before init()", refused.getMessage());
    }

    @Test
    void snapshotOfAnUnsubscribedTopicIsEmpty() {
        try (VirtualThreadScheduler scheduler = new VirtualThreadScheduler()) {
            final KafkaConsumerPlugin plugin = started(scheduler);
            final TableSpec table = new TableSpec("t", List.of("id"),
                    TableSchema.of(TableSchema.column("id", FieldType.STRING)), Map.of("topic", "none"));
            try (SnapshotResult snapshot = plugin.snapshot(table, SnapshotRequest.of(100))) {
                assertFalse(snapshot.rows().hasNext(), "no active subscription ⇒ empty snapshot");
            }
        }
    }

    private static KafkaConsumerPlugin started(final VirtualThreadScheduler scheduler) {
        final KafkaConsumerPlugin plugin = new KafkaConsumerPlugin();
        plugin.init(new SimplePluginContext("k", Map.of("bootstrapServers", "localhost:9092"), scheduler));
        plugin.start();
        return plugin;
    }

    private static final class NoopListener implements SubscriptionListener {
        @Override
        public void onRecord(final RecordKey key, final FieldMap fields) {
        }

        @Override
        public void onPatch(final RecordKey key, final FieldMap changed) {
        }

        @Override
        public void onDelete(final RecordKey key) {
        }

        @Override
        public void onClear() {
        }
    }
}
