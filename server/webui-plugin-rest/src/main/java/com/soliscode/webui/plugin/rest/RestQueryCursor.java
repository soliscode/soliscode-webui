/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.rest;

import java.util.List;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.datasource.spi.QueryCursor;

/**
 * A {@link QueryCursor} over the JSON rows a REST GET returned, buffered in memory and handed out in
 * pages (plugin-spi.md). The schema is derived from the first row's carriers; an exhausted or cancelled
 * cursor returns empty pages. Cancellation is safe from any thread.
 */
final class RestQueryCursor implements QueryCursor {

    private final List<FieldMap> rows;
    private final TableSchema schema;
    private final int pageSize;
    private int position;
    private volatile boolean cancelled;

    RestQueryCursor(final List<FieldMap> bufferedRows, final int rowsPerPage) {
        this.rows = List.copyOf(bufferedRows);
        this.pageSize = rowsPerPage;
        this.schema = RestPlugin.schemaOf(this.rows);
    }

    @Override
    public TableSchema schema() {
        return schema;
    }

    @Override
    public List<FieldMap> nextPage() {
        if (cancelled || position >= rows.size()) {
            return List.of();
        }
        final int end = Math.min(position + pageSize, rows.size());
        final List<FieldMap> page = List.copyOf(rows.subList(position, end));
        position = end;
        return page;
    }

    @Override
    public void cancel() {
        cancelled = true;
    }

    @Override
    public void close() {
        cancel();
    }
}
