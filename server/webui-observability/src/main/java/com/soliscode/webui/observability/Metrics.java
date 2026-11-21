/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.observability;

import com.soliscode.webui.protocol.generated.v1.MsgType;

/**
 * Canonical Micrometer metric names, tag keys, and tag values for the SolisCode WebUI server
 * (doc 10 §Metric catalog). Centralized here — framework-light, no Spring — so every assembly that
 * instruments uses the exact same vocabulary the dashboards and alert rules in {@code
 * deploy/observability/} query. Names follow the doc's dotted convention; SLO IDs reference doc 03.
 *
 * <p>Constants are added as each milestone's instrumentation lands (M6.24 slice 1: the UI-server
 * session/subscription/frame metrics). The full doc-10 catalog is the target vocabulary.
 */
public final class Metrics {

    // ── Tag keys ────────────────────────────────────────────────────────────────────────────────
    /** Outbound frame lane (see {@link #LANE_COMMAND} etc.). */
    public static final String TAG_LANE = "lane";

    // ── UI server: sessions + subscriptions (doc 10 §UI server) ─────────────────────────────────
    /** Active SWP sessions (gauge; SLO C1). */
    public static final String SWP_SESSIONS_ACTIVE = "swp.sessions.active";
    /** Active subscriptions across all sessions (gauge; SLO C3). */
    public static final String SWP_SUBSCRIPTIONS_ACTIVE = "swp.subscriptions.active";
    /** Total windowed rows across all subscriptions (gauge; SLO C3). */
    public static final String SWP_SUBSCRIPTIONS_ROWS = "swp.subscriptions.rows";
    /** Frames written to clients, tagged by {@link #TAG_LANE} (counter; SLO D1). */
    public static final String SWP_FRAMES_OUT = "swp.frames.out";
    /**
     * Connections refused before their handshake, tagged by {@link #TAG_REASON} (counter; ADR-0044 D2).
     * Never rate-limited, unlike the log line the same refusal writes.
     */
    public static final String SWP_HANDSHAKE_REFUSED = "swp.handshake.refused";
    /**
     * Token failures, tagged by {@link #TAG_PHASE} and {@link #TAG_REASON} (counter; ADR-0044 D2): the
     * operator's IdP signal. {@code reason=validator_error} is the IdP unreachable when asked.
     */
    public static final String AUTH_FAILURES = "auth.failures";
    /** Where a token failed (tag on {@link #AUTH_FAILURES}): {@link #PHASE_HELLO} or {@link #PHASE_REFRESH}. */
    public static final String TAG_PHASE = "phase";
    /** {@link #TAG_PHASE} value: the token presented in the handshake's HELLO failed. */
    public static final String PHASE_HELLO = "hello";
    /** {@link #TAG_PHASE} value: the token presented in a mid-session refresh failed. */
    public static final String PHASE_REFRESH = "refresh";

    // ── Frame-lane tag values (doc 08 writer lanes) ─────────────────────────────────────────────
    /** {@link #TAG_LANE} value: command acks, results, rejects and timeouts. */
    public static final String LANE_COMMAND = "command";
    /** {@link #TAG_LANE} value: every frame type on no other lane (handshake, control, metadata, ...). */
    public static final String LANE_CONTROL = "control";
    /** {@link #TAG_LANE} value: a subscription's initial state ({@code SNAPSHOT} frames). */
    public static final String LANE_SNAPSHOT = "snapshot";
    /** {@link #TAG_LANE} value: streaming row data ({@code DELTA} frames). */
    public static final String LANE_DATA = "data";

    // ── Audit pipeline (doc 10 §User-action audit / repository-and-audit.md) ─────────────────────
    /** Audit events lost rather than written, tagged by {@link #TAG_REASON} (counter; Q4 — bounded + observable). */
    public static final String AUDIT_DROPPED = "audit.dropped";
    /** Current depth of the async audit buffer (gauge). */
    public static final String AUDIT_BUFFER_DEPTH = "audit.buffer.depth";
    /** Synchronous (security-critical) audit insert latency (timer; L4 budget &lt; 10 ms p99). */
    public static final String AUDIT_SYNC_WRITE_LATENCY = "audit.sync_write_latency";
    /** Async audit batch flush latency (timer). */
    public static final String AUDIT_BATCH_WRITE_LATENCY = "audit.batch_write_latency";

    /** Why an audit event was dropped (tag on {@link #AUDIT_DROPPED}). */
    public static final String TAG_REASON = "reason";
    /** {@link #TAG_REASON} value: the bounded async buffer was full, so the event was not queued. */
    public static final String REASON_OVERFLOW = "overflow";
    /** {@link #TAG_REASON} value: every write path tried for the event failed, so it was not persisted. */
    public static final String REASON_SINK_ERROR = "sink_error";
    /**
     * An event offered after the sink was closed, so there was no longer anywhere durable to put it.
     * Kept observable for the Q4 invariant (written + dropped == offered), but it is a SHUTDOWN artefact,
     * not a capacity or backend failure — the alert rules treat it separately so a graceful stop does not
     * page like an overflow.
     */
    public static final String REASON_SHUTDOWN = "shutdown";

    // ── Notification history (notification-service.md §Persistence; #51) ─────────────────────────
    /** Notification-history rows lost rather than written, tagged by {@link #TAG_REASON} (counter). */
    public static final String NOTIFICATION_HISTORY_DROPPED = "notification.history.dropped";
    /** Current depth of the async notification-history buffer (gauge). */
    public static final String NOTIFICATION_HISTORY_BUFFER_DEPTH = "notification.history.buffer.depth";

    /** Command-submission audit fell back from the sync (durable) path, tagged by {@link #TAG_DISPOSITION}. */
    public static final String AUDIT_COMMAND_FALLBACK = "audit.command.fallback";
    /** What became of an audit event whose sync write failed (tag on the {@code audit.*.fallback} counters). */
    public static final String TAG_DISPOSITION = "disposition";
    /** {@link #TAG_DISPOSITION} value: the sync write failed and the event went to the async path instead. */
    public static final String DISPOSITION_DEGRADED = "degraded";
    /**
     * A server-originated security audit event fell back from the sync (durable) path: session lifecycle
     * ({@code session.start}/{@code session.resume}/{@code session.end}), {@code subscription.revoked},
     * and since ADR-0044 {@code auth.refresh.rejected} and {@code auth.failure.window}. It fell back from the sync
     * (durable) path, tagged by {@link #TAG_DISPOSITION}. Mirrors {@link #AUDIT_COMMAND_FALLBACK}: these
     * events are specified as durable-before-proceeding, so a silent degrade to the async path must still
     * be visible in Prometheus and not only in a log line.
     */
    public static final String AUDIT_SESSION_FALLBACK = "audit.session.fallback";
    /** {@link #TAG_DISPOSITION} value: both the sync and the async write failed, so the event was lost. */
    public static final String DISPOSITION_DROPPED = "dropped";

    // ── Client telemetry ingest (doc 10 §Client; aggregated server-side from CLIENT_METRICS) ─────
    /** Origin tag distinguishing client-shipped meters from server ones. */
    public static final String TAG_ORIGIN = "origin";
    /** {@link #TAG_ORIGIN} value: the meter was shipped by a client in {@code CLIENT_METRICS}. */
    public static final String ORIGIN_CLIENT = "client";
    /** Client samples dropped server-side because the name is not in the catalog (bounds cardinality). */
    public static final String CLIENT_METRICS_DROPPED = "client.metrics.dropped";
    /** {@link #TAG_REASON} value on {@link #CLIENT_METRICS_DROPPED}: the sample's name is not in the catalog. */
    public static final String REASON_UNKNOWN_NAME = "unknown_name";

    private Metrics() {
    }

    /**
     * The writer lane an outbound frame type rides (doc 08): streaming row data is {@code data},
     * initial state is {@code snapshot}, command results/acks are {@code command}, and everything
     * else (handshake, control, metadata, notifications, workspace) is {@code control}. Used to tag
     * {@link #SWP_FRAMES_OUT}.
     *
     * @param type the outbound frame's message type
     * @return the {@link #TAG_LANE} value: one of {@link #LANE_DATA}, {@link #LANE_SNAPSHOT}, {@link
     *     #LANE_COMMAND} or {@link #LANE_CONTROL}
     */
    public static String frameLane(final MsgType type) {
        return switch (type) {
            case MSG_TYPE_DELTA -> LANE_DATA;
            case MSG_TYPE_SNAPSHOT -> LANE_SNAPSHOT;
            case MSG_TYPE_COMMAND_ACK,
                    MSG_TYPE_COMMAND_RESULT,
                    MSG_TYPE_COMMAND_REJECT,
                    MSG_TYPE_COMMAND_TIMEOUT ->
                LANE_COMMAND;
            default -> LANE_CONTROL;
        };
    }
}
