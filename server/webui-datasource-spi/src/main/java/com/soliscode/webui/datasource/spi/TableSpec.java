package com.soliscode.webui.datasource.spi;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Identifies a table a plugin is asked to serve, derived from the metadata table definition
 * (plugin-spi.md). M1.5 carries the table id, key columns, and free-form source options; the typed
 * {@code TableSchema} arrives with the Metadata Service.
 */
public record TableSpec(String tableId, List<String> keyColumns, Map<String, String> sourceOptions) {

    public TableSpec {
        Objects.requireNonNull(tableId, "tableId");
        Objects.requireNonNull(keyColumns, "keyColumns");
        Objects.requireNonNull(sourceOptions, "sourceOptions");
        if (keyColumns.isEmpty()) {
            throw new IllegalArgumentException("a table must have at least one key column");
        }
        keyColumns = List.copyOf(keyColumns);
        sourceOptions = Map.copyOf(sourceOptions);
    }

    public static TableSpec of(final String tableId, final List<String> keyColumns) {
        return new TableSpec(tableId, keyColumns, Map.of());
    }
}
