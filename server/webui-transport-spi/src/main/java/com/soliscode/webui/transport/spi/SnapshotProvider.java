package com.soliscode.webui.transport.spi;

/** Adapter-side snapshot source for a table (registered via {@link Transport#snapshotServer}). */
@FunctionalInterface
public interface SnapshotProvider {

    SnapshotResponse snapshot(SnapshotRequest request);
}
