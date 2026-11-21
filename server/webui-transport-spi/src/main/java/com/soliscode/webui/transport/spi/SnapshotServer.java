/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

/**
 * Handle for a registered snapshot provider (transport-spi.md §Snapshots). The adapter registers a
 * {@link SnapshotProvider} for a table via {@link Transport#snapshotServer}; closing this handle
 * deregisters it (and releases any bus-side resources). Idempotent.
 */
public interface SnapshotServer extends AutoCloseable {

    @Override
    void close();
}
