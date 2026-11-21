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
 * The notification-history portability contract on real PostgreSQL (Testcontainers) — the other half
 * of the dual-run gate: the standard-SQL statements + Flyway migration must apply identically on
 * PostgreSQL, not just H2. Notably pins the NOT-NULL empty-string principal in the primary key (SQL
 * NULLs are distinct in unique keys, so a nullable principal would break append idempotency here).
 */
@Testcontainers
final class SqlNotificationHistoryPostgresTest extends AbstractNotificationHistoryContract {

    @Container
    @SuppressWarnings("resource") // Testcontainers manages the container lifecycle.
    private static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer("postgres:16-alpine");

    @Override
    protected DataSource dataSource() {
        return DataSources.hikari(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), "notif-pg");
    }
}
