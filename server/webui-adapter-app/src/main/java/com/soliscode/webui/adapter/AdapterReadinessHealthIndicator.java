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
        final Map<String, String> bySource = new LinkedHashMap<>();
        boolean allServing = statuses.size() == adapter.configuredSourceCount();
        for (final SourceStatus status : statuses) {
            bySource.put(status.sourceId(), status.state().name());
            allServing &= isServing(status.state());
        }
        final boolean busConnected = adapter.busConnected();
        final Health.Builder builder = (busConnected && allServing) ? Health.up() : Health.down();
        return builder
                .withDetail("group", adapter.group())
                .withDetail("busConnected", busConnected)
                .withDetail("configuredSources", adapter.configuredSourceCount())
                .withDetail("sources", bySource)
                .build();
    }

    private static boolean isServing(final SupervisionState state) {
        return state == SupervisionState.RUNNING || state == SupervisionState.DEGRADED;
    }
}
