/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bounded broker liveness probe backing {@code /health/ready}: connected against a reachable broker,
 * and {@code false} (within the probe timeout, not throwing) against an unreachable one.
 */
@Tag("integration")
class KafkaTransportLivenessTest {

    @Test
    void connectedWhenBrokerReachable() {
        try (KafkaTransport transport = new KafkaTransport(KafkaTestBroker.bootstrapServers(),
                "live" + UUID.randomUUID().toString().replace("-", ""))) {
            assertTrue(transport.isConnected());
        }
    }

    @Test
    void notConnectedWhenBrokerUnreachable() {
        // Nothing listens on this port; the probe must return false within its bound, never hang or throw.
        try (KafkaTransport transport = new KafkaTransport("127.0.0.1:1", "live")) {
            assertFalse(transport.isConnected());
        }
    }
}
