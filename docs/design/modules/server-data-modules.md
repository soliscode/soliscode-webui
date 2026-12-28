# Module Designs — Server Data Path and Persistence

Transport, plugin SPI, view engine, metadata, repository, audit, plugin host. Layering rules in
[README.md](README.md); SPI modules depend only on `webui-common`
([../system/12-monorepo-layout.md](../system/12-monorepo-layout.md)).

### webui-transport-spi

- **Purpose**: the Internal Bus abstraction — record streams per table, snapshot
  request/response, command request/reply, demand signaling (doc 04 §Internal bus).
- **Key packages**: `com.soliscode.webui.transport.spi` (`Transport`, `RecordStreamConsumer`/
  `Producer`, `SnapshotClient`/`Server`, `CommandChannel` with correlation, `DemandSignal`).
- **Public API vs internal**: all interfaces + value types are API; no implementation code.
- **Dependencies**: `webui-common` only (SPI rule).
- **Testing**: its own unit tests; the behavioral contract suite is `webui-transport-tck`.

### webui-transport-tck

- **Purpose**: the **behavioral contract suite** every transport runs (doc 13): per-key ordering, table-wide
  clear, snapshot-then-delta consistency, demand union, notification fan-out. An ordinary jar since #398 (it was
  `webui-transport-spi`'s test-jar; ADR-0037's amendment).
- **Key packages**: `com.soliscode.webui.test.transport` (`AbstractTransportTck`).
- **Dependencies**: `webui-transport-spi`, `webui-common`, and `junit-jupiter` at COMPILE scope. Add it at
  **test** scope.
- **Testing**: a `ReferenceTransport` that passes it, and six broken ones that it must fail.

### webui-transport-inproc

- **Purpose**: monolith-mode transport — direct bounded queues between plugin host and view
  engine with semantics identical to Kafka.
- **Key packages**: `com.soliscode.webui.transport.inproc` (queue wiring, synchronous snapshot
  handoff, demand as direct callbacks).
- **Public API vs internal**: `InProcTransport` factory is API; queues internal.
- **Dependencies**: `webui-common`, `webui-transport-spi`.
- **Testing**: transport contract suite; used pervasively by integration tests as the SPI
  reference implementation.

### webui-transport-kafka

- **Purpose**: production transport — record topics keyed by record key, request/reply snapshot
  topics (point-in-time with watermark, never compacted — transport-spi.md), command/reply
  topics with correlation ids.
- **Key packages**: `com.soliscode.webui.transport.kafka` (consumer/producer wiring, topic
  naming/partitioning conventions, demand-driven subscription), `..kafka.codec` (bus Protobuf
  encoding from `bus.proto`), `..kafka.health` (lag-based readiness contribution).
- **Public API vs internal**: `KafkaTransport` factory + config record; topic conventions
  documented, client wiring internal. Trace headers propagate per `webui-observability`.
- **Dependencies**: `webui-common`, `webui-transport-spi`, `webui-protocol` (bus encoding),
  `webui-observability`; kafka-clients.
- **Testing**: transport contract suite against Kafka Testcontainers; rebalance/lag scenarios;
  `bus.consume.lag` metric assertions.

### webui-datasource-spi

- **Purpose**: the unified data-source plugin SPI (ADR-0009) — capabilities `SUBSCRIBE`,
  `QUERY`, `COMMAND`. The plugin TCK used to live here; it ships as `webui-datasource-tck` since
  ADR-0037.
- **Key packages**: `com.soliscode.webui.datasource.spi` (`DataSourcePlugin`,
  `Plugin`, `ActionPlugin`, `PluginDescriptor`, `PluginContext` — namespaced metrics, logger, validated config,
  virtual-thread scheduler — `TableSpec`, listeners, callbacks, `HealthStatus`),
  and `..datasource.spi.codec` (helper codecs: source JSON/Avro → `FieldMap`). `Plugin` and
  `ActionPlugin` were in `..plugin.spi` until #355. The TCK's packages are listed on its own card below.
- **Public API vs internal**: everything is API — this is the plugin authors' contract;
  versioned as the **SPI version** declared in plugin manifests.
- **Dependencies**: `webui-common` only (SPI rule). **No JUnit and no test-jar** since ADR-0037 — the
  kit and the JUnit it hands to its consumers both moved out.
- **Testing**: its own unit tests, plus `VirtualThreadSchedulerTest` — which exists because the TCK's
  departure revealed that a *production* support class had been covered only incidentally, through the
  `SimplePluginContext` the kit constructs. Every plugin module must run the TCK (doc 12).

### webui-datasource-tck

- **Purpose**: the reusable conformance kit every plugin module runs (ADR-0037). Its own artifact rather
  than the SPI's test-jar, because a test-jar carries no test-scoped dependencies — so handing JUnit to
  the kit's consumers meant putting it on the SPI's compile scope, where it reached every consumer of the
  SPI's main artifact (#213).
- **Key packages**: `com.soliscode.webui.test.datasource` — `AbstractDataSourcePluginTck`,
  `AbstractActionPluginTck`, and the listener/callback doubles they drive. It was
  `com.soliscode.webui.datasource.spi.tck` until #355, which moved it into a test package for soliscode-parent
  0.1.9's architecture gate (ADR-0037's amendment).
- **Dependencies**: `webui-datasource-spi`, `webui-common`, and **`junit-jupiter` at COMPILE scope** —
  allowed only here and in `webui-transport-tck`, and the reason the `ban-test-frameworks-outside-test-scope`
  enforcer rule can stay absolute everywhere else. Add it at **test** scope; a plain jar defaults to
  compile, and in-repo the enforcer fails the build if you forget.
- **Testing**: four self-tests against conformant reference plugins — `FakeSubscribePlugin`,
  `FakeFullPlugin`, `ScopedOnlyPlugin` (a scoped-only source, the shape #209 showed the kit could not
  run) and `FakeActionPlugin`. A kit with no reference plugin can fail a good implementation and nobody
  finds out until an author does.

### webui-view-engine

- **Purpose**: materialized keyed tables from bus records; incremental virtual-table DAG
  (filter/project-derive/join/aggregate/union via CEL); per-view sort/filter/viewport windowing
  emitting view deltas (doc 06 §Virtual table model, §View evaluation).
- **Key packages**: `com.soliscode.webui.viewengine.table` (materialization, seq gap
  detection, single-writer shards), `..viewengine.ops` (operator implementations + state),
  `..viewengine.expr` (CEL integration, allowlisted functions, type-check),
  `..viewengine.view` (`ViewInstance`: membership → order-statistic-tree sort → viewport;
  tree views), `..viewengine.share` (reference-counted shared evaluation, linger teardown).
- **Public API vs internal**: `ViewEngine`, `ViewInstance` handle, `ViewDeltaListener`,
  `EntitlementFilter` insertion point; operator and index internals are internal.
- **Dependencies**: `webui-common`, `webui-transport-spi` (record consumption),
  `webui-observability`; cel-java.
- **Testing**: jqwik property "any delta interleaving through filter+sort+viewport equals batch
  recomputation"; per-operator state-machine tests; JMH on operators (doc 13).

### webui-metadata

- **Purpose**: Application Definition model, publish-time validation, versioned storage and
  push (doc [../system/07-metadata-schema.md](../system/07-metadata-schema.md)).
- **Key packages**: `com.soliscode.webui.metadata.model` (typed document model; JSON Schema
  binding for `app-definition.schema.json`), `..metadata.validate` (reference/cycle checks,
  CEL expression type-check, plugin-config-schema check, `${...}` placeholder rules),
  `..metadata.service` (`MetadataService`: validate → persist → activate → push; role-filtered
  delivery; version grace period).
- **Public API vs internal**: model + `MetadataService` + `MetadataValidator` are API;
  diff/`METADATA_UPDATE` hint computation internal.
- **Dependencies**: `webui-common`, `webui-repository-spi` (`MetadataRepository`),
  `webui-observability`.
- **Testing**: golden valid/invalid definition fixtures (shared with the example app);
  validator unit tests per rule; round-trip model ↔ JSON.

### webui-repository-spi

- **Purpose**: persistence contracts for durable user/app state (ADR-0010).
- **Key packages**: `com.soliscode.webui.repository.spi` (`WorkspaceRepository`,
  `SettingsRepository`, `ThemeRepository` (user-owned color themes, ADR-0017),
  `MetadataRepository`; owner-scoped access by subject id).
- **Public API vs internal**: interfaces + value types only.
- **Dependencies**: `webui-common` only (SPI rule).
- **Testing**: the contract tests (`Abstract*Contract`) are in `webui-repository-sql`'s test tree.

### webui-repository-sql

- **Purpose**: standard-SQL implementation of the repository SPI — no vendor extensions —
  over Spring JDBC, schema managed by Flyway (doc 06 §Repository SPI).
- **Key packages**: `com.soliscode.webui.repository.sql` (one class per repository),
  `..repository.sql.migration` (Flyway scripts, expand/contract discipline per doc 11).
- **Public API vs internal**: factory + datasource config record; SQL and mappers internal.
- **Dependencies**: `webui-common`, `webui-repository-spi`, `webui-observability`;
  `spring-jdbc` (plain), Flyway.
- **Testing**: full repository contract suite against **both H2 and PostgreSQL**
  (Testcontainers) in `mvn verify` — the standard-SQL guarantee (doc 13).

### webui-audit

- **Purpose**: audit event model, the `AuditSink` SPI, and the MVP SQL sink with bounded async
  batching (doc [../system/10-observability-and-audit.md](../system/10-observability-and-audit.md)).
- **Key packages**: `com.soliscode.webui.audit` (`AuditEvent`, `AuditSink`, enrichment —
  session/user/IP/server time, `sensitive`-field redaction), `..audit.buffer` (bounded async
  batcher; `audit.dropped` overflow counter; synchronous path for security-critical events),
  `..audit.sql` (append-only `audit_event` table, time-partitioned on PostgreSQL, retention).
- **Public API vs internal**: `AuditSink`, `AuditRecorder`, event model are API (sink SPI is
  implementable by Phase-2 Kafka sink); buffer and SQL internals internal.
- **Dependencies**: `webui-common`, `webui-observability`; `spring-jdbc` for the SQL sink.
- **Testing**: overflow observability tests (loss bounded, counted, alerting metric); SQL sink
  against H2 + PostgreSQL; redaction unit tests.

### webui-plugin-host

- **Purpose**: adapter-role runtime — discovers, configures, supervises data-source plugins;
  inbound throttling; snapshot service (doc 04 §Adapter tier).
- **Key packages**: `com.soliscode.webui.pluginhost.load` (`ServiceLoader` discovery from the
  plugin directory, child-first classloader per jar, SPI-version manifest check),
  `..plugin.host.call` (`PluginCall`: installs a plugin's own loader as the context loader for the duration of every call
  into it, and the host's for the callbacks a plugin makes back — ADR-0038),
  `..pluginhost.supervise` (per-source instances, lifecycle, health → `TABLE_STATUS` events,
  failure containment), `..pluginhost.throttle` (per-source token bucket + keyed coalescing
  from metadata `inboundThrottle`), `..pluginhost.snapshot` (snapshot service over the
  transport, adapter-side cache).
- **Public API vs internal**: `PluginHost` lifecycle + config; classloading and supervision
  internals internal.
- **Dependencies**: `webui-common`, `webui-datasource-spi`, `webui-transport-spi`,
  `webui-observability`.
- **Testing**: TCK reference plugin as fixture; crash/misbehaving-plugin containment tests;
  throttle property tests; classloader isolation tests (conflicting shaded deps).
