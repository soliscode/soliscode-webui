/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.plugin.host.SourceStatus;
import com.soliscode.webui.plugin.host.supervise.SupervisionState;
import com.soliscode.webui.transport.kafka.KafkaTransport;
import com.soliscode.webui.transport.spi.DemandPublisher;
import com.soliscode.webui.transport.spi.RecordHandler;
import com.soliscode.webui.transport.spi.RecordSubscription;
import com.soliscode.webui.transport.spi.TableStatus;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cross-process E2E (server-apps-and-plugins.md §Testing): the adapter assembly runs the simulator on
 * the plugin host over a real Kafka broker, and a separate {@link KafkaTransport} playing the UI-server
 * side declares demand and drains the {@code prices} topic. Proves the full adapter loop end to end —
 * demand crosses the bus, the host opens the simulator subscription on that demand, and its records flow
 * over Kafka — and that readiness reports UP once the source is running.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class AdapterKafkaE2ETest {

    /** Topic namespace shared by the adapter and the UI-side transport on the (clean) test broker. */
    private static final String NAMESPACE = "adapter-e2e";
    private static final String TABLE = "prices";

    @Autowired
    private AdapterHost adapterHost;

    @Autowired
    private AdapterReadinessHealthIndicator readiness;

    @DynamicPropertySource
    static void adapterConfig(final DynamicPropertyRegistry registry) {
        registry.add("webui.transport", () -> "kafka");
        registry.add("webui.kafka.bootstrap", KafkaTestBroker::bootstrapServers);
        registry.add("webui.kafka.namespace", () -> NAMESPACE);
        registry.add("webui.adapter.autostart", () -> "true");
        registry.add("webui.adapter.dev-simulator", () -> "true");
        // Define the whole source here: Spring Boot binds a list from a single property source (no merge
        // across sources), so we can't partially override the YAML default — and a small simulated
        // universe keeps seeding (and the test) fast.
        registry.add("webui.adapter.sources[0].id", () -> "prices-sim");
        registry.add("webui.adapter.sources[0].plugin-id", () -> "soliscode.market-simulator");
        registry.add("webui.adapter.sources[0].config.instrumentCount", () -> "20");
        registry.add("webui.adapter.sources[0].config.ticksPerSecond", () -> "20");
        registry.add("webui.adapter.sources[0].config.updatesPerTick", () -> "5");
        registry.add("webui.adapter.sources[0].tables[0].id", () -> TABLE);
        registry.add("webui.adapter.sources[0].tables[0].key-columns[0]", () -> "symbol");
    }

    @Test
    void simulatorRecordsFlowOverKafkaOnDemand() throws Exception {
        // The source is supervised and serving before any demand (the instance starts at application-ready).
        assertThat(adapterHost.started()).isTrue();
        assertThat(adapterHost.sourceStatus())
                .extracting(SourceStatus::state)
                .containsExactly(SupervisionState.RUNNING);
        assertThat(readiness.health().getStatus()).isEqualTo(Status.UP);

        final CountDownLatch firstDelta = new CountDownLatch(1);
        try (KafkaTransport uiServer = new KafkaTransport(KafkaTestBroker.bootstrapServers(), NAMESPACE)) {
            final RecordSubscription subscription = uiServer.subscribeRecords(TABLE, new RecordHandler() {
                @Override
                public void onDelta(final int partition, final long seq, final long srcTimestampMicros,
                        final RecordDelta delta) {
                    firstDelta.countDown();
                }

                @Override
                public void onClear() {
                }

                @Override
                public void onGap(final int partition, final long expectedSeq, final long gotSeq) {
                }

                @Override
                public void onStatus(final TableStatus status) {
                }
            });
            final DemandPublisher demand = uiServer.demandPublisher("e2e-ui");
            try {
                // Causal proof: with no demand declared, the host never opens the simulator subscription,
                // so nothing flows in a bounded quiet window.
                assertThat(firstDelta.await(2, TimeUnit.SECONDS))
                        .as("no records for %s should flow before demand is declared", TABLE)
                        .isFalse();
                // Declaring demand crosses the bus; the host opens the simulator subscription and records flow.
                demand.demand(Set.of(TABLE));
                assertThat(firstDelta.await(60, TimeUnit.SECONDS))
                        .as("a delta for %s should arrive over Kafka once demand is declared", TABLE)
                        .isTrue();
            } finally {
                demand.close();
                subscription.close();
            }
        }
    }
}
