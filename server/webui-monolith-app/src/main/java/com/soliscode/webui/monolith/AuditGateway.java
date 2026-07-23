package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.soliscode.webui.command.CommandAudit;
import com.soliscode.webui.observability.Metrics;
import com.soliscode.webui.protocol.v1.ActionEvent;
import com.soliscode.webui.protocol.v1.ClientMetricSample;
import com.soliscode.webui.repository.AuditEvent;
import com.soliscode.webui.repository.AuditSeverity;
import com.soliscode.webui.repository.AuditSink;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The monolith's audit + client-telemetry integration point (doc 10; repository-and-audit.md). Three
 * responsibilities, all over the one {@link AuditSink}:
 *
 * <ul>
 *   <li><b>{@link CommandAudit} bridge</b> — command submissions go through the SYNC (durable) path;
 *       the disposition the router gates ACK on is preserved: {@code DURABLE} on a durable write,
 *       {@code DEGRADED} when the sync path fails but the event is accepted into the async buffer (with
 *       an alarm), {@code DROPPED} only if even that fails. The router already redacts sensitive params.
 *   <li><b>ACTION_LOG ingest</b> — client user-action batches, enriched server-side (user/session/app +
 *       server receive time) and written async; window/panel ids fold into the detail JSON.
 *   <li><b>CLIENT_METRICS ingest</b> — client telemetry samples recorded into Micrometer under their
 *       catalog names, tagged {@code origin=client}, so the client-fleet dashboard reads one source.
 * </ul>
 *
 * The SwpEndpoint (a JSR-356 endpoint, not a Spring bean) reaches it via {@link #instance()}, the same
 * static-holder pattern as the other services.
 */
@Component
public final class AuditGateway implements CommandAudit {

    /** How a client catalog metric maps to a Micrometer meter (doc 10 §Client). */
    private enum MetricKind {
        COUNTER,
        TIMER,
        SUMMARY
    }

    private static final Logger log = LoggerFactory.getLogger(AuditGateway.class);
    private static volatile AuditGateway instance;

    /** audit_event column bounds (V1__audit_event.sql) — over-length client input is truncated, not dropped. */
    private static final int MAX_ACTION = 128;
    private static final int MAX_DETAIL = 8192;
    // audit_event.app_id is VARCHAR(128) (V1__audit_event.sql). The app id is now server-derived rather
    // than taken from the client's HELLO label, so an over-length value should be impossible — but an
    // audit row must never be lost to a column-width violation, so bound it here regardless. Defence in
    // depth: this is the last point before the value reaches SQL.
    private static final int MAX_APP_ID = 128;

    /**
     * Action ids the SERVER originates. A client must never be able to write one through {@code
     * ACTION_LOG}, or a forged row would be indistinguishable from a real session-lifecycle record —
     * which is the whole point of moving these server-side (#84). Client events naming one of these are
     * dropped at ingest.
     *
     * <p>This is a targeted denylist, not the full ACTION_LOG allow-list that #85 tracks; it closes the
     * forgery hole this change would otherwise open, without waiting for the broader catalog work.
     */
    private static final Set<String> SERVER_ORIGINATED_ACTIONS = Set.of("session.start", "session.end");

    // client.link.members carries a client-supplied {channel} tag. It is recorded PER CHANNEL, but the
    // channel is allow-listed against the framework's fixed palette (any other / missing value buckets to
    // `other`) so an untrusted client can't grow the registry's label cardinality without bound — the same
    // DoS defence that drops all other client tags (#78). NB this is a per-channel DISTRIBUTION of
    // client-reported link-group sizes, NOT an authoritative "current members" gauge: membership is
    // client-side/per-window (ADR-0016), so the server has no single current count to gauge.
    private static final String METRIC_LINK_MEMBERS = "client.link.members";
    private static final String TAG_CHANNEL = "channel";
    private static final String CHANNEL_OTHER = "other";
    private static final Set<String> LINK_CHANNELS =
            Set.of("none", "red", "orange", "yellow", "green", "blue", "purple");

    /**
     * The ALLOWED client metric names → meter kind (doc 10 §Client). A fixed catalog: any other name is
     * dropped + counted, so untrusted client input can't grow the registry without bound (cardinality
     * DoS). Client-supplied tags are NOT applied for the same reason — only {@code origin=client}, plus the
     * allow-listed {@code channel} dimension on {@link #METRIC_LINK_MEMBERS}.
     */
    private static final Map<String, MetricKind> CLIENT_CATALOG = Map.ofEntries(
            Map.entry("client.freshness", MetricKind.TIMER),
            Map.entry("client.input_latency", MetricKind.TIMER),
            Map.entry("client.apply_latency", MetricKind.TIMER),
            Map.entry("client.resume_duration", MetricKind.TIMER),
            Map.entry("client.workspace.restore_interactive_ms", MetricKind.TIMER),
            Map.entry("client.workspace.hydrated_ms", MetricKind.TIMER),
            Map.entry("client.long_frames", MetricKind.COUNTER),
            Map.entry("client.ws.reconnects", MetricKind.COUNTER),
            Map.entry("client.link.broadcasts", MetricKind.COUNTER),
            Map.entry("client.memory_estimate", MetricKind.SUMMARY),
            Map.entry("client.panel_count", MetricKind.SUMMARY),
            Map.entry("client.row_count", MetricKind.SUMMARY),
            Map.entry("client.link.members", MetricKind.SUMMARY));

    private final AuditSink auditSink;
    private final MeterRegistry registry;
    private final ObjectMapper mapper = new ObjectMapper();

    public AuditGateway(final AuditSink sink, final MeterRegistry meterRegistry) {
        this.auditSink = sink;
        this.registry = meterRegistry;
    }

    @PostConstruct
    void register() {
        instance = this;
    }

    public static AuditGateway instance() {
        return instance;
    }

    private static long nowMicros() {
        return System.currentTimeMillis() * 1000L;
    }

    // ── Server-originated session lifecycle (doc 10 §server-originated; sync/durable path) ─────────

    /**
     * Audit a session start, synchronously and durably. Server-originated on purpose (#84): the client
     * used to report {@code auth.login} over the async telemetry lane BEFORE it had a session — so the
     * event had no subject to attribute it to, no socket to travel on, and was routinely lost to the
     * page teardown that follows a login redirect. Here every field is server-derived and the write is
     * durable before the handshake proceeds, matching repository-and-audit.md's sync-path contract for
     * login/logout.
     *
     * <p>Best effort by design: a failure to audit must not deny the user a session. It is logged and
     * counted rather than thrown, so an audit outage degrades observably instead of blocking logins.
     */
    public void recordSessionStart(final String sessionId, final String userId, final String appId) {
        recordSessionEvent(sessionId, userId, appId, "session.start", mapper.createObjectNode().toString());
    }

    /** Audit a session end with its cause ({@code bye}, a client-supplied BYE reason, …). See above. */
    public void recordSessionEnd(final String sessionId, final String userId, final String appId,
            final String reason) {
        // Built through Jackson like every other detail document here — the reason is client-supplied, and
        // hand-rolled escaping would have to get control characters (\t, \b, \f, U+0000–U+001F) right to
        // avoid emitting invalid JSON. Let the mapper do it.
        final ObjectNode node = mapper.createObjectNode();
        node.put("reason", truncate(reason, MAX_ACTION));
        recordSessionEvent(sessionId, userId, appId, "session.end", node.toString());
    }

    private void recordSessionEvent(final String sessionId, final String userId, final String appId,
            final String action, final String detail) {
        final AuditEvent event = new AuditEvent(UUID.randomUUID(), nowMicros(), nowMicros(), userId,
                sessionId, truncate(appId, MAX_APP_ID), action, AuditSeverity.INFO, detail);
        try {
            auditSink.writeSync(event);
        } catch (final RuntimeException sync) {
            // Never fail a login/logout because auditing failed; degrade to the async path, and if that
            // also fails, count it so the loss stays observable (Q4) rather than silent.
            log.warn("{} audit sync write failed; degrading to async", action, sync);
            try {
                auditSink.write(List.of(event));
                // Make the degrade VISIBLE, not just logged: these events are specified as durable before
                // the handshake/BYE proceeds, so silently falling back to the async path is exactly the
                // kind of drift that should show up on a dashboard (mirrors the command fallback meter).
                registry.counter(Metrics.AUDIT_SESSION_FALLBACK, Metrics.TAG_DISPOSITION,
                        Metrics.DISPOSITION_DEGRADED).increment();
            } catch (final RuntimeException async) {
                log.error("{} audit dropped: both sync and async writes failed", action, async);
                registry.counter(Metrics.AUDIT_DROPPED, Metrics.TAG_REASON, Metrics.REASON_SINK_ERROR)
                        .increment();
            }
        }
    }

    // ── CommandAudit bridge (security-critical sync path; preserves the ACK-gating disposition) ────

    @Override
    public Disposition captureSubmission(final Submission submission) {
        final AuditEvent event = new AuditEvent(
                UUID.randomUUID(), nowMicros(), nowMicros(), submission.userId(), submission.sessionId(),
                truncate(submission.appId(), MAX_APP_ID), "command.submit", AuditSeverity.INFO,
                commandDetail(submission));
        try {
            auditSink.writeSync(event);
            return Disposition.DURABLE;
        } catch (final RuntimeException sync) {
            log.warn("command audit sync write failed; degrading to async", sync);
            try {
                auditSink.write(List.of(event));
                registry.counter(
                                Metrics.AUDIT_COMMAND_FALLBACK,
                                Metrics.TAG_DISPOSITION,
                                Metrics.DISPOSITION_DEGRADED)
                        .increment();
                return Disposition.DEGRADED;
            } catch (final RuntimeException async) {
                log.error("command audit dropped: both sync and async writes failed", async);
                registry.counter(
                                Metrics.AUDIT_COMMAND_FALLBACK,
                                Metrics.TAG_DISPOSITION,
                                Metrics.DISPOSITION_DROPPED)
                        .increment();
                return Disposition.DROPPED;
            }
        }
    }

    @Override
    public void recordOutcome(final Outcome outcome) {
        final ObjectNode detail = mapper.createObjectNode();
        detail.put("routeId", outcome.routeId().toString());
        detail.put("result", outcome.result());
        auditSink.write(List.of(new AuditEvent(
                UUID.randomUUID(), nowMicros(), nowMicros(), "", "", "", "command.outcome",
                AuditSeverity.INFO, detail.toString())));
    }

    private String commandDetail(final Submission submission) {
        final ObjectNode node = mapper.createObjectNode();
        node.put("commandId", submission.commandId());
        node.put("routeId", submission.routeId().toString());
        final ObjectNode params = node.putObject("params");
        for (final String column : submission.redactedParams().columns()) {
            params.put(column, String.valueOf(submission.redactedParams().get(column)));
        }
        return node.toString();
    }

    // ── ACTION_LOG ingest (async; client detail already redacted at capture, doc 09) ───────────────

    /** Enrich + write a client action batch. {@code userId}/{@code appId} are the session's identity. */
    public void recordActions(
            final String sessionId,
            final String userId,
            final String appId,
            final List<ActionEvent> events) {
        if (events.isEmpty()) {
            return;
        }
        final long serverTs = nowMicros();
        final List<AuditEvent> batch = new ArrayList<>(events.size());
        for (final ActionEvent e : events) {
            if (SERVER_ORIGINATED_ACTIONS.contains(e.getAction())) {
                // A client claiming a server-originated action id is either broken or forging. Drop it
                // rather than storing a row indistinguishable from the server's own.
                log.warn("dropped a client ACTION_LOG event claiming the server-originated id '{}'",
                        e.getAction());
                continue;
            }
            // Truncate untrusted action/detail to the column bounds so one over-length client event can't
            // make the whole batch insert fail (and drop the good rows with it).
            batch.add(new AuditEvent(
                    UUID.randomUUID(), e.getTsMicros(), serverTs, userId, sessionId,
                    truncate(appId, MAX_APP_ID),
                    truncate(e.getAction(), MAX_ACTION), AuditSeverity.INFO,
                    truncate(actionDetail(e), MAX_DETAIL)));
        }
        auditSink.write(batch);
    }

    private static String truncate(final String s, final int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** Fold the event's window/panel ids into its (already-redacted) JSON detail object. */
    private String actionDetail(final ActionEvent e) {
        ObjectNode node;
        try {
            final var parsed = e.getDetail().isBlank() ? mapper.createObjectNode() : mapper.readTree(e.getDetail());
            if (parsed.isObject()) {
                node = (ObjectNode) parsed;
            } else {
                node = mapper.createObjectNode();
                node.set("value", parsed);
            }
        } catch (final com.fasterxml.jackson.core.JsonProcessingException notJson) {
            node = mapper.createObjectNode();
            node.put("raw", e.getDetail());
        }
        if (!e.getWindowId().isBlank()) {
            node.put("windowId", e.getWindowId());
        }
        if (!e.getPanelId().isBlank()) {
            node.put("panelId", e.getPanelId());
        }
        return node.toString();
    }

    // ── CLIENT_METRICS ingest (recorded into Micrometer, origin=client) ────────────────────────────

    /**
     * Record a client telemetry batch into Micrometer. Only names in the fixed {@link #CLIENT_CATALOG}
     * are recorded — each as its catalog meter kind (counter/timer/summary) — so untrusted client input
     * cannot grow the registry without bound; unknown names are dropped + counted. Tag is {@code
     * origin=client} only (client-supplied tags are not applied — cardinality bound, doc 10 follow-up).
     */
    public void recordClientMetrics(final List<ClientMetricSample> samples) {
        for (final ClientMetricSample sample : samples) {
            final MetricKind kind = CLIENT_CATALOG.get(sample.getName());
            if (kind == null) {
                registry.counter(
                                Metrics.CLIENT_METRICS_DROPPED,
                                Metrics.TAG_REASON,
                                Metrics.REASON_UNKNOWN_NAME)
                        .increment();
                continue;
            }
            switch (kind) {
                case COUNTER -> registry
                        .counter(sample.getName(), Metrics.TAG_ORIGIN, Metrics.ORIGIN_CLIENT)
                        .increment(sample.getValue());
                case TIMER -> registry
                        .timer(sample.getName(), Metrics.TAG_ORIGIN, Metrics.ORIGIN_CLIENT)
                        .record((long) sample.getValue(), TimeUnit.MILLISECONDS);
                case SUMMARY -> summaryFor(sample).record(sample.getValue());
            }
        }
    }

    /** The summary for a client sample: {@code origin=client}, plus an allow-listed {@code channel} for
     *  {@link #METRIC_LINK_MEMBERS} (#78). No other client-supplied tag is applied (cardinality DoS). */
    private DistributionSummary summaryFor(final ClientMetricSample sample) {
        if (METRIC_LINK_MEMBERS.equals(sample.getName())) {
            final String requested = sample.getTagsMap().get(TAG_CHANNEL);
            final String channel =
                    requested != null && LINK_CHANNELS.contains(requested) ? requested : CHANNEL_OTHER;
            return registry.summary(sample.getName(), Metrics.TAG_ORIGIN, Metrics.ORIGIN_CLIENT,
                    TAG_CHANNEL, channel);
        }
        return registry.summary(sample.getName(), Metrics.TAG_ORIGIN, Metrics.ORIGIN_CLIENT);
    }
}
