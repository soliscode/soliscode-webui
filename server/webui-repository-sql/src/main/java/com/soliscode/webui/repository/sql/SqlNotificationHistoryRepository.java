/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository.sql;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import javax.sql.DataSource;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import com.soliscode.webui.repository.NotificationHistoryRepository;
import com.soliscode.webui.repository.NotificationRecord;

/**
 * Standard-SQL {@link NotificationHistoryRepository} over the shared substrate ({@link DataSources} +
 * {@link FlywayMigrations}). A plain library class — constructor-injected {@link DataSource}, no Spring
 * stereotypes (doc 12 module rule); the {@code @Configuration} that constructs it lives in the
 * {@code *-app} assembly. Standard SQL only — every statement runs identically on H2 and PostgreSQL
 * (the dual-run contract-test gate).
 *
 * <p>{@link #append} is idempotent via the {@code (id, user_id, role)} primary key (an at-least-once
 * bus redelivery hits {@link DuplicateKeyException} and is a no-op) and trims the principal's rows to
 * {@code perPrincipalCap} on the same call — retention rides the write path, so the table is bounded
 * without a scheduler in the loop (the age sweep, {@link #deleteOlderThan}, is the caller's job).
 */
public final class SqlNotificationHistoryRepository implements NotificationHistoryRepository {

    /** Default per-principal row cap (notification-service.md retention: 200 per principal). */
    public static final int DEFAULT_PER_PRINCIPAL_CAP = 200;

    private static final String INSERT =
            "INSERT INTO notification_history (id, user_id, role, app_id, event_json, server_ts) "
                    + "VALUES (?, ?, ?, ?, ?, ?)";

    /**
     * Count trim, principal-scoped: within one (user_id, role) the {@code id} is unique (PK), so
     * NOT IN over the principal's newest {@code cap} ids deletes exactly the overflow. Subquery on the
     * delete target is portable here (both H2 and PostgreSQL materialize it).
     */
    private static final String TRIM =
            "DELETE FROM notification_history WHERE user_id = ? AND role = ? AND id NOT IN "
                    + "(SELECT id FROM notification_history WHERE user_id = ? AND role = ? "
                    + "ORDER BY server_ts DESC, id DESC FETCH FIRST ? ROWS ONLY)";

    private static final RowMapper<NotificationRecord> READ_MAPPER = (rs, rowNum) ->
            new NotificationRecord(
                    rs.getString("id"),
                    "",
                    "",
                    rs.getString("app_id"),
                    rs.getString("event_json"),
                    rs.getLong("server_ts"));

    private final JdbcTemplate jdbc;
    private final int perPrincipalCap;

    /**
     * Creates a repository that keeps the newest {@link #DEFAULT_PER_PRINCIPAL_CAP} rows per principal.
     *
     * @param dataSource the database holding the {@code notification_history} table
     */
    public SqlNotificationHistoryRepository(final DataSource dataSource) {
        this(dataSource, DEFAULT_PER_PRINCIPAL_CAP);
    }

    /**
     * Creates a repository with a given per-principal row cap.
     *
     * @param dataSource the database holding the {@code notification_history} table
     * @param cap how many of a principal's newest rows each {@link #append} keeps; older ones are deleted
     */
    public SqlNotificationHistoryRepository(final DataSource dataSource, final int cap) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.perPrincipalCap = cap;
    }

    @Override
    public void append(final NotificationRecord record) {
        try {
            jdbc.update(INSERT, record.id(), record.userId(), record.role(), record.appId(),
                    record.eventJson(), record.serverTsMicros());
        } catch (final DuplicateKeyException redelivered) {
            return; // At-least-once redelivery of the same (id, principal): already stored, nothing to trim.
        }
        jdbc.update(TRIM, record.userId(), record.role(), record.userId(), record.role(), perPrincipalCap);
    }

    @Override
    public List<NotificationRecord> recentFor(final String userId, final Set<String> roles,
            final String appId, final int limit) {
        // DISTINCT collapses one event's N principal rows: they share (id, app_id, event_json, server_ts).
        final StringBuilder sql = new StringBuilder(
                "SELECT DISTINCT id, app_id, event_json, server_ts FROM notification_history "
                        + "WHERE app_id = ? AND ((user_id = '' AND role = '') OR user_id = ?");
        final List<Object> args = new ArrayList<>();
        args.add(appId);
        args.add(userId);
        if (!roles.isEmpty()) {
            sql.append(" OR role IN (").append("?, ".repeat(roles.size() - 1)).append("?)");
            args.addAll(roles);
        }
        sql.append(") ORDER BY server_ts DESC, id DESC FETCH FIRST ? ROWS ONLY");
        args.add(limit);
        return jdbc.query(sql.toString(), READ_MAPPER, args.toArray());
    }

    @Override
    public int deleteOlderThan(final long cutoffMicros) {
        return jdbc.update("DELETE FROM notification_history WHERE server_ts < ?", cutoffMicros);
    }
}
