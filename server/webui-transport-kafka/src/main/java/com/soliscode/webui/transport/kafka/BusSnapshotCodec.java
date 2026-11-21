/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.kafka;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.google.protobuf.InvalidProtocolBufferException;
import com.soliscode.webui.bus.generated.v1.BusRecord;
import com.soliscode.webui.bus.generated.v1.BusSnapshotChunk;
import com.soliscode.webui.common.record.RecordDelta;
import com.soliscode.webui.common.record.RecordDelta.Upsert;
import com.soliscode.webui.common.record.TableRecord;

/**
 * Serializes a cross-process snapshot chunk (issue #44 slice 3) to/from the {@link BusSnapshotChunk}
 * Protobuf carried as the Kafka value on {@code swp.snap.resp.<uiServerId>}. Rows reuse the
 * {@link BusRecordCodec} Upsert encoding (a snapshot row is keyed last-value: key + fields; its seq/srcTs
 * are 0 and not carried). The correlation/serve ids, watermark, lease epoch, and terminal/error flags ride
 * in the chunk envelope.
 */
final class BusSnapshotCodec {

    private BusSnapshotCodec() {
    }

    static byte[] encode(final String correlationId, final String serveId, final long chunkSeq,
            final List<TableRecord> rows, final boolean last, final Map<Integer, Long> highWater,
            final long leaseEpoch, final boolean error, final String errorMessage) {
        final BusSnapshotChunk.Builder chunk = BusSnapshotChunk.newBuilder()
                .setCorrelationId(correlationId)
                .setServeId(serveId)
                .setChunkSeq(chunkSeq)
                .setLast(last)
                .setLeaseEpoch(leaseEpoch)
                .setError(error)
                .setErrorMessage(errorMessage == null ? "" : errorMessage)
                .putAllHighWater(highWater);
        for (final TableRecord row : rows) {
            chunk.addRows(BusRecordCodec.toBusRecord(new Upsert(row.key(), row.fields())));
        }
        return chunk.build().toByteArray();
    }

    static BusSnapshotChunk decode(final byte[] bytes) {
        try {
            return BusSnapshotChunk.parseFrom(bytes);
        } catch (final InvalidProtocolBufferException e) {
            throw new IllegalArgumentException("malformed BusSnapshotChunk", e);
        }
    }

    /**
     * The chunk's rows as {@link TableRecord}s (seq/srcTs 0 — a snapshot row is keyed last-value). A snapshot
     * row is always an {@link Upsert} (that is how {@code serveSnapshot} encodes it); a non-Upsert is a
     * protocol violation and throws so the caller fails the request closed rather than silently drop a row
     * (which would complete a partial snapshot whose watermark suppresses replay of the missing key).
     */
    static List<TableRecord> rows(final String tableId, final BusSnapshotChunk chunk) {
        final List<TableRecord> rows = new ArrayList<>(chunk.getRowsCount());
        for (final BusRecord record : chunk.getRowsList()) {
            final RecordDelta delta = BusRecordCodec.toDelta(record);
            if (!(delta instanceof Upsert upsert)) {
                throw new IllegalArgumentException(
                        "snapshot row is not an Upsert: " + delta.getClass().getSimpleName());
            }
            rows.add(new TableRecord(tableId, upsert.key(), 0L, 0L, upsert.fields()));
        }
        return rows;
    }
}
