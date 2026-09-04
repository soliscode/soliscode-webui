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
import com.fasterxml.jackson.databind.node.ArrayNode;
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
    // Bound the roles written into a `subscription.revoked` detail so a token with many/long roles can't
    // push detail_json past its column width and fail the durable write (#101). Per-role length + a count
    // cap keep the serialized array well under MAX_DETAIL; a realistic RBAC session has a handful of roles.
    private static final int MAX_ROLE = 64;
    private static final int MAX_AUDIT_ROLES = 32;

    /**
     * The fixed catalog of framework action ids a CLIENT may record through {@code ACTION_LOG} (doc 10).
     * An event naming anything else — a synthetic id, or a SERVER-originated one a client is trying to
     * forge (session.start/command.submit/…) — is bucketed under {@link #ACTION_UNKNOWN} with its claimed
     * id preserved in the detail, so it can never masquerade as a genuine framework action in audit queries
     * or alerting, while staying visible for forensics (#85). This is the ACTION_LOG twin of the
     * {@link #CLIENT_CATALOG} allow-list the same threat model already applies to CLIENT_METRICS.
     *
     * <p>MUST stay in step with the client's {@code connection.recordAction(...)} call sites (app-shell
     * workspace/panel/theme + settings-dialog + link-membership); a new framework action added there
     * without being added here records under {@code action.unknown} rather than its own id. Pinned to the
     * shared {@code metadata/vectors/audit/action-ids-v1.json} fixture by
     * {@code everyFrameworkActionIdInTheSharedFixtureIsAllowListed} (server) and {@code action-ids.test.ts}
     * (client), so a drift on either side fails a test.
     */
    private static final Set<String> CLIENT_ACTIONS = Set.of(
            "panel.open", "panel.reload", "panel.link", "panel.unlink", "intent.raise",
            "panel.moveToWindow", "panel.moveToWindow.adopted",
            "workspace.save", "workspace.load", "workspace.dismissWindow",
            "theme.select", "theme.create", "theme.copy", "theme.save", "theme.delete",
            "setting.change", "setting.reset", "setting.toggled", "setting.toggle-failed",
            "dialog.present");
    /** The bucket a non-allow-listed client action id is recorded under (its claimed id goes to detail). */
    private static final String ACTION_UNKNOWN = "action.unknown";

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

    /**
     * Audit a forced subscription drop on a role change (#101, #100): the session's new roles no longer
     * entitle {@code tableRef}, so the server revoked the live stream. A durable authorization-denial
     * record (doc 09) — the forced drop is otherwise only app-logged. The roles are the post-change set,
     * from the validated token (bounded); each is truncated defensively, like {@code appId}.
     */
    public void recordSubscriptionRevoked(final String sessionId, final String userId, final String appId,
            final int subId, final String tableRef, final Set<String> roles) {
        final ObjectNode node = mapper.createObjectNode();
        node.put("subId", subId);
        node.put("tableRef", truncate(tableRef, MAX_APP_ID));
        final ArrayNode roleArray = node.putArray("roles");
        // Sorted + count-capped + per-role truncated so the array is deterministic and small in the common
        // case (#101). Java string length alone is NOT a JSON-size bound — a control char escapes to 6
        // chars — so cap by ENCODED size too (like actionDetail): if worst-case escaping still blows the
        // detail column, keep only the small always-fitting fields so the event is never lost to overflow.
        roles.stream().sorted().limit(MAX_AUDIT_ROLES).forEach(role -> roleArray.add(truncate(role, MAX_ROLE)));
        String detail = node.toString();
        if (detail.length() > MAX_DETAIL) {
            final ObjectNode bounded = mapper.createObjectNode();
            bounded.put("subId", subId);
            bounded.put("tableRef", truncate(tableRef, MAX_APP_ID));
            bounded.put("roleCount", roles.size());
            bounded.put("rolesDropped", "oversize");
            detail = bounded.toString();
        }
        recordSessionEvent(sessionId, userId, appId, "subscription.revoked", detail);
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
        if (!submission.groupId().isBlank()) {
            node.put("groupId", submission.groupId()); // bulk fan-out correlation (#67): N rows, one action
        }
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
            final boolean known = CLIENT_ACTIONS.contains(e.getAction());
            if (!known) {
                // Not a framework action id (a synthetic one, or a forged server-originated id): bucket it
                // under `action.unknown` — the claimed id is kept in the detail below — so it can't pollute
                // queries/alerts built on real action names (#85).
                log.debug("bucketed a non-catalog client ACTION_LOG id '{}' as {}", e.getAction(),
                        ACTION_UNKNOWN);
            }
            // The action id is truncated to the column bound; the detail self-bounds (see actionDetail), so
            // one over-length client event can't make the whole batch insert fail (and lose the good rows).
            batch.add(new AuditEvent(
                    UUID.randomUUID(), e.getTsMicros(), serverTs, userId, sessionId,
                    truncate(appId, MAX_APP_ID),
                    known ? e.getAction() : ACTION_UNKNOWN, AuditSeverity.INFO,
                    actionDetail(e, known)));
        }
        auditSink.write(batch);
    }

    private static String truncate(final String s, final int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /**
     * Build the audit detail JSON, bounded to {@link #MAX_DETAIL} as VALID JSON (never a mid-string cut).
     * Folds the event's window/panel ids into its (already-redacted) detail object, and — when the action
     * was not in {@link #CLIENT_ACTIONS} (bucketed under {@link #ACTION_UNKNOWN}) — the claimed id as
     * {@code claimedAction} for forensics. If the client's (redacted) detail is oversized, it is DROPPED
     * (marked {@code detailDropped}) rather than truncated: truncating the serialized string could corrupt
     * the JSON or cut off the server-added forensic fields, defeating the guarantee (#85, Codex).
     */
    private String actionDetail(final ActionEvent e, final boolean known) {
        final ObjectNode node = clientDetailNode(e.getDetail());
        addServerFields(node, e, known);
        final String serialized = node.toString();
        if (serialized.length() <= MAX_DETAIL) {
            return serialized;
        }
        // Oversized (a broken/hostile client): keep ONLY the small, always-fitting server fields as valid
        // JSON, dropping the client detail with a marker so it's not mistaken for absent.
        final ObjectNode bounded = mapper.createObjectNode();
        addServerFields(bounded, e, known);
        bounded.put("detailDropped", "oversize");
        return bounded.toString();
    }

    /** Parse the client's (already-redacted) detail into an object node; wrap a non-object / non-JSON value. */
    private ObjectNode clientDetailNode(final String detail) {
        try {
            final var parsed = detail.isBlank() ? mapper.createObjectNode() : mapper.readTree(detail);
            if (parsed.isObject()) {
                return (ObjectNode) parsed;
            }
            final ObjectNode wrap = mapper.createObjectNode();
            wrap.set("value", parsed);
            return wrap;
        } catch (final com.fasterxml.jackson.core.JsonProcessingException notJson) {
            final ObjectNode raw = mapper.createObjectNode();
            raw.put("raw", detail);
            return raw;
        }
    }

    /** Server-derived fields folded into the detail (all bounded), preserved even when the client detail is dropped. */
    private void addServerFields(final ObjectNode node, final ActionEvent e, final boolean known) {
        if (!known) {
            node.put("claimedAction", truncate(e.getAction(), MAX_ACTION));
        }
        if (!e.getWindowId().isBlank()) {
            node.put("windowId", truncate(e.getWindowId(), MAX_ACTION));
        }
        if (!e.getPanelId().isBlank()) {
            node.put("panelId", truncate(e.getPanelId(), MAX_ACTION));
        }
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
