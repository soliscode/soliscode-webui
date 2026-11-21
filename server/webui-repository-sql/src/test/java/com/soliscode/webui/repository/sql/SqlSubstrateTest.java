/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository.sql;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SqlSubstrateTest {

    @Test
    void hikariPoolPlusFlywayAppliesClasspathMigrations() {
        final DataSource ds =
                DataSources.hikari("jdbc:h2:mem:substrate;DB_CLOSE_DELAY=-1", "sa", "", "substrate-test");
        FlywayMigrations.migrate(ds);

        // The test migration (db/migration/V1__substrate_probe.sql) created the probe table.
        final JdbcTemplate jdbc = new JdbcTemplate(ds);
        final Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM substrate_probe", Integer.class);
        assertEquals(0, rows);

        // Re-running is a no-op (migrations are idempotent / version-tracked), not an error.
        FlywayMigrations.migrate(ds);
    }
}
