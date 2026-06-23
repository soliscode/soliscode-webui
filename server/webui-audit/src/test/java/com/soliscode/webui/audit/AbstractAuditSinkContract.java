package com.soliscode.webui.audit;

import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.soliscode.webui.repository.AuditEvent;
import com.soliscode.webui.repository.AuditSeverity;
import com.soliscode.webui.repository.sql.FlywayMigrations;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The {@link SqlAuditSink} portability contract, run against BOTH H2 and PostgreSQL (Testcontainers) by
 * the two concrete subclasses — the standard-SQL dual-run gate (repository-and-audit.md §Testing). A
 * statement that works on only one backend fails the build. Columns are read by position to stay
 * independent of each backend's column-name case.
 */
abstract class AbstractAuditSinkContract {

    /** A fresh, migrated DataSource for the backend under test. */
    protected abstract DataSource dataSource();

    private static AuditEvent event(
            final UUID id, final String action, final AuditSeverity severity, final String detail) {
        return new AuditEvent(id, 100L, 200L, "user-1", "session-1", "app", action, severity, detail);
    }

    @Test
    void persistsSyncAndBatchEventsAndReadsThemBack() {
        final DataSource ds = dataSource();
        FlywayMigrations.migrate(ds);
        final SqlAuditSink sink = new SqlAuditSink(ds);
        final JdbcTemplate jdbc = new JdbcTemplate(ds);

        final UUID sync = UUID.randomUUID();
        final UUID b1 = UUID.randomUUID();
        final UUID b2 = UUID.randomUUID();

        // Sync path (security-critical, e.g. login) — durable on return.
        sink.writeSync(event(sync, "auth.login", AuditSeverity.INFO, "{\"k\":1}"));
        // Async path multi-row batch.
        sink.write(List.of(
                event(b1, "panel.open", AuditSeverity.INFO, ""),
                event(b2, "command.submit", AuditSeverity.WARNING, "{}")));

        assertEquals(
                3,
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_event WHERE id IN (?, ?, ?)",
                        Integer.class,
                        sync.toString(),
                        b1.toString(),
                        b2.toString()));
        assertEquals(
                "auth.login",
                jdbc.queryForObject(
                        "SELECT action FROM audit_event WHERE id = ?", String.class, sync.toString()));
        assertEquals(
                "{\"k\":1}",
                jdbc.queryForObject(
                        "SELECT detail_json FROM audit_event WHERE id = ?", String.class, sync.toString()));
        assertEquals(
                "WARNING",
                jdbc.queryForObject(
                        "SELECT severity FROM audit_event WHERE id = ?", String.class, b2.toString()));
        // Empty detail persisted as empty string (NOT NULL column).
        assertEquals(
                "",
                jdbc.queryForObject(
                        "SELECT detail_json FROM audit_event WHERE id = ?", String.class, b1.toString()));
    }
}
