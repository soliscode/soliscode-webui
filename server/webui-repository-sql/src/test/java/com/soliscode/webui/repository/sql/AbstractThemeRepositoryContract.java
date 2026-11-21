/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository.sql;

import java.util.List;
import java.util.Optional;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.soliscode.webui.repository.ThemeDoc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link SqlThemeRepository} portability contract, run against BOTH H2 and PostgreSQL
 * (Testcontainers) by the two concrete subclasses — the standard-SQL dual-run gate
 * (repository-and-audit.md §Testing). A statement that works on only one backend fails the build.
 *
 * <p>Beyond round-tripping, this pins the tenancy invariants ADR-0017 makes structural: cross-USER and
 * cross-APP isolation (a theme is only ever visible within its owning {@code (userId, appId)}), the
 * last-writer-wins revision bump, and the per-tenant resource cap.
 */
abstract class AbstractThemeRepositoryContract {

    private static final String USER_A = "user-a";
    private static final String USER_B = "user-b";
    private static final String APP_X = "app-x";
    private static final String APP_Y = "app-y";

    private SqlThemeRepository repo;

    /** A stable, migrated DataSource for the backend under test. */
    protected abstract DataSource dataSource();

    @BeforeEach
    void setUp() {
        final DataSource ds = dataSource();
        FlywayMigrations.migrate(ds);
        // Per-method isolation on the shared backend DB (DELETE is portable; TRUNCATE dialects vary).
        new JdbcTemplate(ds).execute("DELETE FROM user_theme");
        repo = new SqlThemeRepository(ds, () -> 1000L);
    }

    private static ThemeDoc doc(final String id, final String name, final String json) {
        // revision/modifiedMs are server-assigned; ignored on input.
        return new ThemeDoc(id, name, json, 0L, 0L);
    }

    @Test
    void putThenGetReturnsTheStoredDocumentAtRevisionOne() {
        final Optional<ThemeDoc> stored = repo.put(USER_A, APP_X, doc("t1", "Sunset", "{\"kind\":\"color\"}"));
        assertTrue(stored.isPresent());
        assertEquals(1L, stored.get().revision());

        final Optional<ThemeDoc> got = repo.get(USER_A, APP_X, "t1");
        assertTrue(got.isPresent());
        assertEquals("Sunset", got.get().name());
        assertEquals("{\"kind\":\"color\"}", got.get().documentJson());
        assertEquals(1L, got.get().revision());
        assertEquals(1000L, got.get().modifiedMs());
    }

    @Test
    void putAgainBumpsRevisionAndOverwritesLastWriterWins() {
        repo.put(USER_A, APP_X, doc("t1", "v1", "{\"a\":1}"));
        final Optional<ThemeDoc> second = repo.put(USER_A, APP_X, doc("t1", "v2", "{\"a\":2}"));
        assertTrue(second.isPresent());
        assertEquals(2L, second.get().revision());
        assertEquals("v2", second.get().name());
        assertEquals("{\"a\":2}", second.get().documentJson());
    }

    @Test
    void listReturnsOwnerThemesForTheAppWithDocuments() {
        repo.put(USER_A, APP_X, doc("t1", "One", "{\"n\":1}"));
        repo.put(USER_A, APP_X, doc("t2", "Two", "{\"n\":2}"));

        final List<ThemeDoc> themes = repo.list(USER_A, APP_X);
        assertEquals(2, themes.size());
        assertEquals(List.of("t1", "t2"), themes.stream().map(ThemeDoc::id).toList());
        // list() carries the full document (unlike workspaces) — the client needs complete definitions.
        assertEquals("{\"n\":1}", themes.get(0).documentJson());
    }

    @Test
    void crossUserIsolationDeniesAnotherUsersTheme() {
        repo.put(USER_A, APP_X, doc("t1", "A's theme", "{}"));
        assertTrue(repo.get(USER_B, APP_X, "t1").isEmpty());
        assertTrue(repo.list(USER_B, APP_X).isEmpty());
    }

    @Test
    void crossAppIsolationDeniesTheSameUsersThemeInAnotherApp() {
        repo.put(USER_A, APP_X, doc("t1", "X's theme", "{}"));
        assertTrue(repo.get(USER_A, APP_Y, "t1").isEmpty());
        assertTrue(repo.list(USER_A, APP_Y).isEmpty());
    }

    @Test
    void deleteIsScopedAndIdempotent() {
        repo.put(USER_A, APP_X, doc("t1", "tmp", "{}"));
        // A delete in another tenancy must not touch it.
        repo.delete(USER_B, APP_X, "t1");
        repo.delete(USER_A, APP_Y, "t1");
        assertTrue(repo.get(USER_A, APP_X, "t1").isPresent());

        repo.delete(USER_A, APP_X, "t1");
        assertTrue(repo.get(USER_A, APP_X, "t1").isEmpty());
        repo.delete(USER_A, APP_X, "t1"); // idempotent — no error on a second delete
    }

    @Test
    void rejectsANewThemePastThePerTenantCapButStillAllowsUpdates() {
        for (int i = 0; i < 50; i++) {
            assertTrue(repo.put(USER_A, APP_X, doc("t" + i, "n" + i, "{}")).isPresent());
        }
        // The 51st distinct theme is rejected (cap), with no partial write.
        assertTrue(repo.put(USER_A, APP_X, doc("over", "too many", "{}")).isEmpty());
        assertTrue(repo.get(USER_A, APP_X, "over").isEmpty());
        assertEquals(50, repo.list(USER_A, APP_X).size());

        // Updating an EXISTING theme at the cap still works (it is not a new row).
        assertTrue(repo.put(USER_A, APP_X, doc("t0", "renamed", "{}")).isPresent());
        // The cap is per-tenant: a different app has its own budget.
        assertTrue(repo.put(USER_A, APP_Y, doc("fresh", "ok", "{}")).isPresent());
    }

    @Test
    void rejectsAnOversizeDocument() {
        final String huge = "x".repeat(64 * 1024 + 1);
        assertTrue(repo.put(USER_A, APP_X, doc("big", "big", huge)).isEmpty());
        assertFalse(repo.get(USER_A, APP_X, "big").isPresent());
    }

    @Test
    void rejectsAnOversizeIdGracefullyRatherThanThrowing() {
        // The id column is VARCHAR(64); an over-length id must be rejected (empty), never reach the DB.
        final String longId = "i".repeat(65);
        assertTrue(repo.put(USER_A, APP_X, doc(longId, "n", "{}")).isEmpty());
        assertTrue(repo.list(USER_A, APP_X).isEmpty());
    }

    @Test
    void clearAllWipesEveryTenancy() {
        // The dev/test reset seam (#105): clearAll is a FULL wipe — every user, every app — unlike
        // delete, which stays inside one tenancy.
        assertTrue(repo.put(USER_A, APP_X, doc("t1", "a-x", "{}")).isPresent());
        assertTrue(repo.put(USER_A, APP_Y, doc("t2", "a-y", "{}")).isPresent());
        assertTrue(repo.put(USER_B, APP_X, doc("t3", "b-x", "{}")).isPresent());

        repo.clearAll();

        assertTrue(repo.list(USER_A, APP_X).isEmpty());
        assertTrue(repo.list(USER_A, APP_Y).isEmpty());
        assertTrue(repo.list(USER_B, APP_X).isEmpty());
        // Idempotent on an already-empty store, and the store remains writable afterwards.
        repo.clearAll();
        assertTrue(repo.put(USER_A, APP_X, doc("t1", "again", "{}")).isPresent());
    }
}
