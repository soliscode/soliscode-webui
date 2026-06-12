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

import { FrameSchema, MsgType } from './gen/soliscode/swp/v1/frame_pb.js';
import {
  ErrorSchema,
  HelloSchema,
  PingSchema,
  PongSchema,
  WelcomeSchema,
} from './gen/soliscode/swp/v1/session_pb.js';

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
]);

const TYPE_NAMES = new Map<MsgType, string>([
  [MsgType.HELLO, 'HELLO'],
  [MsgType.WELCOME, 'WELCOME'],
  [MsgType.PING, 'PING'],
  [MsgType.PONG, 'PONG'],
  [MsgType.ERROR, 'ERROR'],
]);

const TYPES_BY_NAME = new Map<string, MsgType>([...TYPE_NAMES].map(([t, n]) => [n, t]));

export class SwpCodecError extends Error {}

function schemaFor(type: MsgType): DescMessage {
  const schema = SCHEMA_BY_TYPE.get(type);
  if (!schema) {
    throw new SwpCodecError(`unsupported message type: ${String(type)}`);
  }
  return schema;
}

/** Encode to Protobuf wire bytes (`swp.v1.proto`). */
export function encodeProto(frame: SwpFrame): Uint8Array {
  const payload = frame.payload
    ? toBinary(schemaFor(frame.type), frame.payload)
    : new Uint8Array(0);
  return toBinary(
    FrameSchema,
    create(FrameSchema, {
      seq: frame.seq,
      type: frame.type,
      subId: frame.subId,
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
  // Insertion order is the canonical key order: seq, type, subId, correlation, payload.
  const envelope: Record<string, JsonValue> = { seq: Number(frame.seq), type: name };
  if (frame.subId !== 0) {
    envelope['subId'] = frame.subId;
  }
  if (frame.correlation !== 0n) {
    envelope['correlation'] = Number(frame.correlation);
  }
  if (frame.payload) {
    envelope['payload'] = toJson(schemaFor(frame.type), frame.payload);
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
  const env = raw as Record<string, unknown>;
  const type = TYPES_BY_NAME.get(String(env['type']));
  if (type === undefined) {
    throw new SwpCodecError(`unsupported message type: ${String(env['type'])}`);
  }
  const schema = schemaFor(type);
  return {
    seq: BigInt(typeof env['seq'] === 'number' ? env['seq'] : 0),
    type,
    subId: typeof env['subId'] === 'number' ? env['subId'] : 0,
    correlation: BigInt(typeof env['correlation'] === 'number' ? env['correlation'] : 0),
    payload:
      env['payload'] === undefined ? create(schema) : fromJson(schema, env['payload'] as JsonValue),
  };
}
