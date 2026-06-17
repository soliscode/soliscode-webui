package com.soliscode.webui.transport.kafka;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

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
