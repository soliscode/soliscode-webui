package com.soliscode.webui.transport.spi;

/**
 * UI-server → adapter request for a point-in-time snapshot of a table (transport-spi.md §Snapshots).
 * The MVP requests the whole table; column projection / key filtering land with the view engine
 * (doc 06). Kept as a record so it can grow fields without breaking the SPI.
 *
 * @param fromEpoch the caller's minimum expected lease epoch (issue #44 slice 3): the owner serves only if
 *                  its tenure epoch is at least this, so a stale/superseded singleton holder's snapshot is
 *                  fenced out. {@code 0} for a non-singleton source / an unfenced request.
 */
public record SnapshotRequest(long fromEpoch) {

    /** An unfenced whole-table request (epoch 0). */
    public SnapshotRequest() {
        this(0L);
    }
}
