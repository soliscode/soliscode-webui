/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.audit;

import javax.sql.DataSource;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.soliscode.webui.repository.sql.DataSources;

/**
 * The audit-sink portability contract on real PostgreSQL (Testcontainers) — the other half of the
 * dual-run gate (repository-and-audit.md): the standard-SQL statements + Flyway migration must apply
 * identically on PostgreSQL, not just H2.
 */
@Testcontainers
final class SqlAuditSinkPostgresTest extends AbstractAuditSinkContract {

    @Container
    @SuppressWarnings("resource") // Testcontainers manages the container lifecycle.
    private static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("postgres:16-alpine");

    @Override
    protected DataSource dataSource() {
        return DataSources.hikari(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), "audit-pg");
    }
}
