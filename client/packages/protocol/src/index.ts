/**
 * SWP protocol package (docs/design/system/08-protocol.md).
 * Generated types in ./gen (buf, never committed); codec in ./codec.
 */

/** Protocol version negotiated in HELLO (`major.minor`, ADR-0015).
 *  1.1: subscription message group (M1.7). 1.2: TOKEN_REFRESH/BYE + auth error codes (M2.9).
 *  1.3: HELLO.resume + RESUMED (M2.10). 1.4: METADATA_GET/METADATA (M3.12).
 *  1.5: WS_GET/WS_PUT/WS_LIST/WS_DELETE/WS_RESULT — owner-scoped resource CRUD (M3.13).
 *  1.6: METADATA_UPDATE — live metadata adoption (M3.14).
 *  1.7: COMMAND/COMMAND_ACK/COMMAND_RESULT/COMMAND_REJECT/COMMAND_TIMEOUT — command
 *  lifecycle (M5.18). 1.8: NOTIFICATION — server-originated notifications (M5.20).
 *  1.9: Subscribe.hierarchy{parentKey} tree descriptor + INVALID_HIERARCHY reject (M6.21).
 *  1.10: ACTION_LOG (user-action audit) + CLIENT_METRICS (client telemetry), C→S (M6.24).
 *  1.11: FieldValue.list_value (ListValue carrier for list command params/results) + Command.group_id
 *  (bulk fan-out audit correlation) (#67).
 *  1.12: LOCATE/LOCATED (correlated row-locator query on a sub_id — full-table type-ahead) +
 *  Welcome.capabilities (feature-gate advertisement) (#53).
 *  1.13: subscription-layer schema-change STALE invalidation for virtual tables (#45).
 *  1.14: RANGE/RANGED (correlated key-range query on a sub_id — selection across an unloaded anchor)
 *  (#53 slice 2).
 *  1.15: NOTIFICATION_GAP/NOTIFICATIONS_GET/NOTIFICATIONS — notification overflow recovery: gap
 *  signal + recent-history backfill heal (#51).
 *  1.16: ACTION_PARAMS_GET/ACTION_PARAMS — server-supplied action parameter defaults + option lists,
 *  gated by the Welcome capability "action-params" (ADR-0029 §7, #148 slice 6).
 *  1.17: ActionParamsGet.deadline_ms — the caller's own deadline, so the server does not run a
 *  servicer (plugin code) for a client that has already given up (ADR-0029 §8, #148 slice 7).
 *  All additive. */
export const PROTOCOL_VERSION = '1.17';
export const PROTOCOL_VERSION_MAJOR = 1;
export const PROTOCOL_VERSION_MINOR = 17;

/** WebSocket subprotocol tokens (doc 08 §Transport and negotiation). */
export const SUBPROTOCOL_PROTO = 'swp.v1.proto';
export const SUBPROTOCOL_JSON = 'swp.v1.json';
export const SUBPROTOCOL_PROTO_DATA = 'swp.v1.proto.data';

export * from './codec.js';
export * from './action-id.js';
export * from './gen/soliscode/swp/v1/frame_pb.js';
export * from './gen/soliscode/swp/v1/types_pb.js';
export * from './gen/soliscode/swp/v1/session_pb.js';
export * from './gen/soliscode/swp/v1/subscription_pb.js';
export * from './gen/soliscode/swp/v1/query_pb.js';
export * from './gen/soliscode/swp/v1/command_pb.js';
export * from './gen/soliscode/swp/v1/metadata_pb.js';
export * from './gen/soliscode/swp/v1/notification_pb.js';
export * from './gen/soliscode/swp/v1/workspace_pb.js';
export * from './gen/soliscode/swp/v1/audit_pb.js';
export * from './gen/soliscode/swp/v1/telemetry_pb.js';
