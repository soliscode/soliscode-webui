/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Validation + accessors of the snapshot/query/command SPI value types and the schema-aware TableSpec. */
class CapabilityTypesTest {

    @Test
    void tableSchemaRejectsDuplicateAndBlankColumns() {
        final TableSchema schema = TableSchema.of(
                TableSchema.column("a", FieldType.INT64), TableSchema.column("b", FieldType.STRING));
        assertEquals(FieldType.INT64, schema.type("a"));
        assertTrue(schema.contains("b"));
        assertEquals(List.of("a", "b"), schema.ids());
        assertThrows(IllegalArgumentException.class, () -> TableSchema.of(
                TableSchema.column("a", FieldType.INT64), TableSchema.column("a", FieldType.STRING)));
        assertThrows(IllegalArgumentException.class, () -> TableSchema.column(" ", FieldType.INT64));
    }

    @Test
    void tableSpecRequiresEachKeyColumnInTheSchema() {
        final TableSchema schema = TableSchema.of(TableSchema.column("k", FieldType.STRING));
        assertEquals(schema, TableSpec.of("t", List.of("k"), schema).schema());
        // the 2-arg factory synthesises a key-only schema
        assertTrue(TableSpec.of("t", List.of("k")).schema().contains("k"));
        assertThrows(IllegalArgumentException.class, () -> new TableSpec("t", List.of("missing"), schema, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new TableSpec(" ", List.of("k"), schema, Map.of()));
    }

    @Test
    void snapshotRequestValidatesMaxRows() {
        assertEquals(10, SnapshotRequest.of(10).maxRows());
        assertEquals(Optional.empty(), new SnapshotRequest(null, 5).filter());
        assertThrows(IllegalArgumentException.class, () -> SnapshotRequest.of(0));
    }

    @Test
    void querySpecValidatesRefAndPageSize() {
        assertEquals("q", new QuerySpec("q", FieldMap.empty(), 50).queryRef());
        assertThrows(IllegalArgumentException.class, () -> new QuerySpec(" ", FieldMap.empty(), 50));
        assertThrows(IllegalArgumentException.class, () -> new QuerySpec("q", FieldMap.empty(), 0));
    }

    @Test
    void commandRequestValidatesIdAndTimeout() {
        final CommandRequest command =
                new CommandRequest("c", UUID.randomUUID(), FieldMap.empty(), Map.of(), Duration.ofSeconds(2));
        assertEquals("c", command.commandId());
        assertThrows(IllegalArgumentException.class, () -> new CommandRequest(
                " ", UUID.randomUUID(), FieldMap.empty(), Map.of(), Duration.ofSeconds(2)));
        assertThrows(IllegalArgumentException.class, () -> new CommandRequest(
                "c", UUID.randomUUID(), FieldMap.empty(), Map.of(), Duration.ZERO));
    }

    @Test
    void fieldErrorRejectsABlankField() {
        assertEquals("f", new FieldError("f", "bad").field());
        assertThrows(IllegalArgumentException.class, () -> new FieldError(" ", "bad"));
    }
}
