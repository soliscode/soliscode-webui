/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository.sql;

import javax.sql.DataSource;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The settings-repository portability contract on real PostgreSQL (Testcontainers) — the other half of
 * the dual-run gate (repository-and-audit.md): the standard-SQL statements + the V3 migration must apply
 * identically on PostgreSQL, not just H2.
 */
@Testcontainers
final class SqlSettingsRepositoryPostgresTest extends AbstractSettingsRepositoryContract {

    @Container
    @SuppressWarnings("resource") // Testcontainers manages the container lifecycle.
    private static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("postgres:16-alpine");

    @Override
    protected DataSource dataSource() {
        return DataSources.hikari(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), "setting-pg");
    }
}
