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

import com.soliscode.webui.repository.SettingDoc;
import com.soliscode.webui.repository.SettingsRepository;

/**
 * Standard-SQL {@link SettingsRepository} over the shared substrate ({@link DataSources} +
 * {@link FlywayMigrations}). A plain library class — constructor-injected {@link DataSource}, NO Spring
 * Boot / no Spring stereotype annotations (doc 12 module rule); the {@code @Configuration} that
 * constructs it lives in the {@code *-app} assembly.
 *
 * <p>Owner tenancy is enforced structurally: every statement filters by {@code user_id}, so cross-user
 * access is impossible regardless of a guessed scope-path id (doc 09). Standard SQL only — no
 * {@code MERGE} or vendor upsert: {@link #put} is update-first, then insert-on-absent with an optimistic
 * retry if a concurrent insert wins the race (portable across H2 and PostgreSQL, the dual-run gate).
 * Saves are last-writer-wins with a monotonic {@code revision}. Mirrors {@link SqlThemeRepository} but
 * keyed by {@code (user_id, id)} only — settings' {@code global} scope is app-independent.
 */
public final class SqlSettingsRepository implements SettingsRepository {

    /** Per-user scope-path document cap — bounds storage abuse; a new doc past the cap is rejected. */
    private static final int MAX_DOCS_PER_USER = 100;
    /** Max scope-path id length (bytes, UTF-8); matches the {@code user_setting.id VARCHAR(191)} column. */
    private static final int MAX_ID_BYTES = 191;
    /** Max name length (bytes, UTF-8); settings send an empty name, but the column is sized for parity. */
    private static final int MAX_NAME_BYTES = 256;
    /** Max serialized document length (bytes, UTF-8); the column is sized to match. */
    private static final int MAX_DOCUMENT_BYTES = 64 * 1024;

    private static final RowMapper<SettingDoc> ROW_MAPPER = (rs, rowNum) ->
            new SettingDoc(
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
     * @param dataSource the database holding the {@code user_setting} table
     */
    public SqlSettingsRepository(final DataSource dataSource) {
        this(dataSource, System::currentTimeMillis);
    }

    /**
     * Clock injectable for deterministic tests.
     *
     * @param dataSource the database holding the {@code user_setting} table
     * @param clock the source of {@code modified_ms}, in epoch milliseconds, read on each write
     */
    public SqlSettingsRepository(final DataSource dataSource, final LongSupplier clock) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.nowMs = clock;
    }

    @Override
    public List<SettingDoc> list(final String userId) {
        return jdbc.query(
                "SELECT id, name, document_json, revision, modified_ms FROM user_setting "
                        + "WHERE user_id = ? ORDER BY id",
                ROW_MAPPER,
                userId);
    }

    @Override
    public Optional<SettingDoc> get(final String userId, final String id) {
        final List<SettingDoc> rows = jdbc.query(
                "SELECT id, name, document_json, revision, modified_ms FROM user_setting "
                        + "WHERE user_id = ? AND id = ?",
                ROW_MAPPER,
                userId,
                id);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public Optional<SettingDoc> put(final String userId, final SettingDoc document) {
        // Reject over-length values gracefully (empty = "not saved") rather than letting an over-size id
        // hit the VARCHAR(191) column and throw — the caller relies on the empty result, not an exception.
        if (tooLong(document.id(), MAX_ID_BYTES)
                || tooLong(document.name(), MAX_NAME_BYTES)
                || tooLong(document.documentJson(), MAX_DOCUMENT_BYTES)) {
            return Optional.empty();
        }
        // Update-first: the common case (re-saving an existing scope-path doc) is one statement.
        final int updated = update(userId, document);
        if (updated == 0) {
            // New doc: enforce the per-user cap, then insert; an optimistic retry covers a lost race.
            if (count(userId) >= MAX_DOCS_PER_USER) {
                return Optional.empty();
            }
            try {
                jdbc.update(
                        "INSERT INTO user_setting "
                                + "(id, user_id, name, document_json, revision, modified_ms) "
                                + "VALUES (?, ?, ?, ?, 1, ?)",
                        document.id(),
                        userId,
                        document.name(),
                        document.documentJson(),
                        nowMs.getAsLong());
            } catch (final DuplicateKeyException race) {
                update(userId, document);
            }
        }
        return get(userId, document.id());
    }

    @Override
    public void delete(final String userId, final String id) {
        jdbc.update("DELETE FROM user_setting WHERE user_id = ? AND id = ?", userId, id);
    }

    @Override
    public void clearAll() {
        jdbc.update("DELETE FROM user_setting");
    }

    private int update(final String userId, final SettingDoc document) {
        return jdbc.update(
                "UPDATE user_setting SET name = ?, document_json = ?, revision = revision + 1, "
                        + "modified_ms = ? WHERE user_id = ? AND id = ?",
                document.name(),
                document.documentJson(),
                nowMs.getAsLong(),
                userId,
                document.id());
    }

    private int count(final String userId) {
        final Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_setting WHERE user_id = ?", Integer.class, userId);
        return n == null ? 0 : n;
    }

    private static boolean tooLong(final String value, final int maxBytes) {
        return value != null && value.getBytes(StandardCharsets.UTF_8).length > maxBytes;
    }
}
