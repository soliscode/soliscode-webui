/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository.sql;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.function.LongSupplier;

import javax.sql.DataSource;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import com.soliscode.webui.repository.ThemeDoc;
import com.soliscode.webui.repository.ThemeRepository;

/**
 * Standard-SQL {@link ThemeRepository} over the shared substrate ({@link DataSources} +
 * {@link FlywayMigrations}). A plain library class — constructor-injected {@link DataSource}, NO Spring
 * Boot / no Spring stereotype annotations (doc 12 module rule); the {@code @Configuration} that
 * constructs it lives in the {@code *-app} assembly.
 *
 * <p>Owner + app tenancy is enforced structurally: every statement filters by {@code user_id} and
 * {@code app_id}, so cross-user and cross-app access are impossible regardless of a guessed theme id
 * (doc 09). Standard SQL only — no {@code MERGE} or vendor upsert: {@link #put} is update-first, then
 * insert-on-absent with an optimistic retry if a concurrent insert wins the race (portable across H2
 * and PostgreSQL, the dual-run gate). Saves are last-writer-wins with a monotonic {@code revision}.
 */
public final class SqlThemeRepository implements ThemeRepository {

    /** Per-(user, app) theme cap — bounds storage abuse; a new theme past the cap is rejected. */
    private static final int MAX_THEMES_PER_TENANT = 50;
    /** Max theme id length (bytes, UTF-8); matches the {@code user_theme.id VARCHAR(64)} column. */
    private static final int MAX_ID_BYTES = 64;
    /** Max theme name length (bytes, UTF-8). */
    private static final int MAX_NAME_BYTES = 256;
    /** Max serialized theme-document length (bytes, UTF-8); the column is sized to match. */
    private static final int MAX_DOCUMENT_BYTES = 64 * 1024;

    private static final RowMapper<ThemeDoc> ROW_MAPPER = (rs, rowNum) ->
            new ThemeDoc(
                    rs.getString("id"),
                    rs.getString("name"),
                    rs.getString("document_json"),
                    rs.getLong("revision"),
                    rs.getLong("modified_ms"));

    private final JdbcTemplate jdbc;
    private final LongSupplier nowMs;

    /**
     * Uses the wall clock for {@code modified_ms}.
     *
     * @param dataSource the database holding the {@code user_theme} table
     */
    public SqlThemeRepository(final DataSource dataSource) {
        this(dataSource, System::currentTimeMillis);
    }

    /**
     * Clock injectable for deterministic tests.
     *
     * @param dataSource the database holding the {@code user_theme} table
     * @param clock the source of {@code modified_ms}, in epoch milliseconds, read on each write
     */
    public SqlThemeRepository(final DataSource dataSource, final LongSupplier clock) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.nowMs = clock;
    }

    @Override
    public List<ThemeDoc> list(final String userId, final String appId) {
        return jdbc.query(
                "SELECT id, name, document_json, revision, modified_ms FROM user_theme "
                        + "WHERE user_id = ? AND app_id = ? ORDER BY id",
                ROW_MAPPER,
                userId,
                appId);
    }

    @Override
    public Optional<ThemeDoc> get(final String userId, final String appId, final String themeId) {
        final List<ThemeDoc> rows = jdbc.query(
                "SELECT id, name, document_json, revision, modified_ms FROM user_theme "
                        + "WHERE user_id = ? AND app_id = ? AND id = ?",
                ROW_MAPPER,
                userId,
                appId,
                themeId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public Optional<ThemeDoc> put(final String userId, final String appId, final ThemeDoc theme) {
        // Reject over-length values gracefully (empty = "not saved") rather than letting an over-size id
        // hit the VARCHAR(64) column and throw — the caller relies on the empty result, not an exception.
        if (tooLong(theme.id(), MAX_ID_BYTES)
                || tooLong(theme.name(), MAX_NAME_BYTES)
                || tooLong(theme.documentJson(), MAX_DOCUMENT_BYTES)) {
            return Optional.empty();
        }
        // Update-first: the common case (re-saving an owned theme) is one statement and bumps revision.
        final int updated = update(userId, appId, theme);
        if (updated == 0) {
            // New theme: enforce the per-tenant cap, then insert; an optimistic retry covers a lost race.
            if (count(userId, appId) >= MAX_THEMES_PER_TENANT) {
                return Optional.empty();
            }
            try {
                jdbc.update(
                        "INSERT INTO user_theme "
                                + "(id, user_id, app_id, name, document_json, revision, modified_ms) "
                                + "VALUES (?, ?, ?, ?, ?, 1, ?)",
                        theme.id(),
                        userId,
                        appId,
                        theme.name(),
                        theme.documentJson(),
                        nowMs.getAsLong());
            } catch (final DuplicateKeyException race) {
                update(userId, appId, theme);
            }
        }
        return get(userId, appId, theme.id());
    }

    @Override
    public void delete(final String userId, final String appId, final String themeId) {
        jdbc.update(
                "DELETE FROM user_theme WHERE user_id = ? AND app_id = ? AND id = ?",
                userId,
                appId,
                themeId);
    }

    @Override
    public void clearAll() {
        jdbc.update("DELETE FROM user_theme");
    }

    private int update(final String userId, final String appId, final ThemeDoc theme) {
        return jdbc.update(
                "UPDATE user_theme SET name = ?, document_json = ?, revision = revision + 1, "
                        + "modified_ms = ? WHERE user_id = ? AND app_id = ? AND id = ?",
                theme.name(),
                theme.documentJson(),
                nowMs.getAsLong(),
                userId,
                appId,
                theme.id());
    }

    private int count(final String userId, final String appId) {
        final Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_theme WHERE user_id = ? AND app_id = ?",
                Integer.class,
                userId,
                appId);
        return n == null ? 0 : n;
    }

    private static boolean tooLong(final String value, final int maxBytes) {
        return value != null && value.getBytes(StandardCharsets.UTF_8).length > maxBytes;
    }
}
