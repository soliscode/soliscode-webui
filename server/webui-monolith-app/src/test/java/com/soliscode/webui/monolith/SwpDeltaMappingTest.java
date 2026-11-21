/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.protocol.generated.v1.Delta;
import com.soliscode.webui.protocol.generated.v1.Row;
import com.soliscode.webui.view.ViewDelta;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The ViewDelta → DELTA proto mapping (all delta kinds and all FieldValue carrier types). */
class SwpDeltaMappingTest {

    @Test
    void buildDeltaMapsEveryKindAndFieldType() {
        final FieldMap full = FieldMap.builder()
                .string("s", "x")
                .int64("i", 1L)
                .float64("f", 2.5)
                .decimal("d", new BigDecimal("3.14"))
                .bool("b", true)
                .put("raw", new byte[] {1, 2})
                .build();
        final Delta delta = DeltaFrames.buildDelta(List.of(
                new ViewDelta.TotalRows(5),
                new ViewDelta.Enter(0, RecordKey.of("k0"), full),
                new ViewDelta.Patch(1, RecordKey.of("k1"), FieldMap.builder().int64("i", 9L).build()),
                new ViewDelta.Leave(2, RecordKey.of("k2")),
                new ViewDelta.Move(3, 1, RecordKey.of("k3"))), 5L);

        assertEquals(5, delta.getTotalRows());
        assertEquals(1, delta.getUpsertsCount());
        assertEquals(1, delta.getPatchesCount());
        assertEquals(1, delta.getDeletesCount());
        assertEquals(1, delta.getMovesCount());
        assertTrue(delta.getFreshnessTs() > 0, "freshness stamped");

        final Row row = delta.getUpserts(0);
        assertEquals("k0", row.getKey());
        assertEquals("x", row.getFieldsOrThrow("s").getStringValue());
        assertEquals(1L, row.getFieldsOrThrow("i").getInt64Value());
        assertEquals(2.5, row.getFieldsOrThrow("f").getFloat64Value());
        assertEquals("3.14", row.getFieldsOrThrow("d").getDecimalValue());
        assertTrue(row.getFieldsOrThrow("b").getBoolValue());
        assertArrayEquals(new byte[] {1, 2}, row.getFieldsOrThrow("raw").getBytesValue().toByteArray());

        assertEquals(3, delta.getMoves(0).getFromIndex());
        assertEquals(1, delta.getMoves(0).getToIndex());
        assertEquals(2, delta.getDeletes(0).getIndex());
    }
}
