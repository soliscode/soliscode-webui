/**
 * SWP codec (doc 08): Protobuf binary and the custom JSON envelope.
 *
 * JSON encoding is NOT the standard Protobuf↔JSON mapping of Frame (which would
 * base64 the payload): the envelope carries seq/type/subId/correlation as JSON
 * numbers (type as the short enum name, e.g. "HELLO") and payload as the typed
 * message rendered per the proto3 JSON mapping (lowerCamel names, uint64 as
 * string, defaults omitted). Canonical forms are pinned by protocol/swp/vectors.
 */
import {
  create,
  fromBinary,
  fromJson,
  toBinary,
  toJson,
  type DescMessage,
  type JsonValue,
  type Message,
} from '@bufbuild/protobuf';

import {
  ActionParamsGetSchema,
  ActionParamsSchema,
  CommandAckSchema,
  CommandRejectSchema,
  CommandResultSchema,
  CommandSchema,
  CommandTimeoutSchema,
} from './gen/soliscode/swp/v1/command_pb.js';
import { FrameSchema, MsgType } from './gen/soliscode/swp/v1/frame_pb.js';
import {
  MetadataGetSchema,
  MetadataSchema,
  MetadataUpdateSchema,
} from './gen/soliscode/swp/v1/metadata_pb.js';
import {
  NotificationGapSchema,
  NotificationSchema,
  NotificationsGetSchema,
  NotificationsSchema,
} from './gen/soliscode/swp/v1/notification_pb.js';
import {
  LocateSchema,
  LocatedSchema,
  RangeSchema,
  RangedSchema,
} from './gen/soliscode/swp/v1/query_pb.js';
import {
  ByeSchema,
  ErrorSchema,
  HelloSchema,
  PingSchema,
  PongSchema,
  ResumedSchema,
  TokenRefreshSchema,
  WelcomeSchema,
} from './gen/soliscode/swp/v1/session_pb.js';
import {
  DeltaSchema,
  RefreshSchema,
  RefreshedSchema,
  SnapshotSchema,
  SubStateSchema,
  SubscribeRejectSchema,
  SubscribeSchema,
  SubscribeUpdateSchema,
  SubscribedSchema,
  TableStatusSchema,
  UnsubscribeSchema,
  ViewportUpdateSchema,
} from './gen/soliscode/swp/v1/subscription_pb.js';
import {
  WsDeleteSchema,
  WsGetSchema,
  WsListSchema,
  WsPutSchema,
  WsResultSchema,
} from './gen/soliscode/swp/v1/workspace_pb.js';
import { ActionLogSchema } from './gen/soliscode/swp/v1/audit_pb.js';
import { ClientMetricsSchema } from './gen/soliscode/swp/v1/telemetry_pb.js';

/** Decoded frame: envelope fields + the typed payload message. */
export interface SwpFrame {
  seq: bigint;
  type: MsgType;
  subId: number;
  correlation: bigint;
  payload?: Message;
}

const SCHEMA_BY_TYPE = new Map<MsgType, DescMessage>([
  [MsgType.HELLO, HelloSchema],
  [MsgType.WELCOME, WelcomeSchema],
  [MsgType.PING, PingSchema],
  [MsgType.PONG, PongSchema],
  [MsgType.ERROR, ErrorSchema],
  [MsgType.TOKEN_REFRESH, TokenRefreshSchema],
  [MsgType.BYE, ByeSchema],
  [MsgType.RESUMED, ResumedSchema],
  [MsgType.SUBSCRIBE, SubscribeSchema],
  [MsgType.SUBSCRIBED, SubscribedSchema],
  [MsgType.SUBSCRIBE_REJECT, SubscribeRejectSchema],
  [MsgType.SUBSCRIBE_UPDATE, SubscribeUpdateSchema],
  [MsgType.VIEWPORT, ViewportUpdateSchema],
  [MsgType.SNAPSHOT, SnapshotSchema],
  [MsgType.DELTA, DeltaSchema],
  [MsgType.TABLE_STATUS, TableStatusSchema],
  [MsgType.SUB_STATE, SubStateSchema],
  [MsgType.REFRESH, RefreshSchema],
  [MsgType.REFRESHED, RefreshedSchema],
  [MsgType.UNSUBSCRIBE, UnsubscribeSchema],
  [MsgType.LOCATE, LocateSchema],
  [MsgType.LOCATED, LocatedSchema],
  [MsgType.RANGE, RangeSchema],
  [MsgType.RANGED, RangedSchema],
  [MsgType.COMMAND, CommandSchema],
  [MsgType.COMMAND_ACK, CommandAckSchema],
  [MsgType.COMMAND_RESULT, CommandResultSchema],
  [MsgType.COMMAND_REJECT, CommandRejectSchema],
  [MsgType.COMMAND_TIMEOUT, CommandTimeoutSchema],
  [MsgType.ACTION_PARAMS_GET, ActionParamsGetSchema],
  [MsgType.ACTION_PARAMS, ActionParamsSchema],
  [MsgType.METADATA_GET, MetadataGetSchema],
  [MsgType.METADATA, MetadataSchema],
  [MsgType.WS_GET, WsGetSchema],
  [MsgType.WS_PUT, WsPutSchema],
  [MsgType.WS_LIST, WsListSchema],
  [MsgType.WS_DELETE, WsDeleteSchema],
  [MsgType.WS_RESULT, WsResultSchema],
  [MsgType.METADATA_UPDATE, MetadataUpdateSchema],
  [MsgType.NOTIFICATION, NotificationSchema],
  [MsgType.ACTION_LOG, ActionLogSchema],
  [MsgType.CLIENT_METRICS, ClientMetricsSchema],
  [MsgType.NOTIFICATION_GAP, NotificationGapSchema],
  [MsgType.NOTIFICATIONS_GET, NotificationsGetSchema],
  [MsgType.NOTIFICATIONS, NotificationsSchema],
]);

const TYPE_NAMES = new Map<MsgType, string>([
  [MsgType.HELLO, 'HELLO'],
  [MsgType.WELCOME, 'WELCOME'],
  [MsgType.PING, 'PING'],
  [MsgType.PONG, 'PONG'],
  [MsgType.ERROR, 'ERROR'],
  [MsgType.TOKEN_REFRESH, 'TOKEN_REFRESH'],
  [MsgType.BYE, 'BYE'],
  [MsgType.RESUMED, 'RESUMED'],
  [MsgType.SUBSCRIBE, 'SUBSCRIBE'],
  [MsgType.SUBSCRIBED, 'SUBSCRIBED'],
  [MsgType.SUBSCRIBE_REJECT, 'SUBSCRIBE_REJECT'],
  [MsgType.SUBSCRIBE_UPDATE, 'SUBSCRIBE_UPDATE'],
  [MsgType.VIEWPORT, 'VIEWPORT'],
  [MsgType.SNAPSHOT, 'SNAPSHOT'],
  [MsgType.DELTA, 'DELTA'],
  [MsgType.TABLE_STATUS, 'TABLE_STATUS'],
  [MsgType.SUB_STATE, 'SUB_STATE'],
  [MsgType.REFRESH, 'REFRESH'],
  [MsgType.REFRESHED, 'REFRESHED'],
  [MsgType.UNSUBSCRIBE, 'UNSUBSCRIBE'],
  [MsgType.LOCATE, 'LOCATE'],
  [MsgType.LOCATED, 'LOCATED'],
  [MsgType.RANGE, 'RANGE'],
  [MsgType.RANGED, 'RANGED'],
  [MsgType.COMMAND, 'COMMAND'],
  [MsgType.COMMAND_ACK, 'COMMAND_ACK'],
  [MsgType.COMMAND_RESULT, 'COMMAND_RESULT'],
  [MsgType.COMMAND_REJECT, 'COMMAND_REJECT'],
  [MsgType.COMMAND_TIMEOUT, 'COMMAND_TIMEOUT'],
  [MsgType.ACTION_PARAMS_GET, 'ACTION_PARAMS_GET'],
  [MsgType.ACTION_PARAMS, 'ACTION_PARAMS'],
  [MsgType.METADATA_GET, 'METADATA_GET'],
  [MsgType.METADATA, 'METADATA'],
  [MsgType.WS_GET, 'WS_GET'],
  [MsgType.WS_PUT, 'WS_PUT'],
  [MsgType.WS_LIST, 'WS_LIST'],
  [MsgType.WS_DELETE, 'WS_DELETE'],
  [MsgType.WS_RESULT, 'WS_RESULT'],
  [MsgType.METADATA_UPDATE, 'METADATA_UPDATE'],
  [MsgType.NOTIFICATION, 'NOTIFICATION'],
  [MsgType.ACTION_LOG, 'ACTION_LOG'],
  [MsgType.CLIENT_METRICS, 'CLIENT_METRICS'],
  [MsgType.NOTIFICATION_GAP, 'NOTIFICATION_GAP'],
  [MsgType.NOTIFICATIONS_GET, 'NOTIFICATIONS_GET'],
  [MsgType.NOTIFICATIONS, 'NOTIFICATIONS'],
]);

const TYPES_BY_NAME = new Map<string, MsgType>([...TYPE_NAMES].map(([t, n]) => [n, t]));

export class SwpCodecError extends Error {}

/** JSON envelope numbers must be exact: bound to the JS safe-integer range. */
const MAX_SAFE = 9007199254740991n;
/** `sub_id` is a uint32 (frame.proto); both codecs carry its full unsigned range. */
const MAX_UINT32 = 4294967295n;

function schemaFor(type: MsgType): DescMessage {
  const schema = SCHEMA_BY_TYPE.get(type);
  if (!schema) {
    throw new SwpCodecError(`unsupported message type: ${String(type)}`);
  }
  return schema;
}

function checkedPayload(frame: SwpFrame): Message | undefined {
  if (frame.payload && frame.payload.$typeName !== schemaFor(frame.type).typeName) {
    throw new SwpCodecError(
      `payload ${frame.payload.$typeName} does not match frame type ${String(frame.type)}`
    );
  }
  return frame.payload;
}

function safeUintToNumber(value: bigint, field: string): number {
  if (value < 0n || value > MAX_SAFE) {
    throw new SwpCodecError(`${field} outside the JSON-safe range: ${value.toString()}`);
  }
  return Number(value);
}

/** Validate a uint32 field (`sub_id`) on encode — Java models it as an unsigned
 *  uint32, so reject anything outside [0, 2³²−1] to keep the codecs aligned. */
function checkedSubId(subId: number): number {
  if (!Number.isInteger(subId) || subId < 0 || subId > Number(MAX_UINT32)) {
    throw new SwpCodecError(`subId must be a uint32 (0..4294967295): ${String(subId)}`);
  }
  return subId;
}

function readUint(env: Record<string, unknown>, field: string, max = MAX_SAFE): bigint {
  const value = env[field];
  if (value === undefined) {
    return 0n; // proto3 parity: absent scalar == default
  }
  if (typeof value !== 'number' || !Number.isSafeInteger(value) || value < 0) {
    throw new SwpCodecError(`${field} must be a non-negative safe integer`);
  }
  const big = BigInt(value);
  if (big > max) {
    throw new SwpCodecError(`${field} exceeds its max (${max.toString()}): ${big.toString()}`);
  }
  return big;
}

/** Encode to Protobuf wire bytes (`swp.v1.proto`). */
export function encodeProto(frame: SwpFrame): Uint8Array {
  const payload = checkedPayload(frame)
    ? toBinary(schemaFor(frame.type), frame.payload as Message)
    : new Uint8Array(0);
  return toBinary(
    FrameSchema,
    create(FrameSchema, {
      seq: frame.seq,
      type: frame.type,
      subId: checkedSubId(frame.subId),
      correlation: frame.correlation,
      payload,
    })
  );
}

/** Decode Protobuf wire bytes (`swp.v1.proto`). */
export function decodeProto(bytes: Uint8Array): SwpFrame {
  const envelope = fromBinary(FrameSchema, bytes);
  const schema = schemaFor(envelope.type);
  return {
    seq: envelope.seq,
    type: envelope.type,
    subId: envelope.subId,
    correlation: envelope.correlation,
    payload: fromBinary(schema, envelope.payload),
  };
}

/** Encode to the canonical JSON envelope (`swp.v1.json`). Compact, fixed key order. */
export function encodeJson(frame: SwpFrame): string {
  const name = TYPE_NAMES.get(frame.type);
  if (!name) {
    throw new SwpCodecError(`unsupported message type: ${String(frame.type)}`);
  }
  const payload = checkedPayload(frame);
  // Insertion order is the canonical key order: seq, type, subId, correlation, payload.
  const envelope: Record<string, JsonValue> = {
    seq: safeUintToNumber(frame.seq, 'seq'),
    type: name,
  };
  if (frame.subId !== 0) {
    envelope['subId'] = checkedSubId(frame.subId);
  }
  if (frame.correlation !== 0n) {
    envelope['correlation'] = safeUintToNumber(frame.correlation, 'correlation');
  }
  if (payload) {
    envelope['payload'] = toJson(schemaFor(frame.type), payload);
  }
  return JSON.stringify(envelope);
}

/** Decode the canonical JSON envelope (`swp.v1.json`). */
export function decodeJson(text: string): SwpFrame {
  let raw: unknown;
  try {
    raw = JSON.parse(text);
  } catch (cause) {
    throw new SwpCodecError('malformed JSON frame', { cause });
  }
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    throw new SwpCodecError('JSON frame must be an object');
  }
  // Unknown envelope keys are deliberately ignored — same forward-compatibility
  // rule as binary protobuf, where a new Frame field is ignored by old decoders
  // (ADR-0015). Known fields, when present, are strictly typed.
  const env = raw as Record<string, unknown>;
  const type = TYPES_BY_NAME.get(String(env['type']));
  if (type === undefined) {
    throw new SwpCodecError(`unsupported message type: ${String(env['type'])}`);
  }
  const schema = schemaFor(type);
  return {
    seq: readUint(env, 'seq'),
    type,
    subId: Number(readUint(env, 'subId', MAX_UINT32)),
    correlation: readUint(env, 'correlation'),
    payload:
      env['payload'] === undefined
        ? create(schema)
        : fromJson(schema, env['payload'] as JsonValue, { ignoreUnknownFields: true }),
  };
}
