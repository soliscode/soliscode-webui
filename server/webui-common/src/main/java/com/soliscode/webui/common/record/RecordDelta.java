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

    /** Full row at this key. */
    record Upsert(RecordKey key, FieldMap fields) implements RecordDelta {
        public Upsert {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(fields, "fields");
        }
    }

    /** Only the changed fields at this key; the view engine maintains the full current row. */
    record Patch(RecordKey key, FieldMap changed) implements RecordDelta {
        public Patch {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(changed, "changed");
        }
    }

    /** Removes the key. */
    record Delete(RecordKey key) implements RecordDelta {
        public Delete {
            Objects.requireNonNull(key, "key");
        }
    }

    /** Resets the whole table. */
    record Clear() implements RecordDelta {}
}
