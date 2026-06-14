package com.soliscode.webui.datasource.spi;

import java.util.Objects;

/**
 * A plugin's self-reported health (plugin-spi.md). The host polls {@link DataSourcePlugin#health()}
 * cheaply and maps transitions to client staleness — {@code DEGRADED}/{@code DOWN} surface as
 * {@code STALE}/{@code ERROR} table status.
 */
public record HealthStatus(State state, String detail) {

    /** Health states, best to worst. */
    public enum State { UP, DEGRADED, DOWN }

    public HealthStatus {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(detail, "detail");
    }

    public static HealthStatus up() {
        return new HealthStatus(State.UP, "");
    }

    public static HealthStatus degraded(final String detail) {
        return new HealthStatus(State.DEGRADED, detail);
    }

    public static HealthStatus down(final String detail) {
        return new HealthStatus(State.DOWN, detail);
    }
}
