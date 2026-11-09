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
 */
public record TableSchema(List<Column> columns) {

    /** A single column: a non-blank id and its logical type. */
    public record Column(String id, FieldType type) {
        public Column {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(type, "type");
            if (id.isBlank()) {
                throw new IllegalArgumentException("column id must not be blank");
            }
        }
    }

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

    /** The type of {@code columnId}, or {@code null} if the schema has no such column. */
    public @Nullable FieldType type(final String columnId) {
        for (final Column column : columns) {
            if (column.id().equals(columnId)) {
                return column.type();
            }
        }
        return null;
    }

    /** Whether {@code columnId} is present. */
    public boolean contains(final String columnId) {
        return type(columnId) != null;
    }

    /** The column ids, in order. */
    public List<String> ids() {
        return columns.stream().map(Column::id).toList();
    }

    public static TableSchema of(final Column... columns) {
        return new TableSchema(List.of(columns));
    }

    public static Column column(final String id, final FieldType type) {
        return new Column(id, type);
    }
}
