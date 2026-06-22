package com.soliscode.webui.observability;

import com.soliscode.webui.protocol.v1.MsgType;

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

    // ── Frame-lane tag values (doc 08 writer lanes) ─────────────────────────────────────────────
    public static final String LANE_COMMAND = "command";
    public static final String LANE_CONTROL = "control";
    public static final String LANE_SNAPSHOT = "snapshot";
    public static final String LANE_DATA = "data";

    private Metrics() {
    }

    /**
     * The writer lane an outbound frame type rides (doc 08): streaming row data is {@code data},
     * initial state is {@code snapshot}, command results/acks are {@code command}, and everything
     * else (handshake, control, metadata, notifications, workspace) is {@code control}. Used to tag
     * {@link #SWP_FRAMES_OUT}.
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
