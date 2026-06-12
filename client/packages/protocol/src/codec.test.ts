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

  it('zero subId/correlation are omitted from the JSON envelope; non-zero kept', () => {
    expect(encodeJson(ping)).not.toContain('subId');
    const withIds = encodeJson({ ...ping, subId: 3, correlation: 41n });
    expect(withIds).toContain('"subId":3');
    expect(withIds).toContain('"correlation":41');
  });
});
