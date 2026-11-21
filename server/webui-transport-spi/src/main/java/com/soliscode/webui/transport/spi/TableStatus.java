/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

/**
 * Source health for a table, propagated to clients as staleness (transport-spi.md).
 *
 * @param state  the health state
 * @param detail a human-readable reason for the state; empty for {@link #live()}
 */
public record TableStatus(State state, String detail) {

    /** A table's source health state. */
    public enum State {
        /** The source is connected and its data is current. */
        LIVE,
        /** The table's data may be out of date: its source is degraded, restarting or leaving service. */
        STALE,
        /** The source has failed and is not recovering on its own (e.g. its restart budget is exhausted). */
        ERROR
    }

    /**
     * A healthy source.
     *
     * @return a {@link State#LIVE} status with an empty detail
     */
    public static TableStatus live() {
        return new TableStatus(State.LIVE, "");
    }

    /**
     * A source whose data may be out of date.
     *
     * @param detail why the data may be stale
     * @return a {@link State#STALE} status carrying {@code detail}
     */
    public static TableStatus stale(final String detail) {
        return new TableStatus(State.STALE, detail);
    }

    /**
     * A failed source.
     *
     * @param detail what failed
     * @return a {@link State#ERROR} status carrying {@code detail}
     */
    public static TableStatus error(final String detail) {
        return new TableStatus(State.ERROR, detail);
    }
}
