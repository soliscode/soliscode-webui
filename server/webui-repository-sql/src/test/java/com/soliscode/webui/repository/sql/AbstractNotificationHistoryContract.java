/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.repository.sql;

import java.util.List;
import java.util.Set;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.soliscode.webui.repository.NotificationRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link SqlNotificationHistoryRepository} portability contract, run against BOTH H2 and PostgreSQL
 * (Testcontainers) by the two concrete subclasses — the standard-SQL dual-run gate
 * (repository-and-audit.md §Testing). Pins the #51 recovery invariants: append idempotency under
 * at-least-once redelivery (the (id, principal) primary key), audience-row fan-in on the read side
 * (ALL ∪ role ∪ user rows, collapsed by id), newest-first ordering with the limit, the per-principal
 * count trim on the append path, and the age sweep.
 */
abstract class AbstractNotificationHistoryContract {

    private static final String APP = "app-1";

    private SqlNotificationHistoryRepository repo;

    /** A stable, migrated DataSource for the backend under test. */
    protected abstract DataSource dataSource();

    @BeforeEach
    void setUp() {
        final DataSource ds = dataSource();
        FlywayMigrations.migrate(ds);
        // Per-method isolation on the shared backend DB (DELETE is portable; TRUNCATE dialects vary).
        new JdbcTemplate(ds).execute("DELETE FROM notification_history");
        repo = new SqlNotificationHistoryRepository(ds, 5);
    }

    @Test
    void appendIsIdempotentPerPrincipal() {
        repo.append(all("n-1", 100));
        repo.append(all("n-1", 100)); // at-least-once redelivery: same (id, principal)
        final List<NotificationRecord> read = repo.recentFor("u-1", Set.of(), APP, 10);
        assertEquals(1, read.size());
    }

    @Test
    void readsFanInAllRoleAndUserRowsCollapsedById() {
        repo.append(all("n-all", 100));
        repo.append(role("n-role", "trader", 200));
        repo.append(role("n-role", "ops", 200)); // same event, second role row
        repo.append(user("n-user", "u-1", 300));
        repo.append(user("n-other", "u-2", 400)); // another user's row: invisible
        repo.append(role("n-hidden", "admin", 500)); // role the caller lacks: invisible

        final List<NotificationRecord> read = repo.recentFor("u-1", Set.of("trader", "ops"), APP, 10);
        assertEquals(List.of("n-user", "n-role", "n-all"), read.stream().map(NotificationRecord::id).toList());
    }

    @Test
    void readsAreAppScoped() {
        repo.append(all("n-a", 100));
        repo.append(new NotificationRecord("n-b", "", "", "app-2", "{}", 200));
        final List<NotificationRecord> read = repo.recentFor("u-1", Set.of(), APP, 10);
        assertEquals(List.of("n-a"), read.stream().map(NotificationRecord::id).toList());
    }

    @Test
    void readsAreNewestFirstAndLimited() {
        for (int i = 1; i <= 4; i++) {
            repo.append(user("n-" + i, "u-1", i * 100));
        }
        final List<NotificationRecord> read = repo.recentFor("u-1", Set.of(), APP, 2);
        assertEquals(List.of("n-4", "n-3"), read.stream().map(NotificationRecord::id).toList());
    }

    @Test
    void appendTrimsThePrincipalToItsCap() {
        for (int i = 1; i <= 8; i++) {
            repo.append(user("n-" + i, "u-1", i * 100)); // cap is 5 (constructor above)
        }
        final List<NotificationRecord> read = repo.recentFor("u-1", Set.of(), APP, 100);
        assertEquals(List.of("n-8", "n-7", "n-6", "n-5", "n-4"),
                read.stream().map(NotificationRecord::id).toList());
    }

    @Test
    void trimIsPrincipalScoped() {
        for (int i = 1; i <= 8; i++) {
            repo.append(user("nu-" + i, "u-1", i * 100));
        }
        repo.append(all("n-all", 50)); // older than every trimmed row, different principal: survives
        final List<NotificationRecord> read = repo.recentFor("u-1", Set.of(), APP, 100);
        assertTrue(read.stream().map(NotificationRecord::id).anyMatch("n-all"::equals));
    }

    @Test
    void deleteOlderThanSweepsByAge() {
        repo.append(all("n-old", 100));
        repo.append(all("n-new", 900));
        assertEquals(1, repo.deleteOlderThan(500));
        final List<NotificationRecord> read = repo.recentFor("u-1", Set.of(), APP, 10);
        assertEquals(List.of("n-new"), read.stream().map(NotificationRecord::id).toList());
    }

    @Test
    void readCarriesPayloadAppAndTimestamp() {
        repo.append(new NotificationRecord("n-1", "u-1", "", APP, "{\"title\":\"t\"}", 123));
        final NotificationRecord read = repo.recentFor("u-1", Set.of(), APP, 10).get(0);
        assertEquals("{\"title\":\"t\"}", read.eventJson());
        assertEquals(APP, read.appId());
        assertEquals(123, read.serverTsMicros());
        assertEquals("", read.userId()); // reads collapse principals: principal columns come back empty
        assertEquals("", read.role());
    }

    private static NotificationRecord all(final String id, final long ts) {
        return new NotificationRecord(id, "", "", APP, "{}", ts);
    }

    private static NotificationRecord role(final String id, final String role, final long ts) {
        return new NotificationRecord(id, "", role, APP, "{}", ts);
    }

    private static NotificationRecord user(final String id, final String userId, final long ts) {
        return new NotificationRecord(id, userId, "", APP, "{}", ts);
    }
}
