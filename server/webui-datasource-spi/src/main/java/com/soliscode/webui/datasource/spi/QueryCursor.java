/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.List;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.TableSchema;

/**
 * A forward, paged result of a {@link DataSourcePlugin#query} call (plugin-spi.md). Unlike a snapshot a
 * query has no source {@link TableSpec}, so the cursor declares its own result {@link #schema()}.
 *
 * <p><b>Lifecycle.</b> {@link #nextPage()} is single-consumer: each call returns up to the requested page
 * size; an empty list means exhausted, and every subsequent call also returns empty doing no backend
 * work. {@link #cancel()} and {@link #close()} are safe from any thread, idempotent, and non-blocking;
 * cancel causes an in-flight {@code nextPage()} to finish promptly and yields no further rows.
 * {@code close()} is equivalent to cancel plus releasing resources.
 */
public interface QueryCursor extends AutoCloseable {

    /**
     * The column types of this query's rows.
     *
     * @return the result schema every row of this cursor conforms to
     */
    TableSchema schema();

    /**
     * The next page (up to the page size); an empty list means the cursor is exhausted.
     *
     * @return at most {@link QuerySpec#pageSize()} rows; empty once exhausted or cancelled
     */
    List<FieldMap> nextPage();

    /** Abort the query; safe from any thread. */
    void cancel();

    @Override
    void close();
}
