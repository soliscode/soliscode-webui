/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.protocol.generated.v1.ColumnSchema;
import com.soliscode.webui.protocol.generated.v1.ColumnType;

/**
 * Pure functions over a served table's wire schema.
 *
 * <p>Extracted from {@code ResumableSession} for its size cap, and they read better here anyway:
 * nothing in them is about a session, a subscription or a socket — they answer questions about a
 * {@link ColumnSchema} list, which is why both of their callers could pass one in and get an answer
 * back with no context at all.
 */
final class ColumnSchemas {

    private ColumnSchemas() {
    }

    // LinkedHashMap (insertion order = the served ColumnSchema order): the captured schema is compared for
    // schema-change invalidation with an order-sensitive comparison (ResumableSession.sameSchema), so the order must be
    // preserved (a pure reorder is a schema change — VirtualTableService serves a fresh output table for it).
    static Map<String, FieldType> fieldTypes(final List<ColumnSchema> schema) {
        final Map<String, FieldType> types = new LinkedHashMap<>();
        for (final ColumnSchema column : schema) {
            types.put(column.getId(), fieldType(column.getType()));
        }
        return types;
    }

    private static FieldType fieldType(final ColumnType type) {
        return switch (type) {
            case COLUMN_TYPE_STRING -> FieldType.STRING;
            case COLUMN_TYPE_INT64 -> FieldType.INT64;
            case COLUMN_TYPE_FLOAT64 -> FieldType.FLOAT64;
            case COLUMN_TYPE_DECIMAL -> FieldType.DECIMAL;
            case COLUMN_TYPE_BOOL -> FieldType.BOOL;
            case COLUMN_TYPE_TIMESTAMP -> FieldType.TIMESTAMP;
            case COLUMN_TYPE_ENUM -> FieldType.ENUM;
            default -> FieldType.BYTES;
        };
    }

    static boolean isColumn(final List<ColumnSchema> schema, final String columnId) {
        for (final ColumnSchema column : schema) {
            if (column.getId().equals(columnId)) {
                return true;
            }
        }
        return false;
    }
}
