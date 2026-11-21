/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.audit;

import java.util.UUID;

import javax.sql.DataSource;

import com.soliscode.webui.repository.sql.DataSources;

/** The audit-sink portability contract on H2 (the dev/CI fast path). */
final class SqlAuditSinkH2Test extends AbstractAuditSinkContract {

    @Override
    protected DataSource dataSource() {
        return DataSources.hikari(
                "jdbc:h2:mem:audit-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "", "audit-h2");
    }
}
