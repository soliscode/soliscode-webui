/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import com.soliscode.webui.audit.SqlAuditSink;
import com.soliscode.webui.command.CommandAudit;
import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.observability.Metrics;
import com.soliscode.webui.protocol.generated.v1.ActionEvent;
import com.soliscode.webui.protocol.generated.v1.ClientMetricSample;
import com.soliscode.webui.repository.AuditEvent;
import com.soliscode.webui.repository.AuditSink;
import com.soliscode.webui.repository.sql.DataSources;
import com.soliscode.webui.repository.sql.FlywayMigrations;

import ch.qos.logback.classic.Level;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditGatewayTest {

    private DataSource dataSource;
    private JdbcTemplate jdbc;
    private SimpleMeterRegistry registry;
    private AuditGateway gateway;

    @BeforeEach
    void setUp() {
        dataSource =
                DataSources.hikari("jdbc:h2:mem:gw-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "", "gw");
        FlywayMigrations.migrate(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        registry = new SimpleMeterRegistry();
        gateway = new AuditGateway(new SqlAuditSink(dataSource), registry);
    }

    private CommandAudit.Submission submission() {
        return new CommandAudit.Submission(
                "s-1", "203.0.113.9", "u-1", "app", "order.submit", UUID.randomUUID(),
                FieldMap.builder().string("symbol", "AAPL").build(), "grp-77");
    }

    @Test
    void commandSubmissionIsDurableAndAuditedWithRedactedParams() {
        assertEquals(CommandAudit.Disposition.DURABLE, gateway.captureSubmission(submission()));

        assertEquals(
                1,
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_event WHERE action = 'command.submit'", Integer.class));
        final String detail =
                jdbc.queryForObject(
                        "SELECT detail_json FROM audit_event WHERE action = 'command.submit'", String.class);
        assertTrue(detail.contains("order.submit"), "detail carries the command id");
        assertTrue(detail.contains("AAPL"), "detail carries the (redacted) params");
        assertTrue(detail.contains("grp-77"), "detail carries the bulk group id (#67)");
    }

    @Test
    void anUngroupedCommandSubmissionOmitsTheGroupIdFromTheAuditDetail() {
        // A blank group id (an ordinary single command) is not written into the detail JSON (#67).
        gateway.captureSubmission(new CommandAudit.Submission(
                "s-2", "203.0.113.9", "u-2", "app", "order.submit", UUID.randomUUID(), FieldMap.empty(), ""));
        final String detail = jdbc.queryForObject(
                "SELECT detail_json FROM audit_event WHERE action = 'command.submit'", String.class);
        assertFalse(detail.contains("groupId"), "an ungrouped submission has no groupId key");
    }

    @Test
    void aForcedSubscriptionDropIsDurablyAuditedAsSubscriptionRevoked() {
        // #101: a role downgrade that revokes an active subscription writes a durable authorization-denial
        // event (doc 09) carrying the sub, the table, and the post-change roles — not only an app log.
        gateway.recordSubscriptionRevoked("s-9", "203.0.113.9", "u-9", "app", 7, "prices",
                java.util.Set.of("viewer"));
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event WHERE action = 'subscription.revoked'", Integer.class));
        final String detail = jdbc.queryForObject(
                "SELECT detail_json FROM audit_event WHERE action = 'subscription.revoked'", String.class);
        assertTrue(detail.contains("\"subId\":7"), "detail carries the sub id");
        assertTrue(detail.contains("prices"), "detail carries the revoked table");
        assertTrue(detail.contains("viewer"), "detail carries the post-change roles");
    }

    @Test
    void aSubscriptionRevocationWithEscapeHeavyRolesStaysWithinTheAuditColumn() {
        // #101: worst-case JSON escaping (control chars expand ~6x under Jackson) must not overflow
        // detail_json (VARCHAR(8192)) and lose the durable event — the gateway falls back to a bounded
        // summary. A successful SYNC write (COUNT=1 via jdbc) proves the detail fit (an overflow would throw
        // on writeSync and degrade to async instead).
        final java.util.Set<String> roles = new java.util.HashSet<>();
        // Control chars (built programmatically, not as source bytes) escape to 6 chars each.
        final String ctrl = "" + (char) 0 + (char) 1 + (char) 2 + (char) 3;
        for (int i = 0; i < 500; i++) {
            roles.add("r" + i + ctrl.repeat(30));
        }
        gateway.recordSubscriptionRevoked("s-x", "203.0.113.9", "u-x", "app", 3, "prices", roles);
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event WHERE action = 'subscription.revoked'", Integer.class));
        final String detail = jdbc.queryForObject(
                "SELECT detail_json FROM audit_event WHERE action = 'subscription.revoked'", String.class);
        assertTrue(detail.length() <= 8192, "detail stays within the column width; was " + detail.length());
        assertTrue(detail.contains("prices"), "the bounded fallback still records the revoked table");
    }

    @Test
    void commandSubmissionDegradesToAsyncWhenSyncFails() {
        // Sync write throws, async accepts → DEGRADED (event still audited, alarm raised).
        final AuditSink syncFails = new AuditSink() {
            @Override
            public void write(final List<AuditEvent> batch) {
                // accepted
            }

            @Override
            public void writeSync(final AuditEvent event) {
                throw new IllegalStateException("sync down");
            }
        };
        final AuditGateway degrading = new AuditGateway(syncFails, registry);
        assertEquals(CommandAudit.Disposition.DEGRADED, degrading.captureSubmission(submission()));
        assertEquals(
                1.0,
                registry.counter(
                                Metrics.AUDIT_COMMAND_FALLBACK,
                                Metrics.TAG_DISPOSITION,
                                Metrics.DISPOSITION_DEGRADED)
                        .count());
    }

    @Test
    void commandSubmissionIsDroppedWhenBothPathsFail() {
        final AuditSink allFail = new AuditSink() {
            @Override
            public void write(final List<AuditEvent> batch) {
                throw new IllegalStateException("async down");
            }

            @Override
            public void writeSync(final AuditEvent event) {
                throw new IllegalStateException("sync down");
            }
        };
        final AuditGateway dropping = new AuditGateway(allFail, registry);
        assertEquals(CommandAudit.Disposition.DROPPED, dropping.captureSubmission(submission()));
    }

    @Test
    void recordsCommandOutcome() {
        gateway.recordOutcome(new CommandAudit.Outcome(UUID.randomUUID(), "result"));
        assertEquals(
                1,
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_event WHERE action = 'command.outcome'", Integer.class));
    }

    @Test
    void recordsActionsEnrichedWithIdentityAndFoldsWindowPanelIntoDetail() {
        final ActionEvent open = ActionEvent.newBuilder()
                .setTsMicros(100)
                .setWindowId("w-1")
                .setPanelId("panel.prices")
                .setAction("panel.open")
                .setDetail("{\"via\":\"menu\"}")
                .build();
        gateway.recordActions("session-9", "203.0.113.9", "user-9", "market", List.of(open));

        assertEquals(
                1,
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_event WHERE action = 'panel.open' "
                                + "AND user_id = 'user-9' AND session_id = 'session-9'",
                        Integer.class));
        final String detail =
                jdbc.queryForObject(
                        "SELECT detail_json FROM audit_event WHERE action = 'panel.open'", String.class);
        assertTrue(detail.contains("panel.prices"), "panelId folded into detail");
        assertTrue(detail.contains("w-1"), "windowId folded into detail");
        assertTrue(detail.contains("menu"), "client detail preserved");
    }

    @Test
    void recordsCatalogClientMetricsByKindAndDropsUnknownNames() {
        gateway.recordClientMetrics(List.of(
                // a TIMER (ms), a COUNTER (value-incremented), and an off-catalog name (dropped + counted)
                ClientMetricSample.newBuilder().setName("client.freshness").setValue(42.5).setTsMicros(1).build(),
                ClientMetricSample.newBuilder().setName("client.long_frames").setValue(3).setTsMicros(2).build(),
                ClientMetricSample.newBuilder().setName("client.bogus.injected").setValue(9).setTsMicros(3)
                        // a client-supplied tag must NOT create a meter series (cardinality bound)
                        .putTags("uuid", "per-request-id").build()));

        assertEquals(
                1,
                registry.timer("client.freshness", Metrics.TAG_ORIGIN, Metrics.ORIGIN_CLIENT).count());
        assertEquals(
                3.0,
                registry.counter("client.long_frames", Metrics.TAG_ORIGIN, Metrics.ORIGIN_CLIENT).count());
        assertEquals(
                1.0,
                registry.counter(
                                Metrics.CLIENT_METRICS_DROPPED,
                                Metrics.TAG_REASON,
                                Metrics.REASON_UNKNOWN_NAME)
                        .count());
    }

    @Test
    void recordsLinkSourcesWithNoClientSuppliedDimension() {
        // ADR-0031 retired `client.link.members{channel}`: a channel is now named after a panel
        // instance, so the palette allow-list that bounded its cardinality has nothing to allow-list
        // and every sample would have bucketed to `other` — a dimension that keeps reporting while
        // having stopped dimensioning anything. Its replacement carries NO client-supplied tag, which
        // makes the cardinality-DoS defence exceptionless again.
        gateway.recordClientMetrics(List.of(
                ClientMetricSample.newBuilder().setName("client.link.sources").setValue(3)
                        .setTsMicros(1).build(),
                // A forged tag must not mint a series — with no exception left, it is simply dropped.
                ClientMetricSample.newBuilder().setName("client.link.sources").setValue(2)
                        .setTsMicros(2).putTags("channel", "red").build()));

        assertEquals(2, registry.summary("client.link.sources", Metrics.TAG_ORIGIN,
                Metrics.ORIGIN_CLIENT).count());
        assertTrue(registry.find("client.link.sources").tag("channel", "red").summaries().isEmpty(),
                "a client-supplied tag is never applied");
    }

    @Test
    void dropsTheRetiredLinkMembersMetric() {
        // The old name leaves the catalog in the same change as the client stops sending it: a name
        // that is no longer produced but still accepted is a series only a forger can write to.
        gateway.recordClientMetrics(List.of(
                ClientMetricSample.newBuilder().setName("client.link.members").setValue(3)
                        .setTsMicros(1).putTags("channel", "red").build()));

        assertTrue(registry.find("client.link.members").summaries().isEmpty());
        assertEquals(
                1.0,
                registry.counter(
                                Metrics.CLIENT_METRICS_DROPPED,
                                Metrics.TAG_REASON,
                                Metrics.REASON_UNKNOWN_NAME)
                        .count());
    }

    /**
     * ADR-0053 D5: each session-scoped write puts the address it was handed in {@code source_ip}, and the
     * rows with no one socket carry {@code ''}. One address per method, so a write that dropped or swapped
     * its argument fails here.
     */
    @Test
    void everySessionRowCarriesItsSocketsAddressAndTheOthersCarryNone() {
        gateway.recordSessionStart("s-a", "192.0.2.1", "u", "app");
        gateway.recordSessionEnd("s-a", "192.0.2.2", "u", "app", "bye");
        gateway.recordSessionResume("s-a", "192.0.2.8", "u", "app", "192.0.2.1");
        gateway.recordSubscriptionRevoked("s-a", "192.0.2.3", "u", "app", 1, "prices", java.util.Set.of());
        gateway.recordTokenRefreshRejected("s-a", "192.0.2.4", "u", "app", "expired");
        gateway.recordRefresh("s-a", "192.0.2.5", "u", "app", 1, "REFRESH_OUTCOME_APPLIED", "prices");
        gateway.recordActions("s-a", "192.0.2.6", "u", "app",
                List.of(ActionEvent.newBuilder().setAction("panel.open").setTsMicros(1).build()));
        gateway.captureSubmission(new CommandAudit.Submission("s-a", "192.0.2.7", "u", "app", "order.submit",
                UUID.randomUUID(), FieldMap.empty(), ""));
        gateway.recordOutcome(new CommandAudit.Outcome(UUID.randomUUID(), "RESULT"));
        gateway.recordAuthFailureWindow(1L, 2L, java.util.Map.of("hello", java.util.Map.of("expired", 1L)),
                new SourceSummary.Snapshot(1, false, List.of(new SourceSummary.Entry("192.0.2.9", 1, 0))));

        final java.util.Map<String, String> byAction = new java.util.TreeMap<>();
        jdbc.query("SELECT action, source_ip FROM audit_event", rs -> {
            byAction.put(rs.getString(1), rs.getString(2));
        });
        assertEquals(java.util.Map.of(
                "session.start", "192.0.2.1",
                "session.end", "192.0.2.2",
                "session.resume", "192.0.2.8",
                "subscription.revoked", "192.0.2.3",
                "auth.refresh.rejected", "192.0.2.4",
                "subscription.refresh", "192.0.2.5",
                "panel.open", "192.0.2.6",
                "command.submit", "192.0.2.7",
                "command.outcome", "",
                "auth.failure.window", ""), byAction);
    }

    // ── #84: session lifecycle is SERVER-originated and durable ──────────────────────────────────

    @Test
    void recordsSessionResumeDurablyWithTheReplacedBindingsAddress() throws Exception {
        gateway.recordSessionResume("s-1", "192.0.2.2", "u-1", "app", "192.0.2.1");

        final java.util.Map<String, Object> row = jdbc.queryForMap(
                "SELECT session_id, user_id, source_ip, severity, detail_json FROM audit_event "
                        + "WHERE action = 'session.resume'");
        assertEquals("s-1", row.get("session_id"));
        assertEquals("u-1", row.get("user_id"));
        assertEquals("192.0.2.2", row.get("source_ip"), "the new socket's address");
        assertEquals("INFO", row.get("severity"));
        assertEquals("192.0.2.1", new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree((String) row.get("detail_json")).get("previousSourceIp").asText());
    }

    @Test
    void recordsSessionStartDurablyOnTheSyncPath() {
        gateway.recordSessionStart("s-1", "203.0.113.9", "u-1", "app");

        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event WHERE action = 'session.start'", Integer.class),
                "a session start is durable before the handshake proceeds");
        assertEquals("u-1", jdbc.queryForObject(
                "SELECT user_id FROM audit_event WHERE action = 'session.start'", String.class),
                "attributed to the authenticated subject, not a client-supplied value");
    }

    @Test
    void recordsSessionEndWithItsReason() {
        gateway.recordSessionEnd("s-1", "203.0.113.9", "u-1", "app", "logout");

        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event WHERE action = 'session.end'", Integer.class));
        final String detail = jdbc.queryForObject(
                "SELECT detail_json FROM audit_event WHERE action = 'session.end'", String.class);
        assertTrue(detail != null && detail.contains("logout"), "the end reason is captured: " + detail);
    }

    /**
     * The BYE reason is client-supplied, so the detail document must survive quotes, newlines,
     * backslashes AND control characters — the ones hand-rolled escaping typically misses.
     */
    @Test
    void escapesAHostileSessionEndReason() throws Exception {
        final String hostile = "bad\"reason\nwith\\breaks\tand\u0007control\u0000chars";
        gateway.recordSessionEnd("s-1", "203.0.113.9", "u-1", "app", hostile);

        final String detail = jdbc.queryForObject(
                "SELECT detail_json FROM audit_event WHERE action = 'session.end'", String.class);
        // Must actually PARSE, not merely look brace-wrapped — and round-trip the reason intact.
        final var parsed = new com.fasterxml.jackson.databind.ObjectMapper().readTree(detail);
        assertEquals(hostile, parsed.get("reason").asText(),
                "the reason round-trips through a well-formed detail document");
    }

    /**
     * A client must not be able to forge a session-lifecycle (or any server-originated) row through
     * ACTION_LOG — otherwise moving these server-side buys nothing, because a forged row would be
     * indistinguishable from a real one. The allow-list (#85) subsumes the old denylist: a forged id isn't
     * in {@code CLIENT_ACTIONS}, so it's bucketed under {@code action.unknown}, never under its own name.
     */
    @Test
    void bucketsAForgedServerOriginatedActionIdUnderUnknownNotItsOwnName() {
        gateway.recordActions("s-1", "203.0.113.9", "u-1", "app", List.of(
                ActionEvent.newBuilder().setAction("session.start").setTsMicros(1).build(),
                ActionEvent.newBuilder().setAction("session.end").setTsMicros(2).build(),
                ActionEvent.newBuilder().setAction("panel.open").setTsMicros(3).build(),
                ActionEvent.newBuilder().setAction("session.resume").setTsMicros(4).build()));

        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event WHERE action IN ('session.start', 'session.end', "
                        + "'session.resume')",
                Integer.class), "a client may not write server-originated action ids under their own name");
        assertEquals(3, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event WHERE action = 'action.unknown'", Integer.class),
                "the three forged ids are bucketed as unknown, not dropped (visible for forensics)");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event WHERE action = 'panel.open'", Integer.class),
                "legitimate client actions in the same batch are still recorded under their own id");
    }

    @Test
    void bucketsAnUnknownClientActionUnderUnknownWithItsClaimedIdInDetail() {
        gateway.recordActions("s-1", "203.0.113.9", "u-1", "app", List.of(
                // a synthetic id that looks like a framework action but isn't in the catalog
                ActionEvent.newBuilder().setAction("panel.pwned").setTsMicros(1)
                        .setDetail("{\"x\":1}").build(),
                // a genuine framework action is recorded under its own id (allow-listed)
                ActionEvent.newBuilder().setAction("workspace.save").setTsMicros(2).build()));

        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event WHERE action = 'panel.pwned'", Integer.class),
                "a synthetic id never masquerades as a framework action");
        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event WHERE action = 'workspace.save'", Integer.class));
        final String detail = jdbc.queryForObject(
                "SELECT detail_json FROM audit_event WHERE action = 'action.unknown'", String.class);
        assertTrue(detail != null && detail.contains("panel.pwned"),
                "the claimed id is preserved in the detail for forensics: " + detail);
        assertTrue(detail.contains("\"x\":1"), "the original (redacted) detail is retained too");
    }

    /** The claimed id is the client's text: the DEBUG line carries it escaped and quoted, on one line (#267). */
    @Test
    void theBucketingLineCarriesTheClaimedIdEscaped() {
        try (CapturedLog captured = CapturedLog.of(AuditGateway.class, Level.DEBUG)) {
            gateway.recordActions("s-1", "203.0.113.9", "u-1", "app", List.of(ActionEvent.newBuilder()
                    .setAction("x\nFORGED \"q\"").setTsMicros(1).build()));
            assertEquals(List.of("DEBUG bucketed a non-catalog client ACTION_LOG id "
                    + "\"x\\u000AFORGED \\\"q\\\"\" as action.unknown"), captured.lines());
        }
    }

    @Test
    void everyFrameworkActionIdInTheSharedFixtureIsAllowListed() throws Exception {
        // Drift guard (#85): the server allow-list (CLIENT_ACTIONS) must cover every id the client records.
        // The shared metadata/vectors/audit fixture is canonical (the TS action-ids test pins the client
        // call sites to it); a framework action added to the client + fixture but NOT to CLIENT_ACTIONS
        // would silently bucket under action.unknown — this test fails first.
        final var fixture = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                java.nio.file.Files.readString(java.nio.file.Path.of(
                        "..", "..", "metadata", "vectors", "audit", "action-ids-v1.json")));
        final List<ActionEvent> events = new java.util.ArrayList<>();
        int i = 0;
        for (final var idNode : fixture.get("clientActions")) {
            events.add(ActionEvent.newBuilder().setAction(idNode.asText()).setTsMicros(++i).build());
        }
        assertTrue(!events.isEmpty(), "the fixture must list the framework action ids");
        gateway.recordActions("s", "203.0.113.9", "u", "app", events);

        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event WHERE action = 'action.unknown'", Integer.class),
                "every framework id in the fixture must be allow-listed (none buckets to unknown)");
        assertEquals(events.size(), jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_event", Integer.class),
                "each fixture id is recorded under its own id");
    }

    @Test
    void boundsAnOversizedUnknownActionDetailAsValidJsonWithoutLosingClaimedAction() throws Exception {
        // A hostile/broken client sends a detail well over the column bound. Truncating the serialized
        // string could corrupt the JSON or cut off the forensic claimedAction; the detail must instead be
        // dropped so the bucketed row stays valid + attributable (#85, Codex review).
        final String huge = "{\"blob\":\"" + "x".repeat(20_000) + "\"}";
        gateway.recordActions("s-1", "203.0.113.9", "u-1", "app", List.of(
                ActionEvent.newBuilder().setAction("evil.synthetic").setTsMicros(1)
                        .setPanelId("panel.x").setDetail(huge).build()));

        final String detail = jdbc.queryForObject(
                "SELECT detail_json FROM audit_event WHERE action = 'action.unknown'", String.class);
        assertTrue(detail != null && detail.length() <= 8192, "the stored detail is bounded to the column width");
        // Must PARSE (not a mid-JSON cut) and retain the server-added forensic fields.
        final var parsed = new com.fasterxml.jackson.databind.ObjectMapper().readTree(detail);
        assertEquals("evil.synthetic", parsed.get("claimedAction").asText(),
                "the claimed id survives even when the oversized client detail is dropped");
        assertEquals("panel.x", parsed.get("panelId").asText(), "server-folded ids survive too");
        assertEquals("oversize", parsed.get("detailDropped").asText(),
                "the dropped client detail is marked, not silently absent");
    }

    /**
     * A lifecycle audit that degrades from the sync (durable) path to async must be VISIBLE in metrics,
     * not just a log line — these events are specified as durable before the handshake/BYE proceeds, so a
     * silent degrade is exactly the drift that should surface on a dashboard.
     */
    @Test
    void countsALifecycleAuditThatDegradesToTheAsyncPath() {
        final AuditSink failsSync = new AuditSink() {
            @Override
            public void write(final List<AuditEvent> batch) {
                // async path succeeds
            }

            @Override
            public void writeSync(final AuditEvent event) {
                throw new IllegalStateException("sync sink unavailable");
            }
        };
        final SimpleMeterRegistry reg = new SimpleMeterRegistry();
        final AuditGateway degraded = new AuditGateway(failsSync, reg);

        degraded.recordSessionStart("s-1", "203.0.113.9", "u-1", "app");

        assertEquals(1.0, reg.counter(Metrics.AUDIT_SESSION_FALLBACK, Metrics.TAG_DISPOSITION,
                        Metrics.DISPOSITION_DEGRADED).count(),
                "a degrade off the durable path must be observable, not only logged");
    }
}
