/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.common.field;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/**
 * The typed column shape of a table: an ordered list of {@link Column}s, each a unique id with a
 * {@link FieldType} (plugin-spi.md). Carries no display, physical-source, or formatting metadata — only
 * the logical type contract the framework relies on (snapshot/query results, key validation, expression
 * type-checking). Shared by the data-source and transport SPIs, so it lives in {@code webui-common}.
 *
 * @param columns the columns, in order; copied, and their ids must be unique
 */
public record TableSchema(List<Column> columns) {

    /**
     * A single column: a non-blank id and its logical type.
     *
     * @param id the column id, unique within its table; not blank
     * @param type the column's logical type
     */
    public record Column(String id, FieldType type) {
        /**
         * Validates the column.
         *
         * @throws NullPointerException if {@code id} or {@code type} is null
         * @throws IllegalArgumentException if {@code id} is blank
         */
        public Column {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(type, "type");
            if (id.isBlank()) {
                throw new IllegalArgumentException("column id must not be blank");
            }
        }
    }

    /**
     * Validates and copies the columns.
     *
     * @throws NullPointerException if {@code columns} or any column in it is null
     * @throws IllegalArgumentException if two columns share an id
     */
    public TableSchema {
        Objects.requireNonNull(columns, "columns");
        columns = List.copyOf(columns);
        final Set<String> seen = new LinkedHashSet<>();
        for (final Column column : columns) {
            if (!seen.add(column.id())) {
                throw new IllegalArgumentException("duplicate column id: " + column.id());
            }
        }
    }

    /**
     * The type of {@code columnId}, or {@code null} if the schema has no such column.
     *
     * @param columnId the column id to look up
     * @return the column's type, or {@code null} if absent
     */
    public @Nullable FieldType type(final String columnId) {
        for (final Column column : columns) {
            if (column.id().equals(columnId)) {
                return column.type();
            }
        }
        return null;
    }

    /**
     * Whether {@code columnId} is present.
     *
     * @param columnId the column id to look up
     * @return {@code true} if the schema has a column with that id
     */
    public boolean contains(final String columnId) {
        return type(columnId) != null;
    }

    /**
     * The column ids, in order.
     *
     * @return an unmodifiable list of the ids, in column order
     */
    public List<String> ids() {
        return columns.stream().map(Column::id).toList();
    }

    /**
     * A schema of the given columns, in order.
     *
     * @param columns the columns; their ids must be unique
     * @return the schema
     * @throws NullPointerException if any column is null
     * @throws IllegalArgumentException if two columns share an id
     */
    public static TableSchema of(final Column... columns) {
        return new TableSchema(List.of(columns));
    }

    /**
     * A column, for use with {@link #of(Column...)}.
     *
     * @param id the column id; not blank
     * @param type the column's logical type
     * @return the column
     * @throws NullPointerException if {@code id} or {@code type} is null
     * @throws IllegalArgumentException if {@code id} is blank
     */
    public static Column column(final String id, final FieldType type) {
        return new Column(id, type);
    }
}
