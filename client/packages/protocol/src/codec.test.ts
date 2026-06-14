import { create, toBinary } from '@bufbuild/protobuf';
import { describe, expect, it } from 'vitest';

import {
  SwpCodecError,
  decodeJson,
  decodeProto,
  encodeJson,
  encodeProto,
  type SwpFrame,
} from './codec.js';
import { FrameSchema, MsgType } from './gen/soliscode/swp/v1/frame_pb.js';
import { PingSchema } from './gen/soliscode/swp/v1/session_pb.js';

// Error-path and envelope-edge coverage beyond the shared vectors —
// mirrors SwpCodecEdgeTest in webui-protocol.
describe('codec edges', () => {
  const ping: SwpFrame = {
    seq: 5n,
    type: MsgType.PING,
    subId: 0,
    correlation: 0n,
    payload: create(PingSchema),
  };

  it('proto decode rejects garbage', () => {
    expect(() => decodeProto(new Uint8Array([1, 2, 3, 4]))).toThrow();
  });

  it('proto decode rejects unknown type', () => {
    const bytes = toBinary(FrameSchema, create(FrameSchema, { seq: 1n, type: 99 as MsgType }));
    expect(() => decodeProto(bytes)).toThrow(SwpCodecError);
  });

  it('json decode rejects malformed text', () => {
    expect(() => decodeJson('{not json')).toThrow(SwpCodecError);
  });

  it('json decode rejects non-objects', () => {
    expect(() => decodeJson('[1,2]')).toThrow(SwpCodecError);
    expect(() => decodeJson('"x"')).toThrow(SwpCodecError);
    expect(() => decodeJson('null')).toThrow(SwpCodecError);
  });

  it('json decode rejects unknown type name', () => {
    expect(() => decodeJson('{"seq":1,"type":"NOPE"}')).toThrow(SwpCodecError);
  });

  it('json decode rejects a bad payload', () => {
    expect(() => decodeJson('{"seq":1,"type":"PING","payload":{"ts":"abc"}}')).toThrow();
  });

  it('encode rejects unsupported type', () => {
    const bad: SwpFrame = { ...ping, type: MsgType.UNSPECIFIED };
    expect(() => encodeProto(bad)).toThrow(SwpCodecError);
    expect(() => encodeJson(bad)).toThrow(SwpCodecError);
  });

  it('missing payload decodes to the default instance with zero envelope fields', () => {
    const decoded = decodeJson('{"seq":3,"type":"PING"}');
    expect(decoded.subId).toBe(0);
    expect(decoded.correlation).toBe(0n);
    expect(encodeJson(decoded)).toBe('{"seq":3,"type":"PING","payload":{}}');
  });

  it('frame without payload encodes with empty payload bytes', () => {
    const frame: SwpFrame = { ...ping, payload: undefined };
    expect(encodeJson(frame)).toBe('{"seq":5,"type":"PING"}');
    const decoded = decodeProto(encodeProto(frame));
    expect(decoded.type).toBe(MsgType.PING);
  });

  it('json encode rejects seq/correlation above 2^53-1', () => {
    expect(() => encodeJson({ ...ping, seq: 2n ** 53n })).toThrow(SwpCodecError);
    expect(() => encodeJson({ ...ping, correlation: 2n ** 53n })).toThrow(SwpCodecError);
    expect(encodeProto({ ...ping, seq: 2n ** 60n }).length).toBeGreaterThan(0); // binary is exact
  });

  it('json decode rejects unsafe or mistyped envelope numbers', () => {
    expect(() => decodeJson('{"seq":9007199254740992,"type":"PING"}')).toThrow(SwpCodecError);
    expect(() => decodeJson('{"seq":-1,"type":"PING"}')).toThrow(SwpCodecError);
    expect(() => decodeJson('{"seq":1.5,"type":"PING"}')).toThrow(SwpCodecError);
    expect(() => decodeJson('{"seq":1,"subId":"3","type":"PING"}')).toThrow(SwpCodecError);
  });

  it('json decode ignores unknown envelope keys (forward compat, ADR-0015)', () => {
    const decoded = decodeJson('{"seq":1,"type":"PING","sub_id":7,"future":true}');
    expect(decoded.subId).toBe(0); // sub_id is not a canonical key — ignored, not routed
  });

  it('encode rejects a payload that does not match the frame type', () => {
    const mismatched: SwpFrame = { ...ping, type: MsgType.HELLO };
    expect(() => encodeProto(mismatched)).toThrow(SwpCodecError);
    expect(() => encodeJson(mismatched)).toThrow(SwpCodecError);
  });

  it('subId carries the full unsigned uint32 range identically through JSON', () => {
    const maxed: SwpFrame = { ...ping, subId: 4294967295 };
    expect(encodeJson(maxed)).toContain('"subId":4294967295');
    expect(decodeJson(encodeJson(maxed)).subId).toBe(4294967295);
    // round-trips through Protobuf too
    expect(decodeProto(encodeProto(maxed)).subId).toBe(4294967295);
  });

  it('rejects subId outside the uint32 range on encode and decode', () => {
    expect(() => encodeJson({ ...ping, subId: 4294967296 })).toThrow(SwpCodecError);
    expect(() => encodeJson({ ...ping, subId: -1 })).toThrow(SwpCodecError);
    expect(() => encodeProto({ ...ping, subId: 1.5 })).toThrow(SwpCodecError);
    expect(() => decodeJson('{"seq":1,"type":"PING","subId":4294967296}')).toThrow(SwpCodecError);
  });

  it('zero subId/correlation are omitted from the JSON envelope; non-zero kept', () => {
    expect(encodeJson(ping)).not.toContain('subId');
    const withIds = encodeJson({ ...ping, subId: 3, correlation: 41n });
    expect(withIds).toContain('"subId":3');
    expect(withIds).toContain('"correlation":41');
  });
});
