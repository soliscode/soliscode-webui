/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A single KRaft Kafka broker shared across this module's tests (the singleton-container pattern),
 * started on first access and reaped by Ryuk at JVM exit. Mirrors the transport module's helper so the
 * adapter E2E pays one broker startup for the whole suite.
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
