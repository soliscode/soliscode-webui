/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;

/**
 * UI-server → adapter request for a point-in-time snapshot of a table (transport-spi.md §Snapshots).
 * Kept as a record so it can grow fields without breaking the SPI.
 *
 * @param fromEpoch the caller's minimum expected lease epoch (issue #44 slice 3): the owner serves only if
 *                  its tenure epoch is at least this, so a stale/superseded singleton holder's snapshot is
 *                  fenced out. {@code 0} for a non-singleton source / an unfenced request.
 * @param params    the SCOPE being snapshotted (ADR-0035 §3), empty for the whole table. Every scope of a
 *                  table shares one last-value cache, so a request that did not say which scope it wanted
 *                  would be served whatever the table happens to hold — including rows from a directory
 *                  the caller has never opened.
 */
public record SnapshotRequest(long fromEpoch, FieldMap params) {

    /**
     * Checks the components.
     *
     * @throws NullPointerException if {@code params} is {@code null}
     */
    public SnapshotRequest {
        Objects.requireNonNull(params, "params");
    }

    /** An unfenced whole-table request (epoch 0). */
    public SnapshotRequest() {
        this(0L);
    }

    /**
     * The pre-ADR-0035 shape: a whole-table request at an epoch.
     *
     * @param epoch the caller's minimum expected lease epoch; {@code 0} for an unfenced request
     */
    public SnapshotRequest(final long epoch) {
        this(epoch, FieldMap.empty());
    }
}
