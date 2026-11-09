# Module Designs — Server Core

Core (non-data-path-SPI) Maven modules. GroupId `com.soliscode.webui`; layering rules in
[README.md](README.md); governing layout in
[../system/12-monorepo-layout.md](../system/12-monorepo-layout.md). All library modules here are
framework-light: plain Spring/`jakarta` APIs, no Boot starters.

### webui-bom

- **Purpose**: `pom`-packaging Bill of Materials pinning all `com.soliscode.webui` artifact
  versions plus the third-party versions the SPIs expose, for external consumers (plugin
  authors, embedders).
- **Key contents**: `dependencyManagement` only; no code.
- **Public API**: the managed version set — additions are minor, removals major.
- **Dependencies**: none.
- **Testing**: CI job resolves a sample consumer POM against the BOM (convergence check).

### webui-common

- **Purpose**: foundation types shared by every module — the record model and the error/id
  vocabulary (doc [../system/06-backend-architecture.md](../system/06-backend-architecture.md)).
- **Key packages**: `com.soliscode.webui.common.record` (`RecordKey`, `TableRecord`, sealed
  `RecordDelta` = `Upsert|Patch|Delete|Clear`), `..common.field` (`FieldMap`: columnId → typed
  value; `FieldType` enum of the 8 scalar types; typed accessors, immutable + builder),
  `..common.id` (namespaced string ids: `TableId`, `ViewId`, `CommandId`, `SourceId`),
  `..common.error` (`ErrorCode` taxonomy mirroring protocol codes, `WebUiException`),
  `..common.util` (bounded MPSC queue, ring buffer — hot-path primitives).
- **Public API vs internal**: everything except `..common.internal` (hot-path collection
  implementations) is API; `FieldMap` is the cross-SPI currency and is frozen per minor version.
- **Dependencies**: none (JDK + `jakarta.annotation` (provided) + `org.jspecify` (compile, for `@Nullable`)).
- **Testing**: JUnit 5; jqwik property tests on `FieldMap` (round-trip, equality) and delta
  algebra (apply(Patch∘Upsert) laws).

### webui-protocol

- **Purpose**: generated SWP Java plus the codec and framing layer ([protocol.md](protocol.md)).
- **Key packages**: `com.soliscode.webui.protocol.v1` (generated), `..protocol.codec`
  (`SwpCodec` with Protobuf and JSON encoders, encoding negotiation values),
  `..protocol.framing` (frame size limits, `seq` bookkeeping helpers), `..protocol.vectors`
  (test-vector runner, test scope).
- **Public API vs internal**: generated messages + `SwpCodec` are API; JSON field-name mapping
  tables are internal.
- **Dependencies**: `webui-common` (FieldMap ↔ wire row conversion).
- **Testing**: shared vector suite (codec + state vectors); fuzz corpus for malformed frames
  (doc 13 §Security: no crash, typed errors).

### webui-session

- **Purpose**: session lifecycle, resume buffers + sequence tracking, and the Subscription
  Manager — the gateway-protocol logic minus the socket (docs 04, 06 §Session and resume).
- **Key packages**: `com.soliscode.webui.session` (`Session`, `SessionManager`, idle/refresh
  policy), `..session.resume` (ring resume buffer — default 30 s/16 MB, seq reconciliation,
  `RESUMED{CONTINUOUS|GAP}` verdicts), `..session.subscription` (`SubscriptionManager`:
  view-subscription → table demand, reference counting, row-count limits, authorization hook).
- **Public API vs internal**: `SessionManager`, `SubscriptionManager`, `SessionListener`;
  buffer internals and demand accounting are internal.
- **Dependencies**: `webui-common`, `webui-protocol`, `webui-security` (token re-validation on
  `TOKEN_REFRESH`), `webui-observability`.
- **Testing**: exhaustive state-machine tests + jqwik property "resume replay equals
  uninterrupted stream" (doc 13).

### webui-gateway

- **Purpose**: WebSocket termination — handshake auth, subprotocol/encoding negotiation,
  per-connection outbound writer with priority lanes.
- **Key packages**: `com.soliscode.webui.gateway` (endpoint via Jakarta WebSocket API,
  `Origin` check, close codes e.g. `4401`), `..gateway.writer` (per-session virtual-thread
  writer, lane queues `command ≻ control ≻ snapshot ≻ data`, backpressure signals to
  conflation), `..gateway.negotiation` (`swp.v1.proto|json`, permessage-deflate policy,
  auxiliary data-socket policy).
- **Public API vs internal**: `GatewayServer` configuration + `FrameSink`/`FrameSource` seams;
  writer/lane implementation internal.
- **Dependencies**: `webui-common`, `webui-protocol`, `webui-session`, `webui-conflation`,
  `webui-security`, `webui-observability`.
- **Testing**: in-memory WebSocket harness (handshake, negotiation, lane-priority assertions);
  protocol fuzzing entry point; Keycloak-backed auth tests live in the assemblies.

### webui-conflation

- **Purpose**: per-connection keyed last-value conflation, priority lanes, adaptive cadence,
  bounded queues (ADR-0014; doc 06 §Conflation).
- **Key packages**: `com.soliscode.webui.conflation` (`ConflationScheduler`, per-subscription
  last-value map + dirty set, cadence clock 33–100 ms per L6), `..conflation.policy` (D1–D4
  degradation: halve cadence → declare gap; non-conflatable event bypass).
- **Public API vs internal**: `ConflationScheduler`, `ConflatedSink`, policy config records;
  map/dirty-set structures internal (single-writer, lock-free).
- **Dependencies**: `webui-common`, `webui-protocol` (emits `DELTA` frame payloads),
  `webui-observability`.
- **Testing**: jqwik "conflation never drops the latest value per key"; overload-phase unit
  tests asserting D2/D4 ordering; JMH microbenchmarks (informational).

### webui-command

- **Purpose**: the Command Router — validate, authorize, audit, correlate, route via transport,
  track ack/result lifecycle within the L4 overhead budget (doc 06 §Command routing).
- **Key packages**: `com.soliscode.webui.command` (`CommandRouter`, lifecycle tracker
  `ACK → RESULT|REJECT|TIMEOUT`, correlation de-duplication window), `..command.validate`
  (param validation against metadata schemas).
- **Public API vs internal**: `CommandRouter`, `CommandLifecycleListener`; timeout wheel and
  dedup store internal.
- **Dependencies**: `webui-common`, `webui-protocol`, `webui-transport-spi` (reply routing),
  `webui-metadata` (command declarations), `webui-security` (role check),
  `webui-observability`.
- **Testing**: lifecycle state machine incl. double-timeout defense; routing-overhead
  measured in JMH; end-to-end in monolith E2E.

### webui-security

- **Purpose**: OIDC token validation, resource-level RBAC, and rate/resource limits
  ([../system/09-security.md](../system/09-security.md)).
- **Key packages**: `com.soliscode.webui.security.oidc` (JWKS-cached validation: signature,
  `iss`/`aud`/`exp`, configurable roles-claim path; Nimbus JOSE), `..security.authz`
  (`Authorizer`: requiredRoles intersection over apps/views/tables/commands;
  `EntitlementFilter` SPI hook — MVP pass-through), `..security.limits` (token buckets per
  session: commands/sec, subscribes/sec, query concurrency, max rows).
- **Public API vs internal**: `TokenValidator`, `Authorizer`, `EntitlementFilter`,
  `RateLimits`; JWKS cache internal.
- **Dependencies**: `webui-common`, `webui-observability`.
- **Testing**: unit with canned JWKS/JWTs; the generated AuthZ matrix test (every
  role × resource × operation) runs here against a metadata fixture; Keycloak Testcontainer
  integration in assemblies.

### webui-observability

- **Purpose**: the canonical observability vocabulary — metric-name constants, tracing helpers,
  log conventions ([../system/10-observability-and-audit.md](../system/10-observability-and-audit.md)).
- **Key packages**: `com.soliscode.webui.observability.metrics` (constant classes mirroring the
  doc-10 catalog: `SwpMetrics` — `swp.sessions.active`, `swp.frames.out`, … ;
  `ViewEngineMetrics`, `BusMetrics`, `AdapterMetrics`, `ClientMetricNames`; tag-name constants
  `lane`, `source`, `topic`), `..observability.tracing` (OTel span helpers; bus-header context
  propagation inject/extract; sampled data-path policy), `..observability.logging` (MDC keys
  `sessionId|userId|subId|correlationId|traceId`; logstash-encoder field conventions;
  `origin=client` tagging helper).
- **Public API vs internal**: all constants + helper facades are API (renaming a metric is a
  breaking change); encoder wiring internal.
- **Dependencies**: `webui-common`; Micrometer + OTel **APIs** only (registries/exporters bound
  in assemblies).
- **Testing**: unit tests assert constants match `docs/design/system/10` catalog (parsed
  fixture) so docs and code cannot drift; tracing propagation round-trip tests.
