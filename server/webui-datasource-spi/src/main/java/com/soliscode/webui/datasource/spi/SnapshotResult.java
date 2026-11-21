/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.Iterator;
import java.util.Map;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * A streamed point-in-time snapshot of a table (plugin-spi.md). The host chunks {@link #rows()} toward
 * the bus and reconciles against the live stream, so the result carries no sequence numbers.
 *
 * <p><b>Consistency.</b> The snapshot must reflect every record the plugin had already delivered to its
 * {@link SubscriptionListener} before {@code snapshot()} was invoked (read-your-own-emits relative to the
 * live stream) — e.g. a JDBC plugin must not snapshot from a replica lagging its own change feed. The
 * host captures the per-partition high-water sequence before calling, then replays later deltas over the
 * snapshot. Rows are <em>full</em> rows (never patches), at most one per {@link RecordKey}. Changes
 * concurrent with snapshot construction may or may not appear.
 *
 * <p><b>Lifecycle.</b> {@link #rows()} is single-consumer / one-shot; {@link #close()} is idempotent,
 * releases backend resources, and is safe to call from any thread. The column types are those of the
 * table's {@link TableSpec#schema()} (this result does not re-declare a schema).
 */
public interface SnapshotResult extends AutoCloseable {

    /**
     * The snapshot rows, streamed in no particular order; iterate once.
     *
     * @return the rows, each a full row under its key, at most one per key
     */
    Iterator<Map.Entry<RecordKey, FieldMap>> rows();

    /**
     * Whether the snapshot was cut short of the full result (e.g. by {@code maxRows}).
     *
     * @return {@code true} if rows were left out
     */
    boolean truncated();

    @Override
    void close();
}
