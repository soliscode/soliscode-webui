package com.soliscode.webui.transport.spi;

/**
 * UI-server → adapter request for a point-in-time snapshot of a table (transport-spi.md §Snapshots).
 * The MVP requests the whole table; column projection / key filtering land with the view engine
 * (doc 06). Kept as a record so it can grow fields without breaking the SPI.
 */
public record SnapshotRequest() {
}
