# Module Designs — Spring Boot Assemblies and MVP Plugins

The three assemblies are the **only** modules depending on Spring Boot starters
([../system/12-monorepo-layout.md](../system/12-monorepo-layout.md)). They contain wiring and
configuration only — no domain logic. Plugins depend only on `webui-datasource-spi` (plus `webui-datasource-tck` at test scope for the
conformance kit, ADR-0037).

## Assemblies

Common to all three: Spring Boot 4, virtual threads enabled, config via environment variables +
mounted config trees (doc 11); Micrometer Prometheus registry + OTLP tracing exporter bound
here (libraries use APIs only). Actuator exposure is limited to `/health/live`,
`/health/ready`, `/prometheus` on the internal network (doc 09).

### webui-server-app (UI-server role)

- **Wires**: `webui-gateway`, `webui-session`, `webui-view-engine`, `webui-conflation`,
  `webui-command`, `webui-metadata`, `webui-security`, `webui-repository-sql`, `webui-audit`,
  `webui-transport-kafka`, `webui-observability`. Image `webui-server`.
- **Configuration surface** (prefix `webui.`):
  - `webui.gateway.port`, `webui.gateway.heartbeat-ms=5000`, `webui.gateway.max-frame-bytes`,
    `webui.gateway.aux-data-socket=false`
  - `webui.transport=kafka`, `webui.kafka.bootstrap=${WEBUI_KAFKA_BOOTSTRAP}`
  - `webui.db.url=${WEBUI_DB_URL}`, `webui.db.username=${WEBUI_DB_USER}`,
    `webui.db.password=${WEBUI_DB_PASSWORD}`
  - `webui.oidc.issuer=${WEBUI_OIDC_ISSUER}`, `webui.oidc.audience`,
    `webui.oidc.roles-claim=realm_access.roles`
  - `webui.session.resume-buffer.seconds=30`, `.max-bytes=16777216`,
    `webui.session.idle-timeout`
  - `webui.conflation.default-cadence-ms=100`, `webui.limits.*` (commands/sec, subscribes/sec,
    query concurrency, max subscriptions, max subscribed rows)
- **Health**: `/health/ready` = bus connected ∧ repository reachable ∧ metadata loaded ∧ not
  draining; drain endpoint triggers `BYE{DRAINING}` waves (doc 11 §Rolling upgrades).
- **Testing**: Spring context-load smoke test; security integration (Keycloak Testcontainer);
  it is the server half of the monolith E2E and the load-model target.

### webui-adapter-app (adapter role)

- **Wires**: `webui-plugin-host`, `webui-datasource-spi`, `webui-transport-kafka`,
  `webui-observability`, `webui-audit`
  (plugin command outcomes). Image `webui-adapter`.
- **Configuration surface**: `webui.adapter.group=${WEBUI_ADAPTER_GROUP}` (static source
  assignment, doc 04), `webui.plugins.dir=/opt/webui/plugins` (an image's value, not a code default),
  `webui.adapter.sources[n].tables[m].source-options` (the per-table plugin options — `topic` for the
  Kafka consumer, `query` for SQL; relaxed kebab-case like its `key-columns` sibling, #217),
  `webui.kafka.bootstrap=…`,
  `webui.adapter.sources[n].singleton=true` to opt a source into single-active election across
  the group (default `false` — runs on every member; needs the Kafka transport's lease),
  per-source secrets resolved from env via metadata `${...}` placeholders (doc 07 — secrets
  never in metadata).
- **Health**: `/health/ready` = bus connected ∧ all configured plugins started; per-plugin
  health gauges (`plugin.health{plugin,source}`); active/standby lease state for singleton
  sources exposed as a gauge.
- **Testing**: context smoke; plugin-directory loading E2E with the simulator jar; failover
  test (kill active, standby takes over, `TABLE_STATUS{STALE}` window asserted).

### webui-monolith-app (both roles)

- **Wires**: everything from both apps but with `webui-transport-inproc` and no Kafka; H2 by
  default. Image `webui-monolith`. Used for dev, CI, and small deployments (ADR-0002).
- **Configuration surface**: same keys; `webui.transport=inproc`, `webui.db.url` defaults to
  embedded H2; `webui.plugins.dir` optional — **unset means no discovery**, and when it is set the
  discovered plugins are MERGED with the compiled-in ones rather than replacing them (#206). A
  `pluginId` claimed by both refuses at boot: the bundled set cannot be overridden.
  Also compiles in `webui-datasource-system` (OSHI, demo-system app — active only when the
  bundled metadata declares its source; [demo-system-app](demo-system-app.md), ADR-0024).
- **Health**: union of both readiness conditions minus the bus.
- **Testing**: the **monolith E2E** suite target (headless `tools/loadgen` client: subscribe/
  snapshot/delta, viewport, commands, resume, gap, metadata push — doc 13) and the Playwright
  CI target.

## MVP plugin modules (`server/plugins/`)

Common design: each module implements `DataSourcePlugin`, declares a `PluginDescriptor` with a
JSON config schema (validated by `webui-metadata` at publish and by `PluginContext` at init),
registers via `META-INF/services`, and runs the TCK plus source-specific tests. One plugin
class, many configured sources (doc 06).

**Packaging — shaded plugin jars** (#46): `maven-shade-plugin` bundles each plugin's own third-party
runtime dependencies into an **attached `-plugin`-classified** shaded jar (the discoverable deliverable;
the main jar stays a normal library — the TCK target, and the simulator is also a monolith/adapter compile
dep). The SPI (`webui-datasource-spi`) and `webui-common` are **excluded** from the bundle (`artifactSet`
excludes), supplied by the host. No dependency relocation is needed: the host loads each jar in an isolated
**child-first classloader** (`plugin-host.md` §discovery), so two plugins bundling different versions of the
same library don't collide — the classloader boundary provides the isolation relocation otherwise would.
The one host-read manifest entry is `SolisCode-SPI-Version` (checked against the host's supported range at
load, and cross-checked for equality against the plugin's `PluginDescriptor.spiVersion()`); the plugin id
and version come from the descriptor, not the manifest. A JDBC plugin registers its bundled driver
explicitly (`DriverManager` auto-discovery does not scan an isolated plugin jar).

**Deployment wiring**: the built `*-plugin.jar` artifacts are staged into an adapter/monolith's
`webui.plugins.dir` by the container image build (a distribution assembly of the selected plugin jars); the
host then discovers them at startup via `PluginDiscovery`. `/opt/webui/plugins` is what a container image
**sets**, not what the code defaults to — the code's default is unset, i.e. no discovery, in both apps.

The monolith compiles in the simulator, the system source and the filesystem source, and **also** discovers,
when the property is set: the two sets are merged, bundled first. It is not an either/or, and an earlier
version of this document said it was. Discovery runs as the first thing the backend does, before the
transport and the table feeds exist, so a refusal cannot leak them. Note `PluginDiscovery` matches `*.jar`
non-recursively; the `-plugin` classifier is a build convention, not a load rule.

### webui-plugin-sql

- **Capabilities**: `QUERY` (parameterized SQL), `SUBSCRIBE` (polling with keyed diffing),
  `COMMAND` (DML/stored procedures).
- **Config schema sketch**: `{ jdbcUrl, username, password, table|query, keyColumns[],
  pollIntervalMs, commands: { <commandId>: { statement, paramOrder[] } } }`.
- **Testing**: TCK + PostgreSQL Testcontainer (poll-diff correctness, command round-trip).

### webui-plugin-rest

- **Capabilities**: `QUERY`, `COMMAND`.
- **Config schema sketch**: `{ baseUrl, auth: {type: none|basic|bearer|oauth2, ...},
  queries: { <ref>: { path, method, params→query/body mapping, rowsPointer, keyFields[] } },
  commands: { <commandId>: { path, method, bodyTemplate } }, timeoutMs }`.
- **Testing**: TCK + WireMock (pagination, error mapping to `COMMAND_REJECT`, timeouts).

### webui-plugin-kafka

- **Capabilities**: `SUBSCRIBE` (external Kafka topics → keyed Records).
- **Config schema sketch**: `{ bootstrap, topic, groupId?, format: json|avro,
  keyField|keyFromRecordKey, schema: columns[] | registryUrl, startFrom: latest|earliest }`.
- **Testing**: TCK + Kafka Testcontainer (offsets, rebalance, snapshot from compacted/replayed
  state).

### webui-plugin-simulator

- **Capabilities**: `SUBSCRIBE`, `COMMAND`; the universal test source (doc 13 §Test data).
- **Config schema sketch**: `{ seed, tables: [{id, columns[], keyCardinality, ratePerSec}],
  scenario: [{at|every, action: burst|gap|source-down|rate, args}], commandBehavior:
  {ackDelayMs, rejectRate} }` — deterministic by seed; rates configurable to 500k/sec for
  load tests.
- **Testing**: TCK + determinism tests (same seed ⇒ same stream); scenario-script unit tests.
