# ADR-0004 — Protobuf as Default Wire Format, JSON Negotiable per Connection

**Status**: Accepted
**Date**: 2026-06-12

## Context

SWP carries high-rate `DELTA` frames to heavy users at up to 25k/sec logical row updates peak per
user (C5) within tight budgets: ≤ 2 Mbit/s sustained wire bandwidth per heavy user (R4), 10 ms
for encode + socket + decode in the L1 freshness budget, and client CPU ≤ 25% of one core (R2) —
with Protobuf decode running in the SharedWorker, off the window main threads (L3). At the same
time, a requirement is multiple wire formats: a human-readable encoding matters for development,
debugging, and simple clients. Both encodings must stay semantically identical (risk R9, drift),
and everything must be OSI-licensed (A2/Q1).

## Decision

- **Protobuf is the default encoding; JSON is negotiable per connection** via the WebSocket
  subprotocol: the client offers `swp.v1.proto` and `swp.v1.json`, the server selects one
  ([08-protocol](../system/08-protocol.md)). Both encodings carry the same logical message
  catalog; JSON is primarily for development, debugging, and simple clients.
- **A single `.proto` source of truth** lives in `protocol/swp/`; Java and TypeScript artifacts
  are generated via **Buf** into `webui-protocol` and `@soliscode/protocol`
  ([12-monorepo-layout](../system/12-monorepo-layout.md)). Generated code is not committed; CI
  runs codegen before compile.
- The Internal Bus uses the Protobuf encoding internally, versioned with the protocol module.
- `permessage-deflate` is negotiated per connection and disabled for small frames.

## Alternatives considered

- **JSON as the default (Protobuf optional).** Rejected: at C5 rates JSON roughly doubles to
  triples payload size for field-dense `DELTA` patches and costs materially more CPU to parse,
  threatening R4 and R2 simultaneously; numeric fidelity (int64, decimal — see OQ6) needs
  workarounds JSON makes awkward. JSON earns its keep as the debuggable secondary, not the
  default.
- **Custom binary format.** Rejected: a bespoke codec could shave bytes over Protobuf (e.g.
  columnar deltas), but forfeits generated cross-language types, mature tooling, and Protobuf's
  unknown-field forward compatibility that ADR-0015's N±1 interop relies on. The risk and
  maintenance cost (a solo-developer project, A10) far outweigh marginal wire savings already
  inside the R4 budget.
- **Avro / FlatBuffers / CBOR.** Rejected: Avro's schema-resolution model fits the bus better
  than a browser edge; FlatBuffers' zero-copy benefit is lost once rows are projected into panel
  stores; CBOR is schema-less and reintroduces the drift problem. Protobuf has the strongest
  TypeScript + Java generation story under one toolchain (Buf).

## Consequences

**Positive**: one schema, two generated codecs, no hand-maintained type parity; Protobuf's
ignore-unknown-fields default underwrites minor-version protocol compatibility (ADR-0015);
encoding negotiation is invisible to application code — the codec seam is in
`@soliscode/protocol` / `webui-protocol` only.

**Negative**: codegen is a build-order dependency for both toolchains; binary frames are not
human-readable on the wire (mitigated by the JSON subprotocol and logging at the codec seam);
two codecs must be proven equivalent forever.

**Follow-up obligations**: shared cross-encoding test vectors run by both codecs in CI (R9
mitigation, [13-testing-strategy](../system/13-testing-strategy.md)); decide decimal
representation (OQ6: scaled int64 in Protobuf, string in JSON) before the M1 protocol freeze;
protocol version negotiation rules per ADR-0015.
