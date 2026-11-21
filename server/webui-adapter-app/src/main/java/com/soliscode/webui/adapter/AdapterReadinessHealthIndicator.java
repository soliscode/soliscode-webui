/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.adapter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import com.soliscode.webui.plugin.host.SourceStatus;
import com.soliscode.webui.plugin.host.supervise.SupervisionState;

/**
 * Adapter {@code /health/ready} contributor (server-apps-and-plugins.md §webui-adapter-app): ready when
 * the bus is connected and all configured plugins have started. A source counts as started once it is
 * {@code RUNNING} (or {@code DEGRADED} — serving but impaired); {@code STARTING}/{@code RESTARTING}/
 * {@code FAILED} are not ready. Bus connectivity is a bounded {@link
 * com.soliscode.webui.transport.spi.Transport#isConnected() transport liveness probe}, so a broker that
 * drops after startup flips readiness DOWN even while sources still report RUNNING.
 *
 * <p>When autostart is disabled the adapter is intentionally idle, so readiness is UP with no sources.
 */
@Component
final class AdapterReadinessHealthIndicator implements HealthIndicator {

    private final AdapterHost adapter;

    AdapterReadinessHealthIndicator(final AdapterHost adapterHost) {
        this.adapter = adapterHost;
    }

    @Override
    public Health health() {
        if (!adapter.autostartEnabled()) {
            return Health.up().withDetail("autostart", "disabled").build();
        }
        if (!adapter.started()) {
            return Health.down().withDetail("reason", "sources not started yet").build();
        }
        final List<SourceStatus> statuses = List.copyOf(adapter.sourceStatus());
        final int configured = adapter.configuredSourceCount();
        return readiness(statuses, configured, adapter.busConnected(), adapter.group());
    }

    /**
     * A started adapter's readiness: UP when the bus is connected and every configured source reports and
     * is serving, else DOWN; either way with the group, the bus, the configured count and each source's state.
     *
     * @param statuses     each running source's state, in the host's order
     * @param configured   how many sources are configured
     * @param busConnected whether the bus probe answered
     * @param group        the adapter group
     * @return the readiness health
     */
    static Health readiness(final List<SourceStatus> statuses, final int configured, final boolean busConnected,
            final String group) {
        final Map<String, String> bySource = new LinkedHashMap<>();
        boolean allServing = statuses.size() == configured;
        for (final SourceStatus status : statuses) {
            bySource.put(status.sourceId(), status.state().name());
            allServing &= isServing(status.state());
        }
        final Health.Builder builder = (busConnected && allServing) ? Health.up() : Health.down();
        return builder
                .withDetail("group", group)
                .withDetail("busConnected", busConnected)
                .withDetail("configuredSources", configured)
                .withDetail("sources", bySource)
                .build();
    }

    private static boolean isServing(final SupervisionState state) {
        return state == SupervisionState.RUNNING || state == SupervisionState.DEGRADED;
    }
}
