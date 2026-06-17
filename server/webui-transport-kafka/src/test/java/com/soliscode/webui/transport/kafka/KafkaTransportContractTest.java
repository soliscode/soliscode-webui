package com.soliscode.webui.transport.kafka;

import java.util.UUID;

import org.junit.jupiter.api.Tag;

import com.soliscode.webui.transport.contract.AbstractTransportContractTest;
import com.soliscode.webui.transport.spi.Transport;

/**
 * Runs the shared {@link AbstractTransportContractTest} against a real Kafka broker (Testcontainers),
 * proving the Kafka transport has the same observable semantics as the in-proc one: per-key ordering,
 * per-(table, partition) seq stable under concurrency, table-wide Clear, and demand union. Each case
 * gets a unique topic namespace so they never share broker state.
 */
@Tag("integration")
class KafkaTransportContractTest extends AbstractTransportContractTest {

    @Override
    protected Transport newTransport() {
        final String namespace = "ns" + UUID.randomUUID().toString().replace("-", "");
        return new KafkaTransport(KafkaTestBroker.bootstrapServers(), namespace);
    }
}
