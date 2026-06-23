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
import com.soliscode.webui.protocol.v1.ActionEvent;
import com.soliscode.webui.protocol.v1.ClientMetricSample;
import com.soliscode.webui.repository.AuditEvent;
import com.soliscode.webui.repository.AuditSink;
import com.soliscode.webui.repository.sql.DataSources;
import com.soliscode.webui.repository.sql.FlywayMigrations;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
                "s-1", "u-1", "app", "order.submit", UUID.randomUUID(),
                FieldMap.builder().string("symbol", "AAPL").build());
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
        gateway.recordActions("session-9", "user-9", "market", List.of(open));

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
}
