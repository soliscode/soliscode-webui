/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.Transport;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Demand crosses processes over the compacted {@code swp.demand} topic: a UI-server-side transport
 * publishes its demand and an independent adapter-side transport (sharing the broker + topic namespace,
 * as two processes would) materializes it through its own consumer — what the in-proc transport does in
 * one JVM. Covers the union across servers, narrowing a server's demand (compaction keeps the latest per
 * key), and retraction via a tombstone on publisher close.
 */
@Tag("integration")
class KafkaDemandTest {

    private final String namespace = "ns" + UUID.randomUUID().toString().replace("-", "");

    private KafkaTransport transport() {
        return new KafkaTransport(KafkaTestBroker.bootstrapServers(), namespace);
    }

    @Test
    void demandCrossesTransportsUnionsNarrowsAndRetracts() {
        try (KafkaTransport uiSide = transport();
                KafkaTransport adapterSide = transport()) {
            final DemandPublisher ui1 = uiSide.demandPublisher("ui-1");
            ui1.demand(Set.of("table.a", "table.b"));
            uiSide.demandPublisher("ui-2").demand(Set.of("table.c"));

            // The adapter-side transport, a separate consumer, converges on the union.
            awaitDemand(adapterSide, Set.of("table.a", "table.b", "table.c"));

            // Narrowing ui-1 shrinks the union (compaction keeps only the latest set per server key).
            ui1.demand(Set.of("table.a"));
            awaitDemand(adapterSide, Set.of("table.a", "table.c"));

            // Closing ui-1 writes a tombstone that retracts its demand entirely.
            ui1.close();
            awaitDemand(adapterSide, Set.of("table.c"));
        }
    }

    /**
     * A record the decoder refuses must cost one record, never the plane (#195).
     *
     * <p>This is the whole defect in one assertion. A demand value carrying a duplicate used to decode
     * through {@code Set.of(...)}, which throws; the consumer loop's only handler sat outside its
     * {@code while}, so the throw exited the loop and closed the consumer for the life of the process.
     * Every later record — including well-formed demand from an entirely different UI server — was then
     * never applied, and the adapter went on passing health checks while new subscriptions silently
     * never reached it. The topic is compacted and read from the beginning, so restarting re-read the
     * same record and re-died at the same offset.
     *
     * <p>So the assertion is deliberately about the SECOND server: the poison record's own (deduplicated)
     * demand landing proves the decoder was hardened, and {@code table.good} landing behind it proves the
     * loop survived to reach it. Before the fix this test does not merely fail, it times out with an
     * empty demand set.
     */
    @Test
    void aRecordTheDecoderRefusesCostsOneRecordNotThePlane() {
        try (KafkaTransport uiSide = transport()) {
            // Force the COMPACTED topic into existence before writing to it. A constructor touches
            // no broker — `ensureDemandInfra` runs from demandView/demandPublisher — so writing
            // first would let the raw producer auto-create a plain `cleanup.policy=delete` topic and
            // `createCompactedTopic` would then swallow the TopicExistsException. The test would
            // pass while exercising a topic that is not the one production runs on.
            uiSide.demandView();
            // Poison first, so a consumer reading from the beginning meets it before the good record.
            writeRawDemand("ui-poison", "table.a\ntable.a");
            uiSide.demandPublisher("ui-good").demand(Set.of("table.good"));

            try (KafkaTransport adapterSide = transport()) {
                awaitDemand(adapterSide, Set.of("table.a", "table.good"));
            }
        }
    }

    /** Write a demand record with an arbitrary value, as a producer of another version might. */
    private void writeRawDemand(final String uiServerId, final String value) {
        final Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KafkaTestBroker.bootstrapServers());
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        try (KafkaProducer<byte[], byte[]> producer = new KafkaProducer<>(props)) {
            // Partition pinned to 0, as publishDemand does: the consumer assigns only partition 0,
            // so a record the partitioner happened to place elsewhere would simply never be read.
            producer.send(new ProducerRecord<>(namespace + ".swp.demand", 0,
                    uiServerId.getBytes(StandardCharsets.UTF_8),
                    value.getBytes(StandardCharsets.UTF_8)));
            producer.flush();
        }
    }

    private static void awaitDemand(final Transport t, final Set<String> expected) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (expected.equals(t.demandView().demandedTables())) {
                return;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
        }
        assertEquals(expected, t.demandView().demandedTables(), "demand did not converge");
    }
}
