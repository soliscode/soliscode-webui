/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.Objects;

/**
 * A plugin's self-reported health (plugin-spi.md). The host polls {@link DataSourcePlugin#health()}
 * cheaply and maps transitions to table status: {@code DEGRADED} surfaces as {@code STALE} while the
 * source keeps serving; {@code DOWN} makes the host stop and restart the source, its tables {@code STALE}
 * while it restarts and {@code ERROR} once the restart budget is spent.
 *
 * @param state  how healthy the source is
 * @param detail a human-readable explanation of the state; empty when there is nothing to say
 */
public record HealthStatus(State state, String detail) {

    /** Health states, best to worst. */
    public enum State {
        /** The source is serving normally. */
        UP,
        /**
         * The source is serving, but impaired. The host keeps it running and its tables surface as
         * {@code STALE} until it reports {@code UP} again.
         */
        DEGRADED,
        /**
         * The source is not serving. The host stops and restarts it: its tables surface as {@code STALE}
         * while it restarts, and as {@code ERROR} once the restart budget is spent.
         */
        DOWN
    }

    /**
     * Validates the status.
     *
     * @throws NullPointerException if {@code state} or {@code detail} is null
     */
    public HealthStatus {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(detail, "detail");
    }

    /**
     * A healthy status with no detail.
     *
     * @return an {@link State#UP} status with an empty detail
     */
    public static HealthStatus up() {
        return new HealthStatus(State.UP, "");
    }

    /**
     * An impaired-but-serving status.
     *
     * @param detail what is impaired, for operators; must not be null
     * @return a {@link State#DEGRADED} status
     * @throws NullPointerException if {@code detail} is null
     */
    public static HealthStatus degraded(final String detail) {
        return new HealthStatus(State.DEGRADED, detail);
    }

    /**
     * A not-serving status.
     *
     * @param detail why the source is down, for operators; must not be null
     * @return a {@link State#DOWN} status
     * @throws NullPointerException if {@code detail} is null
     */
    public static HealthStatus down(final String detail) {
        return new HealthStatus(State.DOWN, detail);
    }
}
