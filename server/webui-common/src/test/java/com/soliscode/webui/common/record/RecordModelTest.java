/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.record;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordDelta.Clear;
import com.soliscode.webui.common.record.RecordDelta.Delete;
import com.soliscode.webui.common.record.RecordDelta.Patch;
import com.soliscode.webui.common.record.RecordDelta.Upsert;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RecordModelTest {

    @Test
    void recordKeyRejectsNullAndStringifies() {
        assertThrows(NullPointerException.class, () -> new RecordKey(null));
        assertEquals("AAPL", RecordKey.of("AAPL").toString());
    }

    @Test
    void tableRecordValidatesRequiredFields() {
        final RecordKey key = RecordKey.of("AAPL");
        final TableRecord rec = new TableRecord("table.quotes", key, 7L, 123L, FieldMap.empty());
        assertEquals("table.quotes", rec.tableId());
        assertEquals(7L, rec.seq());
        assertThrows(NullPointerException.class,
                () -> new TableRecord(null, key, 1L, 1L, FieldMap.empty()));
        assertThrows(NullPointerException.class,
                () -> new TableRecord("t", key, 1L, 1L, null));
    }

    @Test
    void deltaVariantsRejectNull() {
        final RecordKey key = RecordKey.of("k");
        assertThrows(NullPointerException.class, () -> new Upsert(null, FieldMap.empty()));
        assertThrows(NullPointerException.class, () -> new Upsert(key, null));
        assertThrows(NullPointerException.class, () -> new Patch(null, FieldMap.empty()));
        assertThrows(NullPointerException.class, () -> new Patch(key, null));
        assertThrows(NullPointerException.class, () -> new Delete(null));
    }

    @Test
    void sealedDeltaIsExhaustiveOverSwitch() {
        final RecordKey key = RecordKey.of("k");
        for (final RecordDelta delta : new RecordDelta[] {
                new Upsert(key, FieldMap.empty()),
                new Patch(key, FieldMap.empty()),
                new Delete(key),
                new Clear()}) {
            // Exhaustive switch compiles without a default — the point of the sealed hierarchy.
            final String kind = switch (delta) {
                case Upsert u -> "upsert:" + u.key();
                case Patch p -> "patch:" + p.key();
                case Delete d -> "delete:" + d.key();
                case Clear() -> "clear";
            };
            assertEquals(true, kind.startsWith("upsert") || kind.startsWith("patch")
                    || kind.startsWith("delete") || kind.equals("clear"));
        }
    }
}
