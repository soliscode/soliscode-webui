/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import java.util.List;

import com.soliscode.webui.common.record.TableRecord;

/**
 * Adapter-side supplier of a table's snapshot rows (transport-spi.md §Snapshots). In the plugin host
 * this is the stream-built last-value cache (or a plugin's {@code snapshot()}); it returns only the
 * rows — the transport stamps the per-partition watermark from its own seq counters, so the provider
 * never deals with sequence numbers (plugin-host.md §Snapshot service).
 */
@FunctionalInterface
public interface SnapshotProvider {

    /**
     * The current keyed last-value rows for the table. Must reflect every record the transport has
     * emitted (assigned a seq to) so far: the transport stamps the snapshot watermark from its seq
     * counters, and a watermark subscriber suppresses every delta with {@code seq <= watermark}, so any
     * emitted record missing from these rows would be lost on resume — neither in the snapshot nor
     * replayed. Returning rows newer than the watermark is harmless: keyed last-value semantics make the
     * snapshot⊕delta overlap idempotent.
     *
     * @param request the snapshot request, carrying the scope's params (empty for the whole table)
     * @return the table's current keyed last-value rows for that scope
     */
    List<TableRecord> rows(SnapshotRequest request);
}
