/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.protocol.generated.v1.ColumnSchema;
import com.soliscode.webui.protocol.generated.v1.ColumnType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A served table's wire schema read as compiled field types, which a subscription's filter compiles against. */
class ColumnSchemasTest {

    private static ColumnSchema column(final String id, final ColumnType type) {
        return ColumnSchema.newBuilder().setId(id).setType(type).build();
    }

    /** Every wire type maps to its own field type, in schema order; an unspecified type is BYTES. */
    @Test
    void eachWireTypeMapsToItsFieldTypeInSchemaOrder() {
        final Map<String, FieldType> types = ColumnSchemas.fieldTypes(List.of(
                column("s", ColumnType.COLUMN_TYPE_STRING),
                column("i", ColumnType.COLUMN_TYPE_INT64),
                column("f", ColumnType.COLUMN_TYPE_FLOAT64),
                column("d", ColumnType.COLUMN_TYPE_DECIMAL),
                column("b", ColumnType.COLUMN_TYPE_BOOL),
                column("t", ColumnType.COLUMN_TYPE_TIMESTAMP),
                column("e", ColumnType.COLUMN_TYPE_ENUM),
                column("x", ColumnType.COLUMN_TYPE_BYTES),
                column("u", ColumnType.COLUMN_TYPE_UNSPECIFIED)));

        assertEquals(List.of("s", "i", "f", "d", "b", "t", "e", "x", "u"), List.copyOf(types.keySet()));
        assertEquals(List.of(FieldType.STRING, FieldType.INT64, FieldType.FLOAT64, FieldType.DECIMAL,
                FieldType.BOOL, FieldType.TIMESTAMP, FieldType.ENUM, FieldType.BYTES, FieldType.BYTES),
                List.copyOf(types.values()));
    }

    @Test
    void aColumnIsOneTheSchemaNames() {
        final List<ColumnSchema> schema = List.of(column("dir", ColumnType.COLUMN_TYPE_STRING));
        assertTrue(ColumnSchemas.isColumn(schema, "dir"));
        assertFalse(ColumnSchemas.isColumn(schema, "name"));
    }
}
