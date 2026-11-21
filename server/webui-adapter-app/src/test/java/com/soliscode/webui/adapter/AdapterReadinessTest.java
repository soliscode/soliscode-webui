/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import com.soliscode.webui.adapter.AdapterProperties.Adapter;
import com.soliscode.webui.adapter.AdapterProperties.Kafka;
import com.soliscode.webui.adapter.AdapterProperties.Plugins;
import com.soliscode.webui.plugin.host.SourceStatus;
import com.soliscode.webui.plugin.host.supervise.SupervisionState;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The adapter's readiness rule, without a broker: UP only when the bus answers and every configured
 * source reports RUNNING or DEGRADED; and DOWN, before that, for an adapter whose sources have not
 * started.
 */
class AdapterReadinessTest {

    private static SourceStatus source(final String id, final SupervisionState state) {
        return new SourceStatus(id, state);
    }

    @Test
    void anAutostartingAdapterThatHasNotStartedIsNotReady() {
        final AdapterHost host = new AdapterHost(new AdapterProperties("kafka", new Kafka("localhost:1", ""),
                new Plugins(""), new Adapter("g", true, false, List.of())));
        final Health health = new AdapterReadinessHealthIndicator(host).health();
        assertThat(health.getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.getDetails()).isEqualTo(Map.of("reason", "sources not started yet"));
    }

    @Test
    void servingSourcesOnAConnectedBusAreReadyAndReported() {
        final Health health = AdapterReadinessHealthIndicator.readiness(List.of(
                source("a", SupervisionState.RUNNING), source("b", SupervisionState.DEGRADED)), 2, true, "g");
        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("group", "g").containsEntry("busConnected", true)
                .containsEntry("configuredSources", 2)
                .containsEntry("sources", Map.of("a", "RUNNING", "b", "DEGRADED"));
    }

    @Test
    void anySourceNotServingIsNotReady() {
        for (final SupervisionState state : new SupervisionState[] {SupervisionState.NEW, SupervisionState.STARTING,
            SupervisionState.RESTARTING, SupervisionState.FAILED, SupervisionState.STANDBY}) {
            assertThat(AdapterReadinessHealthIndicator.readiness(List.of(
                    source("a", SupervisionState.RUNNING), source("b", state)), 2, true, "g").getStatus())
                    .as(state.name()).isEqualTo(Status.DOWN);
        }
    }

    @Test
    void aDisconnectedBusOrAMissingSourceIsNotReady() {
        final List<SourceStatus> running = List.of(source("a", SupervisionState.RUNNING));
        assertThat(AdapterReadinessHealthIndicator.readiness(running, 1, false, "g").getStatus())
                .as("bus down").isEqualTo(Status.DOWN);
        assertThat(AdapterReadinessHealthIndicator.readiness(running, 2, true, "g").getStatus())
                .as("a configured source with no status").isEqualTo(Status.DOWN);
    }
}
