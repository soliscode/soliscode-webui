/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import com.soliscode.webui.command.CommandAudit;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.protocol.generated.v1.MsgType;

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

    @LocalServerPort
    private int port;

    @Test
    void auditTableIsMigratedAndCommandSubmissionIsDurable() {
        final CommandAudit.Disposition disposition = gateway.captureSubmission(
                new CommandAudit.Submission(
                        "s-wire", "", "u-wire", "app", "order.submit", UUID.randomUUID(), FieldMap.empty(), ""));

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

    /**
     * #84 end to end: a REAL authenticated handshake writes a durable {@code session.start}, and a BYE
     * writes {@code session.end} carrying its reason — with no client telemetry involved at all.
     *
     * <p>This is the point of moving session lifecycle server-side. The events used to be client-reported
     * over the async ACTION_LOG lane: {@code auth.login} was recorded before any session existed (so it
     * had no subject to attribute it to) and {@code auth.logout} was buffered and then discarded when the
     * socket closed — the two events most central to a session audit trail, lost on the normal path.
     */
    @Test
    void aRealSessionWritesDurableStartAndEndAuditRows() throws Exception {
        final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        final int startsBefore = count(jdbc, "session.start");
        final int endsBefore = count(jdbc, "session.end");

        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertTrue(client.await(MsgType.MSG_TYPE_WELCOME, 5_000) != null, "no WELCOME");
            // The start row is written synchronously during the handshake, so it is already durable.
            assertEquals(startsBefore + 1, count(jdbc, "session.start"),
                    "the authenticated handshake must produce a durable session.start");
            client.bye("logout");
        } finally {
            client.close();
        }

        // The end row is written when endIfCurrent() wins on the BYE — poll briefly for the socket teardown.
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (count(jdbc, "session.end") == endsBefore && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(endsBefore + 1, count(jdbc, "session.end"),
                "a graceful BYE must produce a durable session.end");
        assertTrue(jdbc.queryForObject(
                        "SELECT detail_json FROM audit_event WHERE action = 'session.end' "
                                + "ORDER BY server_ts DESC LIMIT 1", String.class)
                .contains("logout"), "the BYE reason is carried into the audit detail");
    }

    /** A BYE that gives no reason is audited with the default one, {@code bye}: the row never says nothing. */
    @Test
    void aByeWithNoReasonIsAuditedAsBye() throws Exception {
        final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        final int byesBefore = byeEnds(jdbc);
        final ResumeTestClient client = ResumeTestClient.connect(port);
        try {
            client.hello(null);
            assertTrue(client.await(MsgType.MSG_TYPE_WELCOME, 5_000) != null, "no WELCOME");
            client.bye("");
        } finally {
            client.close();
        }
        // Counted by content, not read back as "the latest row": two rows can share a server_ts.
        final long deadline = System.nanoTime() + 5_000_000_000L;
        while (byeEnds(jdbc) == byesBefore && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(byesBefore + 1, byeEnds(jdbc), "the BYE's session.end carries the default reason");
    }

    private static int byeEnds(final JdbcTemplate jdbc) {
        final Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM audit_event WHERE action = 'session.end'"
                + " AND detail_json = '{\"reason\":\"bye\"}'", Integer.class);
        return n == null ? 0 : n;
    }

    private static int count(final JdbcTemplate jdbc, final String action) {
        final Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event WHERE action = ?", Integer.class, action);
        return n == null ? 0 : n;
    }
}
