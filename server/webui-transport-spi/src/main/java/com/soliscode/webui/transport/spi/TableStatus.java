package com.soliscode.webui.transport.spi;

/** Source health for a table, propagated to clients as staleness (transport-spi.md). */
public record TableStatus(State state, String detail) {

    public enum State { LIVE, STALE, ERROR }

    public static TableStatus live() {
        return new TableStatus(State.LIVE, "");
    }

    public static TableStatus stale(final String detail) {
        return new TableStatus(State.STALE, detail);
    }

    public static TableStatus error(final String detail) {
        return new TableStatus(State.ERROR, detail);
    }
}
