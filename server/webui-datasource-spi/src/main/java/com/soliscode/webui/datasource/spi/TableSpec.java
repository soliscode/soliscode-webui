package com.soliscode.webui.datasource.spi;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;

/**
 * Identifies a table a plugin is asked to serve, derived from the metadata table definition
 * (plugin-spi.md): the table id, key columns, the typed {@link TableSchema}, and free-form source
 * options. The schema is authoritative for the table's column types (snapshot/query results reference it
 * rather than re-declaring a schema); every key column must appear in it.
 */
public record TableSpec(String tableId, List<String> keyColumns, TableSchema schema,
        Map<String, String> sourceOptions, List<String> params) {

    /**
     * The pre-ADR-0035 shape, kept so every existing construction compiles and means the same: a
     * table that declares no params is unscoped, which is what every table was.
     *
     * @param id       the table id
     * @param keys     its key columns
     * @param columns  its schema
     * @param options  source-specific static options
     */
    public TableSpec(final String id, final List<String> keys, final TableSchema columns,
            final Map<String, String> options) {
        this(id, keys, columns, options, List.of());
    }

    public TableSpec {
        Objects.requireNonNull(tableId, "tableId");
        Objects.requireNonNull(keyColumns, "keyColumns");
        Objects.requireNonNull(schema, "schema");
        Objects.requireNonNull(sourceOptions, "sourceOptions");
        if (tableId.isBlank()) {
            throw new IllegalArgumentException("tableId must not be blank");
        }
        if (keyColumns.isEmpty()) {
            throw new IllegalArgumentException("a table must have at least one key column");
        }
        Objects.requireNonNull(params, "params");
        keyColumns = List.copyOf(keyColumns);
        sourceOptions = Map.copyOf(sourceOptions);
        params = List.copyOf(params);
        for (final String keyColumn : keyColumns) {
            if (!schema.contains(keyColumn)) {
                throw new IllegalArgumentException("key column '" + keyColumn + "' is not in the table schema");
            }
        }
    }

    /** A table with an explicit schema and no source options. */
    public static TableSpec of(final String tableId, final List<String> keyColumns, final TableSchema schema) {
        return new TableSpec(tableId, keyColumns, schema, Map.of());
    }

    /**
     * A table whose only known columns are its (string) keys — the minimal schema for a SUBSCRIBE-only
     * source that streams full rows without a declared column schema.
     */
    public static TableSpec of(final String tableId, final List<String> keyColumns) {
        return new TableSpec(tableId, keyColumns, keyOnlySchema(keyColumns), Map.of());
    }

    private static TableSchema keyOnlySchema(final List<String> keyColumns) {
        return new TableSchema(keyColumns.stream()
                .map(keyColumn -> TableSchema.column(keyColumn, FieldType.STRING)).toList());
    }
}
