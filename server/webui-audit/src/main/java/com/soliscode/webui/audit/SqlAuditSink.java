/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.audit;

import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

import com.soliscode.webui.repository.AuditEvent;
import com.soliscode.webui.repository.AuditSink;

/**
 * The durable SQL {@link AuditSink} (repository-and-audit.md): writes audit events into the append-only
 * {@code audit_event} table. The async path ({@link #write}) is one JDBC batch of single-row inserts (one
 * statement, one {@code executeBatch}); the sync path ({@link #writeSync}) is a single prepared insert,
 * durable on return (the security-critical path, budgeted under L4). Standard SQL only — the same
 * statements run on H2 and PostgreSQL.
 *
 * <p>This is the bottom of the pipeline; the bounded buffering, overflow accounting, and metrics live in
 * {@link AsyncAuditSink}, which wraps this. Write failures surface as exceptions so the caller decides.
 */
public final class SqlAuditSink implements AuditSink {

    private static final String INSERT =
            "INSERT INTO audit_event "
                    + "(id, ts, server_ts, user_id, session_id, source_ip, app_id, action, severity, detail_json) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final JdbcTemplate jdbc;

    /**
     * Creates a sink that writes through a {@link JdbcTemplate} on the given data source.
     *
     * @param dataSource the database holding the {@code audit_event} table
     */
    public SqlAuditSink(final DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    @Override
    public void write(final List<AuditEvent> batch) {
        if (batch.isEmpty()) {
            return;
        }
        final List<Object[]> rows = new ArrayList<>(batch.size());
        for (final AuditEvent event : batch) {
            rows.add(toRow(event));
        }
        jdbc.batchUpdate(INSERT, rows);
    }

    @Override
    public void writeSync(final AuditEvent event) {
        jdbc.update(INSERT, toRow(event));
    }

    /** Map an event to the positional INSERT params; null optional fields become empty strings (NOT NULL). */
    private static Object[] toRow(final AuditEvent e) {
        return new Object[] {
            e.id().toString(),
            e.tsMicros(),
            e.serverTsMicros(),
            orEmpty(e.userId()),
            orEmpty(e.sessionId()),
            orEmpty(e.sourceIp()),
            orEmpty(e.appId()),
            e.action(),
            e.severity().name(),
            orEmpty(e.detailJson()),
        };
    }

    private static String orEmpty(final String s) {
        return s == null ? "" : s;
    }
}
