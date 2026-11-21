/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.sql;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.TableSchema;
import com.soliscode.webui.datasource.spi.CommandRequest;
import com.soliscode.webui.datasource.spi.DataSourcePlugin;
import com.soliscode.webui.datasource.spi.QuerySpec;
import com.soliscode.webui.datasource.spi.TableSpec;
import com.soliscode.webui.test.datasource.AbstractDataSourcePluginTck;

/** Runs the reusable plugin TCK against {@link SqlPlugin} over a real PostgreSQL (Testcontainers). */
@Testcontainers
class SqlPluginTckTest extends AbstractDataSourcePluginTck {

    static final int SEED_ROWS = 25;   // ≥ the TCK's 20-delivery concurrency check (one poll, one row per key)

    @Container
    @SuppressWarnings("resource")
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    @BeforeEach
    void seedQuotes() throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS quotes");
            statement.execute("CREATE TABLE quotes (symbol VARCHAR PRIMARY KEY, last NUMERIC, qty BIGINT)");
            final StringBuilder insert = new StringBuilder("INSERT INTO quotes (symbol, last, qty) VALUES ");
            for (int i = 0; i < SEED_ROWS; i++) {
                if (i > 0) {
                    insert.append(',');
                }
                insert.append("('ROW").append(i).append("', ").append(i * 1.5).append(", ").append(i).append(')');
            }
            statement.execute(insert.toString());
        }
    }

    @Override
    protected DataSourcePlugin createPlugin() {
        return new SqlPlugin();
    }

    @Override
    protected Map<String, String> config() {
        return Map.of(
                "jdbcUrl", POSTGRES.getJdbcUrl(),
                "username", POSTGRES.getUsername(),
                "password", POSTGRES.getPassword(),
                "pollIntervalMs", "100",
                "query.byMinQty", "SELECT symbol, last FROM quotes WHERE qty >= :minQty ORDER BY symbol",
                "command.bumpQty", "UPDATE quotes SET qty = qty + :delta WHERE symbol = :symbol");
    }

    @Override
    protected TableSpec table() {
        return new TableSpec("quotes", List.of("symbol"), TableSchema.of(
                TableSchema.column("symbol", FieldType.STRING),
                TableSchema.column("last", FieldType.DECIMAL),
                TableSchema.column("qty", FieldType.INT64)),
                Map.of("query", "SELECT symbol, last, qty FROM quotes"));
    }

    @Override
    protected boolean providesSnapshot() {
        return true;
    }

    @Override
    protected QuerySpec querySpec() {
        return new QuerySpec("byMinQty", FieldMap.builder().int64("minQty", 0).build(), 2);
    }

    @Override
    protected CommandRequest commandRequest() {
        return new CommandRequest("bumpQty", UUID.randomUUID(),
                FieldMap.builder().int64("delta", 1).string("symbol", "ROW0").build(),
                Map.of(), Duration.ofSeconds(5));
    }
}
