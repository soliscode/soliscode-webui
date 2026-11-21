/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository.sql;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;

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
     *
     * @param jdbcUrl the JDBC URL of the database, e.g. {@code jdbc:h2:mem:...} or {@code jdbc:postgresql://...}
     * @param username the database user, or null to leave it unset
     * @param password the database password, or null to leave it unset
     * @param poolName the HikariCP pool name, which identifies the pool in its threads' names and its logs
     * @return a started {@link HikariDataSource}; the caller owns it and closes it on shutdown
     */
    public static DataSource hikari(
            final String jdbcUrl, final @Nullable String username, final @Nullable String password,
            final String poolName) {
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
