/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository.sql;

import javax.sql.DataSource;

/**
 * The notification-history portability contract on H2 (in-memory) — the fast dev/CI half of the
 * dual-run gate. One stable in-memory database (kept alive by {@code DB_CLOSE_DELAY=-1}); each test
 * resets the table in {@link AbstractNotificationHistoryContract#setUp()}.
 */
final class SqlNotificationHistoryH2Test extends AbstractNotificationHistoryContract {

    private static final DataSource DS =
            DataSources.hikari("jdbc:h2:mem:notif-hist;DB_CLOSE_DELAY=-1", "sa", "", "notif-h2");

    @Override
    protected DataSource dataSource() {
        return DS;
    }
}
