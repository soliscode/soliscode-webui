/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PostConstruct;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.soliscode.webui.command.CommandAudit;
import com.soliscode.webui.observability.Metrics;
import com.soliscode.webui.protocol.generated.v1.ActionEvent;
import com.soliscode.webui.protocol.generated.v1.ClientMetricSample;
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
 *       {@code DEGRADED} when the sync path fails and the async {@code write} then returns (with an
 *       alarm) — not a promise the event is kept: the async sink can still drop it on a full buffer, a
 *       failed batch write, or at shutdown, as a counted {@code audit.dropped} — and {@code DROPPED} only
 *       if that {@code write} throws
 *       too. The router already redacts sensitive params.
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

    private static final Logger LOG = LoggerFactory.getLogger(AuditGateway.class);
    private static volatile @Nullable AuditGateway instance;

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
            "panel.open", "panel.reload", "panel.link", "panel.unlink", "panel.pick-start",
            "intent.raise",
            "panel.moveToWindow", "panel.moveToWindow.adopted",
            "workspace.save", "workspace.load", "workspace.dismissWindow",
            "theme.select", "theme.create", "theme.copy", "theme.save", "theme.delete",
            "setting.change", "setting.reset", "setting.toggled", "setting.toggle-failed",
            "dialog.present");
    /** The bucket a non-allow-listed client action id is recorded under (its claimed id goes to detail). */
    private static final String ACTION_UNKNOWN = "action.unknown";
    /** The server-observed manual refresh (slice 4d) — never accepted from a client batch. */
    private static final String REFRESH_ACTION = "subscription.refresh";

    /**
     * The ALLOWED client metric names → meter kind (doc 10 §Client). A fixed catalog: any other name is
     * dropped + counted, so untrusted client input can't grow the registry without bound (cardinality
     * DoS). Client-supplied tags are NOT applied at all — {@code origin=client} is the only dimension.
     *
     * <p>{@code client.link.members{channel}} was the one exception, allow-listed against the fixed colour
     * palette (#78). ADR-0031 removed the palette: a channel is now named after a panel instance, which is
     * unbounded and user-influenced, so every sample would have bucketed to {@code other} — a dimension
     * that keeps reporting while having stopped dimensioning anything. {@code client.link.sources} replaces
     * it as a plain distribution of how many sources a panel follows, and the allow-list is gone rather
     * than kept as "defence in depth": with no legitimate producer, it would only launder a forged sample
     * into a real palette bucket.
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
            Map.entry("client.link.sources", MetricKind.SUMMARY));

    private final AuditSink auditSink;
    private final MeterRegistry registry;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Create the gateway. It becomes reachable through {@link #instance()} once Spring runs its
     * {@code @PostConstruct}.
     *
     * @param sink where every audit event is written, on its sync or async path
     * @param meterRegistry where client metrics are recorded and audit fallbacks and drops are counted
     */
    public AuditGateway(final AuditSink sink, final MeterRegistry meterRegistry) {
        this.auditSink = sink;
        this.registry = meterRegistry;
    }

    @PostConstruct
    void register() {
        instance = this;
    }

    /**
     * The running audit gateway, or null before startup (container-instantiated endpoints use this).
     *
     * @return the gateway registered by the last {@code @PostConstruct}, or {@code null} before one has run
     */
    public static @Nullable AuditGateway instance() {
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
     *
     * @param sessionId the server-assigned session id
     * @param sourceIp the source address of the session's socket (ADR-0053 D5)
     * @param userId the authenticated subject
     * @param appId the server-derived application id; truncated to the {@code app_id} column width
     */
    public void recordSessionStart(final String sessionId, final String sourceIp, final String userId,
            final String appId) {
        recordSessionEvent(sessionId, sourceIp, userId, appId, "session.start",
                mapper.createObjectNode().toString());
    }

    /**
     * Audit a successful session resume (#352): a RESUME rebound the session to a new socket, perhaps from
     * a new address. Synchronous and best effort, like {@link #recordSessionStart}.
     *
     * @param sessionId the server-assigned session id
     * @param sourceIp the source address of the new socket (ADR-0053 D5)
     * @param userId the authenticated subject
     * @param appId the server-derived application id; truncated to the {@code app_id} column width
     * @param previousSourceIp the address of the binding the resume replaced, recorded in the detail
     */
    public void recordSessionResume(final String sessionId, final String sourceIp, final String userId,
            final String appId, final String previousSourceIp) {
        final ObjectNode node = mapper.createObjectNode();
        node.put("previousSourceIp", previousSourceIp);
        recordSessionEvent(sessionId, sourceIp, userId, appId, "session.resume", node.toString());
    }

    /**
     * Audit a session end with its cause ({@code bye}, a client-supplied BYE reason, …). See above.
     *
     * @param sessionId the server-assigned session id
     * @param sourceIp the source address of the session's socket (ADR-0053 D5)
     * @param userId the authenticated subject
     * @param appId the server-derived application id; truncated to the {@code app_id} column width
     * @param reason why the session ended; client-supplied, so truncated to 128 characters and
     *     JSON-encoded into the detail
     */
    public void recordSessionEnd(final String sessionId, final String sourceIp, final String userId,
            final String appId, final String reason) {
        // Built through Jackson like every other detail document here — the reason is client-supplied, and
        // hand-rolled escaping would have to get control characters (\t, \b, \f, U+0000–U+001F) right to
        // avoid emitting invalid JSON. Let the mapper do it.
        final ObjectNode node = mapper.createObjectNode();
        node.put("reason", truncate(reason, MAX_ACTION));
        recordSessionEvent(sessionId, sourceIp, userId, appId, "session.end", node.toString());
    }

    /**
     * Audit a forced subscription drop on a role change (#101, #100): the session's new roles no longer
     * entitle {@code tableRef}, so the server revoked the live stream. A durable authorization-denial
     * record (doc 09) — the forced drop is otherwise only app-logged. The roles are the post-change set,
     * from the validated token (bounded); each is truncated defensively, like {@code appId}.
     *
     * @param sessionId the server-assigned session id
     * @param sourceIp the source address of the socket the revocation was decided for (ADR-0053 D5)
     * @param userId the authenticated subject
     * @param appId the server-derived application id; truncated to the {@code app_id} column width
     * @param subId the revoked subscription's id within the session
     * @param tableRef the table the new roles no longer entitle; truncated to 128 characters
     * @param roles the session's roles after the change; at most 32 are recorded, sorted, each truncated
     *     to 64 characters, and only their count if the detail would still be too long
     */
    public void recordSubscriptionRevoked(final String sessionId, final String sourceIp, final String userId,
            final String appId, final int subId, final String tableRef, final Set<String> roles) {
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
        recordSessionEvent(sessionId, sourceIp, userId, appId, "subscription.revoked", detail);
    }

    private void recordSessionEvent(final String sessionId, final String sourceIp, final String userId,
            final String appId, final String action, final String detail) {
        recordSecurityEvent(sessionId, sourceIp, userId, appId, action, AuditSeverity.INFO, detail);
    }

    /**
     * A server-originated security event on the sync (durable) path, degrading to async and counted if
     * the sink fails. {@code audit.session.fallback} counts the degrade for every event written here,
     * not only session lifecycle (ADR-0044 D3).
     */
    private void recordSecurityEvent(final String sessionId, final String sourceIp, final String userId,
            final String appId, final String action, final AuditSeverity severity, final String detail) {
        final AuditEvent event = new AuditEvent(UUID.randomUUID(), nowMicros(), nowMicros(), userId,
                sessionId, sourceIp, truncate(appId, MAX_APP_ID), action, severity, detail);
        try {
            auditSink.writeSync(event);
        } catch (final RuntimeException sync) {
            // Never fail a login/logout because auditing failed; degrade to the async path, and if that
            // also fails, count it so the loss stays observable (Q4) rather than silent.
            LOG.warn("{} audit sync write failed; degrading to async", action, sync);
            try {
                auditSink.write(List.of(event));
                // Make the degrade VISIBLE, not just logged: these events are specified as durable before
                // the handshake/BYE proceeds, so silently falling back to the async path is exactly the
                // kind of drift that should show up on a dashboard (mirrors the command fallback meter).
                registry.counter(Metrics.AUDIT_SESSION_FALLBACK, Metrics.TAG_DISPOSITION,
                        Metrics.DISPOSITION_DEGRADED).increment();
            } catch (final RuntimeException async) {
                LOG.error("{} audit dropped: both sync and async writes failed", action, async);
                registry.counter(Metrics.AUDIT_DROPPED, Metrics.TAG_REASON, Metrics.REASON_SINK_ERROR)
                        .increment();
            }
        }
    }

    // ── Auth failures (ADR-0044 D3) ─────────────────────────────────────────────────────────────────

    /**
     * A token refresh refused on a live session: per event, sync, with the identity the session already
     * has. Safe to write per event because only a socket that completed a handshake can send a refresh,
     * and the endpoint writes this at most once per socket.
     *
     * @param sessionId the server-assigned session id
     * @param sourceIp the source address of the socket that sent the refresh (ADR-0053 D5)
     * @param userId the session's authenticated subject
     * @param appId the server-derived application id; truncated to the {@code app_id} column width
     * @param reasonTag the refusal's reason tag ({@code TokenValidationException.Reason#tag()})
     */
    public void recordTokenRefreshRejected(final String sessionId, final String sourceIp, final String userId,
            final String appId, final String reasonTag) {
        final ObjectNode detail = mapper.createObjectNode();
        detail.put("reason", reasonTag);
        recordSecurityEvent(sessionId, sourceIp, userId, appId, "auth.refresh.rejected", AuditSeverity.WARNING,
                detail.toString());
    }

    /**
     * One window's auth failures, counted by phase and reason: ONE row however many attempts, because a
     * failed HELLO can be caused by anyone and a row per attempt would be the attacker's to multiply.
     * No identity: there is none before authentication, and the columns take "" for that (AuditEvent).
     *
     * @param windowStartMicros the window's start, in epoch microseconds
     * @param windowEndMicros the window's end, in epoch microseconds
     * @param byPhase the failure counts, keyed by phase and then by reason tag
     * @param sources where the window's failures came from (ADR-0053 D6)
     */
    public void recordAuthFailureWindow(final long windowStartMicros, final long windowEndMicros,
            final Map<String, Map<String, Long>> byPhase, final SourceSummary.Snapshot sources) {
        final ObjectNode detail = mapper.createObjectNode();
        detail.put("windowStartMicros", windowStartMicros);
        detail.put("windowEndMicros", windowEndMicros);
        final ObjectNode phases = detail.putObject("byPhase");
        byPhase.forEach((phase, reasons) -> {
            final ObjectNode counts = phases.putObject(phase);
            reasons.forEach(counts::put);
        });
        // Bounded by construction: TOP entries of at most 64-character addresses, so the detail stays far
        // under MAX_DETAIL however many sources the window saw.
        final ObjectNode from = detail.putObject("sources");
        from.put("distinct", sources.distinct());
        if (sources.saturated()) {
            from.put("saturated", true);
        }
        final ArrayNode top = from.putArray("top");
        for (final SourceSummary.Entry entry : sources.top()) {
            final ObjectNode row = top.addObject();
            row.put("address", entry.address());
            row.put("count", entry.count());
            if (sources.saturated()) {
                row.put("error", entry.error());
            }
        }
        recordSecurityEvent("", "", "", "", "auth.failure.window", AuditSeverity.WARNING, detail.toString());
    }

    // ── CommandAudit bridge (security-critical sync path; preserves the ACK-gating disposition) ────

    @Override
    public Disposition captureSubmission(final Submission submission) {
        final AuditEvent event = new AuditEvent(
                UUID.randomUUID(), nowMicros(), nowMicros(), submission.userId(), submission.sessionId(),
                submission.sourceIp(), truncate(submission.appId(), MAX_APP_ID), "command.submit", AuditSeverity.INFO,
                commandDetail(submission));
        try {
            auditSink.writeSync(event);
            return Disposition.DURABLE;
        } catch (final RuntimeException sync) {
            LOG.warn("command audit sync write failed; degrading to async", sync);
            try {
                auditSink.write(List.of(event));
                registry.counter(
                                Metrics.AUDIT_COMMAND_FALLBACK,
                                Metrics.TAG_DISPOSITION,
                                Metrics.DISPOSITION_DEGRADED)
                        .increment();
                return Disposition.DEGRADED;
            } catch (final RuntimeException async) {
                LOG.error("command audit dropped: both sync and async writes failed", async);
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
                UUID.randomUUID(), nowMicros(), nowMicros(), "", "", "", "", "command.outcome",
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

    /**
     * A manual refresh and what became of it (ADR-0035 slice 4d), written SERVER-side.
     *
     * <p>Not through {@link #recordActions}: that path is for client-originated batches and buckets
     * anything outside its allow-list under `action.unknown` (#85), which is the right treatment for
     * an id a client claimed and the wrong one for an event the server observed. The refusals are the
     * reason this exists at all — rate-limited and unknown-subscription refreshes are what an operator
     * looks for after a source falls over, and they leave no trace in the data plane — so they are
     * recorded at WARNING while a served one is INFO.
     *
     * @param sessionId the server-assigned session id
     * @param sourceIp the source address of the socket the outcome was written to (ADR-0053 D5)
     * @param userId the session's authenticated subject
     * @param appId the active application id; truncated to the {@code app_id} column width
     * @param subId the subscription the refresh named
     * @param outcome the refresh outcome's enum name; anything but {@code REFRESH_OUTCOME_APPLIED} is
     *     recorded at WARNING
     * @param tableId the subscription's table, or empty if the subscription is unknown; truncated to
     *     128 characters
     */
    public void recordRefresh(final String sessionId, final String sourceIp, final String userId,
            final String appId, final int subId, final String outcome, final String tableId) {
        final long now = nowMicros();
        final ObjectNode detail = mapper.createObjectNode();
        detail.put("subId", subId);
        detail.put("outcome", outcome);
        detail.put("table", truncate(tableId, MAX_APP_ID));
        auditSink.write(List.of(new AuditEvent(UUID.randomUUID(), now, now, userId, sessionId, sourceIp,
                truncate(appId, MAX_APP_ID), REFRESH_ACTION,
                "REFRESH_OUTCOME_APPLIED".equals(outcome) ? AuditSeverity.INFO : AuditSeverity.WARNING,
                detail.toString())));
    }

    // ── ACTION_LOG ingest (async; client detail already redacted at capture, doc 09) ───────────────

    /**
     * Enrich + write a client action batch. {@code userId}/{@code appId} are the session's identity.
     *
     * <p>Written on the async path. An action id outside the client allow-list is recorded as
     * {@code action.unknown}, with the claimed id kept in the detail.
     *
     * @param sessionId the server-assigned session id
     * @param sourceIp the source address of the socket the batch arrived on (ADR-0053 D5)
     * @param userId the session's authenticated subject
     * @param appId the session's application id; truncated to the {@code app_id} column width
     * @param events the client's batch; an empty batch writes nothing
     */
    public void recordActions(
            final String sessionId,
            final String sourceIp,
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
                // The client's text: escaped and quoted, so it is one value on one line (#267).
                LOG.debug("bucketed a non-catalog client ACTION_LOG id \"{}\" as {}",
                        UntrustedText.forLog(e.getAction(), UntrustedText.LOG_LIMIT), ACTION_UNKNOWN);
            }
            // The action id is truncated to the column bound; the detail self-bounds (see actionDetail), so
            // one over-length client event can't make the whole batch insert fail (and lose the good rows).
            batch.add(new AuditEvent(
                    UUID.randomUUID(), e.getTsMicros(), serverTs, userId, sessionId, sourceIp,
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
     *
     * @param samples the client's batch; a timer sample's value is in milliseconds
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

    /** The summary for a client sample: {@code origin=client}, and nothing else. No client-supplied tag
     *  is applied — the cardinality-DoS defence, now with no exception to it (ADR-0031). */
    private DistributionSummary summaryFor(final ClientMetricSample sample) {
        return registry.summary(sample.getName(), Metrics.TAG_ORIGIN, Metrics.ORIGIN_CLIENT);
    }
}
