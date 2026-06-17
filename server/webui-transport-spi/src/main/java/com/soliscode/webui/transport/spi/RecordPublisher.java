package com.soliscode.webui.transport.spi;

import com.soliscode.webui.common.record.RecordDelta;

/**
 * Adapter-side publisher for one table's sequenced delta stream. Implementations are thread-safe: a
 * single publisher may be shared and have {@link #publish} / {@link #status} called concurrently from
 * many threads (e.g. the plugin host serving several sources of one table), and per-(table, partition)
 * {@code seq} stays monotonic across them.
 */
public interface RecordPublisher extends AutoCloseable {

    /**
     * Publish a delta. For keyed deltas (Upsert/Patch/Delete) the transport partitions by key hash
     * (per-key ordering) and assigns the per-(table, partition) monotonic {@code seq}; a Clear is
     * delivered table-wide as {@code onClear} (doc 06 §Record model; transport-spi.md).
     */
    void publish(RecordDelta delta, long srcTimestampMicros);

    /** Publish a source-health transition for the table. */
    void status(TableStatus status);

    @Override
    void close();
}
