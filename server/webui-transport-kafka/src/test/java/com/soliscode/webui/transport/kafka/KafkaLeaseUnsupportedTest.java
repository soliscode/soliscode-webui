package com.soliscode.webui.transport.kafka;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The Kafka transport's adapter-group lease fails fast until the compacted-lock-topic lease is
 * implemented, so a singleton source can never silently double-publish across Kafka adapters. No broker
 * needed — the call throws before touching the bus.
 */
class KafkaLeaseUnsupportedTest {

    @Test
    void leaseManagerThrowsUntilTheKafkaLeaseLands() {
        try (KafkaTransport transport = new KafkaTransport("localhost:9092", "ns")) {
            assertThrows(UnsupportedOperationException.class, transport::leaseManager);
        }
    }
}
