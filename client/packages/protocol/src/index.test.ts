import { describe, expect, it } from 'vitest';

import {
  PROTOCOL_VERSION,
  SUBPROTOCOL_JSON,
  SUBPROTOCOL_PROTO,
  SUBPROTOCOL_PROTO_DATA,
} from './index.js';

// Placeholder suite — the shared codec/state vector runners replace this in M0 step 2
// (docs/design/modules/protocol.md §Shared test-vector suite).
describe('protocol identity', () => {
  it('exposes the negotiated protocol version (ADR-0015 major.minor)', () => {
    expect(PROTOCOL_VERSION).toMatch(/^\d+\.\d+$/);
  });

  it('subprotocol tokens are valid Sec-WebSocket-Protocol tokens (doc 08)', () => {
    // RFC 6455: token chars only — no separators like ';' or whitespace.
    const tokenPattern = /^[!#$%&'*+\-.^_`|~0-9a-zA-Z]+$/;
    for (const token of [SUBPROTOCOL_PROTO, SUBPROTOCOL_JSON, SUBPROTOCOL_PROTO_DATA]) {
      expect(token).toMatch(tokenPattern);
    }
  });
});
