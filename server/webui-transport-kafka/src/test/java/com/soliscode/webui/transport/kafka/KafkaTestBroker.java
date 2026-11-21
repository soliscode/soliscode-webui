/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A single KRaft Kafka broker shared across this module's transport tests. Started once on first
 * access and reaped by Testcontainers' Ryuk at JVM exit (the singleton-container pattern), so the
 * whole suite pays one broker startup rather than one per test class.
 */
final class KafkaTestBroker {

    private static final KafkaContainer CONTAINER =
            new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.1"));

    static {
        CONTAINER.start();
    }

    private KafkaTestBroker() {
    }

    /** The {@code host:port} bootstrap string for the shared broker. */
    static String bootstrapServers() {
        return CONTAINER.getBootstrapServers().replace("PLAINTEXT://", "");
    }
}
