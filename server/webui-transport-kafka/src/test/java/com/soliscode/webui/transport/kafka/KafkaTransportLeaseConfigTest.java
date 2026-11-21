/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The lease-TTL constructor validation (issue #44) — no broker needed; the check is at construction. */
class KafkaTransportLeaseConfigTest {

    @Test
    void rejectsASubSecondOrNullLeaseTtl() {
        assertThrows(IllegalArgumentException.class,
                () -> new KafkaTransport("localhost:9092", "ns", Duration.ofMillis(999)));
        assertThrows(IllegalArgumentException.class,
                () -> new KafkaTransport("localhost:9092", "ns", Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> new KafkaTransport("localhost:9092", "ns", Duration.ofSeconds(-5)));
        assertThrows(IllegalArgumentException.class,
                () -> new KafkaTransport("localhost:9092", "ns", null));
    }

    @Test
    void acceptsAOneSecondOrLargerLeaseTtl() {
        assertDoesNotThrow(() -> new KafkaTransport("localhost:9092", "ns", Duration.ofSeconds(1)).close());
        assertDoesNotThrow(() -> new KafkaTransport("localhost:9092", "ns").close()); // 2-arg default TTL
    }
}
