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

#### Order-book and trade tables (#294)

`MarketSimulatorPlugin` (the built simulator; the sketch above is the target) serves fixed table ids:
`prices`, `blotter`, `ohlc-bars`, and, for the finance panels (#295–#298), `book` and `trades`.

**One market model per plugin instance.** `book` and `trades` are two projections of one model, so
the ladder's last-trade row, the tape and the book always agree. They agree only when **one source
serves both tables**: each metadata `dataSource` is its own plugin instance. `prices` and `ohlc-bars`
keep their own per-subscription walks. They do not match the book today; moving them onto the model
is a follow-up.

- The model is deterministic in `seed`: the event sequence depends only on the seed, not on when
  anyone subscribes. It ticks at `ticksPerSecond`, `bookEventsPerTick` events per tick, only while a
  `book` or `trades` subscription is open; it pauses when the last one closes and resumes from where
  it stopped.
- Prices are integer multiples of `tickSize`. A symbol's book holds `bookDepth` levels per side,
  contiguous from the best bid down and the best ask up. The spread is at least one tick.
- An event picks a symbol, then either:
  - **a trade**: an aggressor side, and a size taken from the opposite best level. A depleted level
    leaves the book and the next level becomes best. With probability ½ the other side follows by one
    tick, so the mid moves rather than only the spread widening;
  - **a book change**: a level's size and order count are redrawn, never to zero (only a trade
    empties a level).
- A spread wider than one tick is narrowed by a level entering inside it: with probability ⅓ per
  event, and always once it exceeds five ticks. Near the price floor the aggressor is forced to buy, so
  no price reaches zero.

**`book`**: one row per price from the deepest bid to the deepest ask, gap prices included, so a
ladder gets contiguous rows. Key `symbol|price` (key columns `symbol`, `price`).

| Column | Type | Meaning |
|---|---|---|
| `symbol` | string | instrument |
| `price` | decimal | the level's price, a multiple of `tickSize` |
| `bidSize`, `askSize` | int64 | resting size; 0 on the side that has no order at this price |
| `bidOrders`, `askOrders` | int64 | order count; 0 with a zero size |
| `volume` | int64 | traded volume at this price, kept for prices within 10 × `bookDepth` ticks of the mid |
| `last` | bool | true on exactly the row at the last trade's price, when that price is in the book |

A price leaving the window is deleted, and one entering is inserted. Changes are emitted as a
per-symbol diff against the rows already sent, so the stream always equals the model.

**`trades`**: the last `tradeHistory` trades per symbol, as a ring. Key `symbol#slot` (key columns
`symbol`, `slot`), where `slot = (seq − 1) mod tradeHistory`, so the table holds at most
`instrumentCount × tradeHistory` rows and never grows (unlike the blotter before #93).

| Column | Type | Meaning |
|---|---|---|
| `symbol` | string | instrument |
| `slot` | int64 | ring position |
| `seq` | int64 | per-symbol trade sequence, from 1 |
| `time` | int64 | epoch microseconds, wall clock (declared `timestamp` in metadata, as `lastUpdate` is) |
| `price` | decimal | trade price |
| `size` | int64 | traded size |
| `side` | string | aggressor: `BUY` or `SELL` |

A new trade overwrites its slot with a full row (`onRecord`).

**Delivery.** A new subscriber is registered under the model's lock and receives the current rows on
the next tick, never inside `subscribe`. That way a listener that throws on its first row (the TCK's
`listenerExceptionDoesNotBreakTheStream`) cannot fail the subscribe call. Every emission runs under the
lock, so a tick never interleaves with a subscribe or close, and nothing is delivered after `close`
returns. A listener that throws is marked for resync. On the next tick it receives `onClear`, then the
full current rows. Both tables are unscoped, so a clear is allowed (#241 refuses it only on scoped
tables), and a lost delta cannot leave a stale row.

**Not scoped by params.** A pack view may not declare `params` in this release (ADR-0045 D5), so a
one-instrument panel narrows by linking with `resubscribe` on `symbol`, as the candlestick does on
`ohlc-bars`. The tables carry every symbol.

**Config**, validated at `init`:

| Key | Default | Bound |
|---|---|---|
| `bookDepth` | 10 | clamped to [1, 50] |
| `tradeHistory` | 50 | clamped to [1, 1000] |
| `bookEventsPerTick` | 10 | clamped to [1, 1000] |
| `tickSize` | `0.01` | a decimal in (0, 1] that is a multiple of 0.01 (the price scale); anything else **refuses `init`**, since there is no sensible value to clamp a malformed tick to |
