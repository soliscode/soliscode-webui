/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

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
     *
     * @param delta              the delta to publish: a keyed Upsert/Patch/Delete, or a table-wide Clear
     * @param srcTimestampMicros the source-ingress time, epoch microseconds
     */
    void publish(RecordDelta delta, long srcTimestampMicros);

    /**
     * Publish a delta stamped with the active tenure's {@code leaseEpoch} (issue #44 slice 2): the
     * subscriber fences out records from a superseded (lower-epoch) singleton holder after a failover.
     * {@code leaseEpoch == 0} means unfenced (a non-singleton source, or a single-adapter deployment). The
     * default drops the epoch (delegates to {@link #publish(RecordDelta, long)}); a multi-holder transport
     * (Kafka) overrides it to carry the epoch on the record.
     *
     * @param delta              the delta to publish: a keyed Upsert/Patch/Delete, or a table-wide Clear
     * @param srcTimestampMicros the source-ingress time, epoch microseconds
     * @param leaseEpoch         the publishing tenure's lease epoch, or {@code 0} for an unfenced source
     */
    default void publish(final RecordDelta delta, final long srcTimestampMicros, final long leaseEpoch) {
        publish(delta, srcTimestampMicros);
    }

    /**
     * Publish a source-health transition for the table.
     *
     * @param status the table's new source health, delivered to subscribers' {@link RecordHandler#onStatus}
     */
    void status(TableStatus status);

    @Override
    void close();
}
