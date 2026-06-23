package com.soliscode.webui.monolith;

import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.command.CommandAudit;
import com.soliscode.webui.common.field.FieldMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Boots the REAL monolith context and proves the audit pipeline is wired end to end: Spring Boot
 * auto-configures the DataSource AND runs Flyway (so {@code audit_event} exists), and the wired
 * {@link AuditGateway} command bridge writes durably. Without the {@code spring-boot-flyway} module the
 * table is never created and {@code captureSubmission} silently DEGRADES — so the {@code DURABLE}
 * assertion here is exactly the regression guard for that wiring (the unit test uses its own migrated H2
 * and would not catch a broken boot).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("dev")
class AuditWiringIntegrationTest {

    @Autowired
    private AuditGateway gateway;

    @Autowired
    private DataSource dataSource;

    @Test
    void auditTableIsMigratedAndCommandSubmissionIsDurable() {
        final CommandAudit.Disposition disposition = gateway.captureSubmission(
                new CommandAudit.Submission(
                        "s-wire", "u-wire", "app", "order.submit", UUID.randomUUID(), FieldMap.empty()));

        // DURABLE proves the sync write reached a real, migrated audit_event table (DEGRADED would mean
        // the schema is missing — i.e. Flyway never ran).
        assertEquals(CommandAudit.Disposition.DURABLE, disposition);

        final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertTrue(
                jdbc.queryForObject(
                                "SELECT COUNT(*) FROM audit_event WHERE action = 'command.submit'",
                                Integer.class)
                        >= 1,
                "the command submission should have produced a durable audit row");
    }
}
