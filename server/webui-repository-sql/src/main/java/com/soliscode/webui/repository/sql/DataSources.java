package com.soliscode.webui.repository.sql;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * HikariCP {@link DataSource} factory for the repository layer (repository-and-audit.md). One pool per
 * service; all repository calls run on virtual threads (request-shaped work, doc 06), so the pool is
 * sized for concurrency, not threads. Standard-SQL JDBC only — the same factory backs H2 (dev/CI) and
 * PostgreSQL (prod + the dual-run portability gate).
 */
public final class DataSources {

    private DataSources() {
    }

    /**
     * Build a pooled DataSource. {@code username}/{@code password} may be null (e.g. embedded H2).
     */
    public static DataSource hikari(
            final String jdbcUrl, final String username, final String password, final String poolName) {
        final HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        if (username != null) {
            config.setUsername(username);
        }
        if (password != null) {
            config.setPassword(password);
        }
        config.setPoolName(poolName);
        return new HikariDataSource(config);
    }
}
