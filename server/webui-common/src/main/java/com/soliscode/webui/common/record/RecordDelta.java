/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.record;

import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;

/**
 * A change to one record in a table (doc 06 §Record model). Sealed: every delta is an
 * {@link Upsert} (full row), {@link Patch} (changed fields only — the dominant market-data case),
 * {@link Delete} (row removed), or {@link Clear} (table reset, triggers re-snapshot).
 */
public sealed interface RecordDelta
        permits RecordDelta.Upsert, RecordDelta.Patch, RecordDelta.Delete, RecordDelta.Clear {

    /**
     * Full row at this key.
     *
     * @param key the record's key within its table
     * @param fields every column of the row
     */
    record Upsert(RecordKey key, FieldMap fields) implements RecordDelta {
        /**
         * Validates the delta.
         *
         * @throws NullPointerException if {@code key} or {@code fields} is null
         */
        public Upsert {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(fields, "fields");
        }
    }

    /**
     * Only the changed fields at this key; the view engine maintains the full current row.
     *
     * @param key the record's key within its table
     * @param changed the columns that changed, with their new values; the rest are unchanged
     */
    record Patch(RecordKey key, FieldMap changed) implements RecordDelta {
        /**
         * Validates the delta.
         *
         * @throws NullPointerException if {@code key} or {@code changed} is null
         */
        public Patch {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(changed, "changed");
        }
    }

    /**
     * Removes the key.
     *
     * @param key the key of the record removed
     */
    record Delete(RecordKey key) implements RecordDelta {
        /**
         * Validates the delta.
         *
         * @throws NullPointerException if {@code key} is null
         */
        public Delete {
            Objects.requireNonNull(key, "key");
        }
    }

    /** Resets the whole table. */
    record Clear() implements RecordDelta {}
}
