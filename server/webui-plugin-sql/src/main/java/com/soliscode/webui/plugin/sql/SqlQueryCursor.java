/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.sql;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.datasource.spi.QueryCursor;

/**
 * A {@link QueryCursor} streaming a JDBC {@link ResultSet} in pages (plugin-spi.md). It owns the
 * connection/statement/result set and releases them on exhaustion, {@link #cancel()}, or {@link #close()}
 * — all idempotent and safe from any thread (an exhausted or cancelled cursor returns empty pages).
 */
final class SqlQueryCursor implements QueryCursor {

    private final Connection connection;
    private final PreparedStatement statement;
    private final ResultSet resultSet;
    private final int pageSize;
    private final TableSchema schema;
    private final Consumer<SqlQueryCursor> onClose;
    private final AtomicBoolean closed = new AtomicBoolean();

    SqlQueryCursor(final Connection openConnection, final PreparedStatement openStatement,
            final ResultSet openResultSet, final int rowsPerPage,
            final Consumer<SqlQueryCursor> deregister) throws SQLException {
        this.connection = openConnection;
        this.statement = openStatement;
        this.resultSet = openResultSet;
        this.pageSize = rowsPerPage;
        this.onClose = deregister;
        this.schema = schemaOf(openResultSet.getMetaData());
    }

    @Override
    public TableSchema schema() {
        return schema;
    }

    @Override
    public List<FieldMap> nextPage() {
        if (closed.get()) {
            return List.of();
        }
        try {
            final ResultSetMetaData meta = resultSet.getMetaData();
            final List<FieldMap> page = new ArrayList<>();
            while (page.size() < pageSize && resultSet.next()) {
                page.add(SqlPlugin.rowToFieldMap(resultSet, meta));
            }
            if (page.isEmpty()) {
                close();   // exhausted — release resources; further calls stay empty
            }
            return page;
        } catch (final SQLException e) {
            close();
            throw new IllegalStateException("query paging failed", e);
        }
    }

    @Override
    public void cancel() {
        try {
            statement.cancel();   // abort an in-flight nextPage running on another thread (best-effort)
        } catch (final SQLException ignored) {
            // the statement may already be done or closed
        }
        close();
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            closeQuietly(resultSet);
            closeQuietly(statement);
            closeQuietly(connection);
            onClose.accept(this);
        }
    }

    private static TableSchema schemaOf(final ResultSetMetaData meta) throws SQLException {
        final List<TableSchema.Column> columns = new ArrayList<>();
        for (int i = 1; i <= meta.getColumnCount(); i++) {
            columns.add(TableSchema.column(meta.getColumnLabel(i), SqlPlugin.fieldType(meta.getColumnType(i))));
        }
        return new TableSchema(columns);
    }

    private static void closeQuietly(final AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (final Exception ignored) {
            // best-effort cleanup; nothing actionable on close failure
        }
    }
}
