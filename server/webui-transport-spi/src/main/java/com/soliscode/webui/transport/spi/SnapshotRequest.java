package com.soliscode.webui.transport.spi;

/** Snapshot request parameters (M1: bounded row cap; filters land with the view engine). */
public record SnapshotRequest(int maxRows) {

    public static SnapshotRequest all() {
        return new SnapshotRequest(Integer.MAX_VALUE);
    }
}
