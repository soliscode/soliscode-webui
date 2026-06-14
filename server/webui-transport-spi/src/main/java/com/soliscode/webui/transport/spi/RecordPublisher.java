package com.soliscode.webui.transport.spi;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/** Adapter-side publisher for one table's record stream. */
public interface RecordPublisher extends AutoCloseable {

    /**
     * Publish a record. The transport partitions by {@code key} hash (per-key ordering) and
     * assigns the per-(table, partition) monotonic {@code seq} — the basis of gap detection
     * downstream (doc 06 §Record model; transport-spi.md).
     */
    void publish(RecordKey key, FieldMap fields, long srcTimestampMicros);

    /** Publish a source-health transition for the table. */
    void status(TableStatus status);

    @Override
    void close();
}
