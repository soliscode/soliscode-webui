/**
 * SWP protocol package (docs/design/system/08-protocol.md).
 * Generated types in ./gen (buf, never committed); codec in ./codec.
 */

/** Protocol version negotiated in HELLO (`major.minor`, ADR-0015).
 *  1.1: additive subscription message group (M1.7, doc 08 §Subscriptions). */
export const PROTOCOL_VERSION = '1.2';
export const PROTOCOL_VERSION_MAJOR = 1;
export const PROTOCOL_VERSION_MINOR = 2;

/** WebSocket subprotocol tokens (doc 08 §Transport and negotiation). */
export const SUBPROTOCOL_PROTO = 'swp.v1.proto';
export const SUBPROTOCOL_JSON = 'swp.v1.json';
export const SUBPROTOCOL_PROTO_DATA = 'swp.v1.proto.data';

export * from './codec.js';
export * from './gen/soliscode/swp/v1/frame_pb.js';
export * from './gen/soliscode/swp/v1/types_pb.js';
export * from './gen/soliscode/swp/v1/session_pb.js';
export * from './gen/soliscode/swp/v1/subscription_pb.js';
