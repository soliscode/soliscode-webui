/**
 * SWP protocol package (docs/design/system/08-protocol.md).
 *
 * Generated message types and the codec arrive with M0 step 2 (buf codegen into src/gen,
 * never committed). This entry exports the negotiated protocol identity only.
 */

/** Protocol version negotiated in HELLO (`major.minor`, ADR-0015). */
export const PROTOCOL_VERSION = '1.0';

/** WebSocket subprotocol tokens (doc 08 §Transport and negotiation). */
export const SUBPROTOCOL_PROTO = 'swp.v1.proto';
export const SUBPROTOCOL_JSON = 'swp.v1.json';
export const SUBPROTOCOL_PROTO_DATA = 'swp.v1.proto.data';
