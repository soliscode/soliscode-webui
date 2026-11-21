/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Tag;

import com.soliscode.webui.transport.contract.AbstractTransportContractTest;
import com.soliscode.webui.transport.spi.Transport;

/**
 * Runs the shared {@link AbstractTransportContractTest} against a real Kafka broker (Testcontainers),
 * proving the Kafka transport has the same observable semantics as the in-proc one: per-key ordering,
 * per-(table, partition) seq stable under concurrency, table-wide Clear, demand union, and — over the wire
 * (issue #44 slice 3) — snapshot request/response routed through {@code swp.snap.req/resp} topics. Each case
 * gets a unique topic namespace so they never share broker state; a short snapshot timeout keeps the
 * no-provider case (which resolves as a timeout) fast.
 */
@Tag("integration")
class KafkaTransportContractTest extends AbstractTransportContractTest {

    @Override
    protected Transport newTransport() {
        final String namespace = "ns" + UUID.randomUUID().toString().replace("-", "");
        final String serverId = "ui-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        return new KafkaTransport(KafkaTestBroker.bootstrapServers(), namespace, Duration.ofSeconds(15),
                serverId, Duration.ofSeconds(3));
    }

    /** Over the wire a missing provider is a silence: the request fails closed with a timeout, not a fast
     *  local {@code IllegalStateException}. */
    @Override
    protected Class<? extends Throwable> noProviderCause() {
        return TimeoutException.class;
    }
}
