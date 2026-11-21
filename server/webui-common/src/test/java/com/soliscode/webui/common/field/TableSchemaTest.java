/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.field;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The typed table schema: ordered unique columns, type lookup, and validation. */
class TableSchemaTest {

    @Test
    void exposesOrderedColumnsAndTypeLookup() {
        final TableSchema schema = TableSchema.of(
                TableSchema.column("a", FieldType.INT64),
                TableSchema.column("b", FieldType.STRING));
        assertEquals(List.of("a", "b"), schema.ids());
        assertEquals(FieldType.INT64, schema.type("a"));
        assertEquals(FieldType.STRING, schema.type("b"));
        assertTrue(schema.contains("a"));
        assertFalse(schema.contains("c"));
        assertNull(schema.type("c"));
        assertEquals(2, schema.columns().size());
    }

    @Test
    void rejectsDuplicateColumnIds() {
        assertThrows(IllegalArgumentException.class, () -> TableSchema.of(
                TableSchema.column("a", FieldType.INT64),
                TableSchema.column("a", FieldType.STRING)));
    }

    @Test
    void columnRejectsABlankId() {
        assertThrows(IllegalArgumentException.class, () -> TableSchema.column(" ", FieldType.INT64));
        assertThrows(NullPointerException.class, () -> TableSchema.column("a", null));
    }

    @Test
    void columnsAreDefensivelyCopied() {
        final ArrayList<TableSchema.Column> columns = new ArrayList<>();
        columns.add(TableSchema.column("a", FieldType.INT64));
        final TableSchema schema = new TableSchema(columns);
        columns.clear();
        assertEquals(1, schema.columns().size(), "the schema keeps its own copy");
    }
}
