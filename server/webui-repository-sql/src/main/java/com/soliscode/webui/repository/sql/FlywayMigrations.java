/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository.sql;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;

/**
 * Runs the SQL schema migrations against a {@link DataSource} (repository-and-audit.md §Flyway). Each
 * persistence module ships its own forward-only, numbered migrations under {@code db/migration} on the
 * classpath (expand/contract discipline, doc 11); this scans them all and applies the pending ones. The
 * same migration chain runs on H2 and PostgreSQL — the standard-SQL portability gate — so migrations
 * avoid vendor dialects.
 */
public final class FlywayMigrations {

    /** The classpath location every persistence module places its numbered migrations under. */
    public static final String MIGRATION_LOCATION = "classpath:db/migration";

    private FlywayMigrations() {
    }

    /**
     * Apply all pending migrations found on the classpath to {@code dataSource}.
     *
     * @param dataSource the database to migrate; its Flyway schema-history table records what was applied
     */
    public static void migrate(final DataSource dataSource) {
        Flyway.configure()
                .dataSource(dataSource)
                .locations(MIGRATION_LOCATION)
                .load()
                .migrate();
    }
}
