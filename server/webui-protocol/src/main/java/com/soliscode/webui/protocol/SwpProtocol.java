/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.protocol;

/**
 * Protocol identity constants (ADR-0015: negotiated {@code major.minor} in HELLO).
 * Pinned by the shared vector suite; the TS twin lives in {@code @soliscode/protocol}.
 */
public final class SwpProtocol {

    public static final int VERSION_MAJOR = 1;
    // 1.1: subscription message group (M1.7). 1.2: TOKEN_REFRESH/BYE + auth error codes (M2.9).
    // 1.3: HELLO.resume + RESUMED (M2.10). 1.4: METADATA_GET/METADATA (M3.12).
    // 1.5: WS_GET/WS_PUT/WS_LIST/WS_DELETE/WS_RESULT — owner-scoped resource CRUD (M3.13).
    // 1.6: METADATA_UPDATE — live metadata adoption (M3.14).
    // 1.7: COMMAND/COMMAND_ACK/COMMAND_RESULT/COMMAND_REJECT/COMMAND_TIMEOUT — command lifecycle
    // (M5.18). 1.8: NOTIFICATION — server-originated notifications (M5.20).
    // 1.9: Subscribe.hierarchy{parent_key} tree descriptor + INVALID_HIERARCHY reject (M6.21).
    // 1.10: ACTION_LOG (user-action audit) + CLIENT_METRICS (client telemetry), C→S (M6.24).
    // 1.11: FieldValue.list_value (ListValue carrier for list command params/results) + Command.group_id
    // (bulk fan-out audit correlation) (#67).
    // 1.12: LOCATE/LOCATED (correlated row-locator query on a sub_id — full-table type-ahead) +
    // Welcome.capabilities (feature-gate advertisement) (#53).
    // 1.13: subscription-layer schema-change STALE invalidation for virtual tables (#45).
    // 1.14: RANGE/RANGED (correlated key-range query on a sub_id — selection across an unloaded anchor)
    // (#53 slice 2). 1.15: NOTIFICATION_GAP/NOTIFICATIONS_GET/NOTIFICATIONS — notification overflow
    // recovery: gap signal + recent-history backfill heal (#51).
    // 1.16: ACTION_PARAMS_GET/ACTION_PARAMS — server-supplied action parameter defaults + option
    // lists, gated by the Welcome capability "action-params" (ADR-0029 §7, #148 slice 6).
    // 1.17: ActionParamsGet.deadline_ms — the caller's own deadline, so the server does not run a
    // servicer (plugin code) for a client that has already given up (ADR-0029 §8, #148 slice 7).
    // 1.18: Subscribe.params — the SCOPE a subscription is for, gated by the Welcome capability
    // "table-params" (ADR-0035, #184). Additive on the wire and NOT additive in effect without the
    // gate: proto3 discards an unknown field, so an ungated params-carrying SUBSCRIBE to an older
    // server is served the table unscoped rather than rejected.
    // All additive.
    public static final int VERSION_MINOR = 21;
    public static final String VERSION = VERSION_MAJOR + "." + VERSION_MINOR;

    /** WebSocket subprotocol tokens (doc 08, section "Transport and negotiation"). */
    public static final String SUBPROTOCOL_PROTO = "swp.v1.proto";
    public static final String SUBPROTOCOL_JSON = "swp.v1.json";
    public static final String SUBPROTOCOL_PROTO_DATA = "swp.v1.proto.data";

    private SwpProtocol() {
    }
}
