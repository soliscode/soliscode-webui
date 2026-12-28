# Module Design — protocol/ (SWP sources and codegen)

The `protocol/swp/` tree is the single source of truth for SWP (doc
[../system/08-protocol.md](../system/08-protocol.md)). Buf generates Java into `webui-protocol`
and TypeScript into `@soliscode/protocol`; generated code is never committed
([../system/12-monorepo-layout.md](../system/12-monorepo-layout.md)).

## File layout and package naming

One proto package, `soliscode.swp.v1`, split into files by message group; the major version is
in the package path so a future `v2` can coexist during a dual-version cycle (ADR-0015).

```
protocol/
└── swp/
    ├── soliscode/swp/v1/
    │   ├── frame.proto          # Frame envelope, MsgType enum, ProtocolVersion constants
    │   ├── types.proto          # FieldValue (8 scalar types), Row, ColumnSchema, ErrorCode
    │   ├── session.proto        # HELLO, WELCOME, RESUME, RESUMED, TOKEN_REFRESH, PING/PONG, BYE, ERROR
    │   ├── subscription.proto   # SUBSCRIBE(+UPDATE/REJECT), SUBSCRIBED, VIEWPORT, SNAPSHOT, DELTA, TABLE_STATUS, UNSUBSCRIBE
    │   ├── query.proto          # QUERY, QUERY_RESULT, QUERY_ERROR, QUERY_CANCEL
    │   ├── command.proto        # COMMAND, COMMAND_ACK/RESULT/REJECT/TIMEOUT
    │   ├── metadata.proto       # METADATA_GET, METADATA, METADATA_UPDATE
    │   ├── workspace.proto      # WS_GET/WS_PUT/WS_LIST/... (resource kind: workspace|setting|theme)
    │   └── telemetry.proto      # NOTIFICATION, ACTION_LOG, CLIENT_METRICS
    └── vectors/                 # shared test-vector suite (below)
```

File options: `java_package = "com.soliscode.webui.protocol.generated.v1"`,
`java_multiple_files = true`. TS module path follows Buf ES defaults under
`client/packages/protocol/src/gen/`. The bus-internal messages (record stream, snapshot,
command envelopes used by `webui-transport-kafka`) live in `soliscode/bus/v1/bus.proto` in the
same tree (`java_package = "com.soliscode.webui.bus.generated.v1"`) — versioned with the protocol
per doc 06 §Multi-format support.

The Java packages have a part named `generated` so that soliscode-parent's coverage gate leaves
the generated classes out (ADR-0051 D4: the parent refuses a module's own JaCoCo `excludes`). The
move from `..protocol.v1` / `..bus.v1` changed only the Java package of the generated classes, not
the wire, so it bumped no `ProtocolVersion`; ADR-0051's Amends section waives the versioning
workflow below for that one change.

## Buf configuration

- `buf.yaml` (repo root): module root `protocol/swp`; `lint: STANDARD` (plus
  `ENUM_ZERO_VALUE_SUFFIX`); `breaking: FILE` category.
- `buf.gen.yaml`: two plugins —
  - `protoc-gen-java` → `server/webui-protocol/target/generated-sources/protobuf`
  - `protoc-gen-es` (Protobuf-ES, ESM) → `client/packages/protocol/src/gen`
- Invocation: Maven `exec`/buf plugin bound to `generate-sources` in `webui-protocol`; pnpm
  script `codegen` in `@soliscode/protocol`. Each build generates before it compiles.
  Both outputs are `.gitignore`d.

## Shared test-vector suite

Location: `protocol/swp/vectors/` — JSON files, executed by JUnit (in `webui-protocol`) and
Vitest (in `@soliscode/protocol`) runners so the two implementations cannot drift (doc 13
§Contract tests).

```
vectors/
├── codec/         # frame encode/decode round-trips: {name, encoding: proto|json, frame, bytesB64?}
└── state/         # frame sequences + expected end state:
                   #   {name, given: [Frame...], expect: {session?, subs?: {subId: {rows, totalRows, stale}}}}
```

- `codec/` vectors pin wire bytes for the Protobuf encoding (base64) and canonical JSON for the
  JSON encoding; both codecs must produce/accept them exactly.
- `state/` vectors drive the session/subscription state machines (resume, gap, snapshot-then-
  delta reconciliation, viewport moves) and assert the resulting store contents.
- Vectors are append-only within a minor version; a vector may be retired only with a major
  protocol bump.

## Versioning workflow (ADR-0015)

1. **Propose** — an MR touching `protocol/swp/**` must update `frame.proto`'s
   `ProtocolVersion` constants and link a design note (system doc 08 section or ADR) describing
   the change and its compatibility class.
2. **Compatibility check** — run `buf breaking --against` the last release tag (by hand: no gate runs it):
   - clean pass + new optional fields/messages ⇒ **minor** bump;
   - breaking report ⇒ requires **major** bump, a `v2` package, and dual-version support
     (server speaks current and previous major through one release cycle, doc 08).
   Within a major, servers support current and previous **minor** — the cross-version matrix
   test (current client vs previous-minor server, and vice versa) gates the MR.
3. **Vectors** — every new/changed message ships codec vectors in the same MR; state vectors
   for any state-machine change.
4. **Release** — protocol artifacts version with the repo release (single version, doc 12), but
   the negotiated `major.minor` protocol version advances only when steps 1–2 say so. Tagging
   `vX.Y.Z` publishes `webui-protocol` (Maven) and `@soliscode/protocol` (npm) from the same
   generated sources.
