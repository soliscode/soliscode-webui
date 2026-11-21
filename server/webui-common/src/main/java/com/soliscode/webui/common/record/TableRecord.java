/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.record;

import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;

/**
 * A normalized record on the internal bus (doc 06 §Record model). {@code seq} is per
 * (table, partition) monotonic, assigned at the adapter — the basis of gap detection;
 * {@code srcTimestampMicros} is the source-ingress time for freshness measurement (L1).
 *
 * @param tableId the table the record belongs to, as named in the metadata
 * @param key the record's key within the table
 * @param seq the sequence number, monotonic per (table, partition) and assigned at the adapter; 0 for a
 *            snapshot row, which carries none
 * @param srcTimestampMicros the time the record entered from its source, in epoch microseconds; 0 for a
 *                           snapshot row
 * @param fields the record's columns
 */
public record TableRecord(
        String tableId, RecordKey key, long seq, long srcTimestampMicros, FieldMap fields) {

    /**
     * Validates the record.
     *
     * @throws NullPointerException if {@code tableId}, {@code key} or {@code fields} is null
     */
    public TableRecord {
        Objects.requireNonNull(tableId, "tableId");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(fields, "fields");
    }
}
