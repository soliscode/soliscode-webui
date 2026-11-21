/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository.sql;

import javax.sql.DataSource;

/**
 * The settings-repository portability contract on H2 (in-memory) — the fast dev/CI half of the dual-run
 * gate. One stable in-memory database (kept alive by {@code DB_CLOSE_DELAY=-1}); each test resets the
 * table in {@link AbstractSettingsRepositoryContract#setUp()}.
 */
final class SqlSettingsRepositoryH2Test extends AbstractSettingsRepositoryContract {

    private static final DataSource DS =
            DataSources.hikari("jdbc:h2:mem:setting-repo;DB_CLOSE_DELAY=-1", "sa", "", "setting-h2");

    @Override
    protected DataSource dataSource() {
        return DS;
    }
}
