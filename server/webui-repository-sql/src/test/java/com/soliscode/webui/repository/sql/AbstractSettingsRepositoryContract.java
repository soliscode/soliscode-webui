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

import com.soliscode.webui.repository.SettingDoc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link SqlSettingsRepository} portability contract, run against BOTH H2 and PostgreSQL
 * (Testcontainers) by the two concrete subclasses — the standard-SQL dual-run gate
 * (repository-and-audit.md §Testing). A statement that works on only one backend fails the build.
 *
 * <p>Beyond round-tripping, this pins the tenancy invariant the settings resource makes structural:
 * cross-USER isolation (a document is only ever visible within its owning {@code userId}), the
 * last-writer-wins revision bump, and the per-user document cap. Unlike themes there is NO app dimension
 * in the key — the {@code global} scope is app-independent, and app-ness rides the scope-path {@code id}.
 */
abstract class AbstractSettingsRepositoryContract {

    private static final String USER_A = "user-a";
    private static final String USER_B = "user-b";

    private SqlSettingsRepository repo;

    /** A stable, migrated DataSource for the backend under test. */
    protected abstract DataSource dataSource();

    @BeforeEach
    void setUp() {
        final DataSource ds = dataSource();
        FlywayMigrations.migrate(ds);
        // Per-method isolation on the shared backend DB (DELETE is portable; TRUNCATE dialects vary).
        new JdbcTemplate(ds).execute("DELETE FROM user_setting");
        repo = new SqlSettingsRepository(ds, () -> 1000L);
    }

    private static SettingDoc doc(final String id, final String json) {
        // revision/modifiedMs are server-assigned; ignored on input. Settings send an empty name.
        return new SettingDoc(id, "", json, 0L, 0L);
    }

    @Test
    void putThenGetReturnsTheStoredDocumentAtRevisionOne() {
        final Optional<SettingDoc> stored = repo.put(USER_A, doc("global", "{\"theme.mode\":\"dark\"}"));
        assertTrue(stored.isPresent());
        assertEquals(1L, stored.get().revision());

        final Optional<SettingDoc> got = repo.get(USER_A, "global");
        assertTrue(got.isPresent());
        assertEquals("{\"theme.mode\":\"dark\"}", got.get().documentJson());
        assertEquals(1L, got.get().revision());
        assertEquals(1000L, got.get().modifiedMs());
    }

    @Test
    void putAgainBumpsRevisionAndOverwritesLastWriterWins() {
        repo.put(USER_A, doc("global", "{\"a\":1}"));
        final Optional<SettingDoc> second = repo.put(USER_A, doc("global", "{\"a\":2}"));
        assertTrue(second.isPresent());
        assertEquals(2L, second.get().revision());
        assertEquals("{\"a\":2}", second.get().documentJson());
    }

    @Test
    void listReturnsOwnerScopePathDocumentsWithBodies() {
        repo.put(USER_A, doc("global", "{\"n\":1}"));
        repo.put(USER_A, doc("app:market-app", "{\"n\":2}"));

        final List<SettingDoc> docs = repo.list(USER_A);
        assertEquals(2, docs.size());
        assertEquals(List.of("app:market-app", "global"), docs.stream().map(SettingDoc::id).toList());
        // list() carries the full document — the client hydrates its whole cascade from one round trip.
        assertFalse(docs.get(0).documentJson().isEmpty());
    }

    @Test
    void crossUserIsolationDeniesAnotherUsersDocument() {
        repo.put(USER_A, doc("global", "{\"secret\":true}"));
        assertTrue(repo.get(USER_B, "global").isEmpty());
        assertTrue(repo.list(USER_B).isEmpty());
    }

    @Test
    void deleteIsScopedAndIdempotent() {
        repo.put(USER_A, doc("global", "{}"));
        // A delete in another tenancy must not touch it.
        repo.delete(USER_B, "global");
        assertTrue(repo.get(USER_A, "global").isPresent());

        repo.delete(USER_A, "global");
        assertTrue(repo.get(USER_A, "global").isEmpty());
        repo.delete(USER_A, "global"); // idempotent — no error on a second delete
    }

    @Test
    void rejectsANewDocumentPastThePerUserCapButStillAllowsUpdates() {
        for (int i = 0; i < 100; i++) {
            assertTrue(repo.put(USER_A, doc("app:a" + i, "{}")).isPresent());
        }
        // The 101st distinct document is rejected (cap), with no partial write.
        assertTrue(repo.put(USER_A, doc("app:over", "{}")).isEmpty());
        assertTrue(repo.get(USER_A, "app:over").isEmpty());
        assertEquals(100, repo.list(USER_A).size());

        // Updating an EXISTING document at the cap still works (it is not a new row).
        assertTrue(repo.put(USER_A, doc("app:a0", "{\"x\":1}")).isPresent());
    }

    @Test
    void rejectsAnOversizeDocument() {
        final String huge = "x".repeat(64 * 1024 + 1);
        assertTrue(repo.put(USER_A, doc("global", huge)).isEmpty());
        assertFalse(repo.get(USER_A, "global").isPresent());
    }

    @Test
    void rejectsAnOversizeIdGracefullyRatherThanThrowing() {
        // The id column is VARCHAR(191); an over-length id must be rejected (empty), never reach the DB.
        final String longId = "i".repeat(192);
        assertTrue(repo.put(USER_A, doc(longId, "{}")).isEmpty());
        assertTrue(repo.list(USER_A).isEmpty());
    }

    @Test
    void clearAllWipesEveryTenancy() {
        // The dev/test reset seam (#105): clearAll is a FULL wipe — every user — unlike delete,
        // which stays inside one tenancy.
        assertTrue(repo.put(USER_A, doc("global", "{\"a\":1}")).isPresent());
        assertTrue(repo.put(USER_B, doc("global", "{\"b\":2}")).isPresent());

        repo.clearAll();

        assertTrue(repo.list(USER_A).isEmpty());
        assertTrue(repo.list(USER_B).isEmpty());
        // Idempotent on an already-empty store, and the store remains writable afterwards.
        repo.clearAll();
        assertTrue(repo.put(USER_A, doc("global", "{\"a\":3}")).isPresent());
    }
}
