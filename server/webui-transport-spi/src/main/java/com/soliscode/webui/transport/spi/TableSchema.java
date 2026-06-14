package com.soliscode.webui.transport.spi;

import java.util.List;

/** Ordered column schema for a table. */
public record TableSchema(List<ColumnSchema> columns) {

    public TableSchema {
        columns = List.copyOf(columns);
    }
}
