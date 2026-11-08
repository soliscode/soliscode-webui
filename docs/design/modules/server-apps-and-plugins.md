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

- **Capabilities**: `QUERY`, `SNAPSHOT` (a pull table, #318), `COMMAND`. `supportedParams` is
  `ANY_PARAM` (plugin-spi.md), because a table's params are named by its URL in config.
- **Config** (flat keys; with a `baseUrl`, every URL is resolved against it and refused if it leaves
  its origin; with none, a URL is used as written, and only the authority rule below keeps a value from
  choosing the host):
  `baseUrl`, `httpTimeoutMs` (10000), `maxResponseBytes` (10 MiB), `query.<ref>.url`,
  `table.<tableId>.url`, `table.<tableId>.principalParams` (a comma-separated list of param ids),
  `table.<tableId>.emptyOn` (a comma-separated list of statuses read as no rows, #329; none by default),
  `command.<id>.url`, `command.<id>.method` (POST). A table's URL is config rather than its
  `sourceOptions` (doc 07's convention for per-table settings) so that every endpoint the plugin can
  reach is in one namespace beside the `baseUrl` it is checked against. Both come from the same
  document, so this is about where an operator reads them, not about who controls them.
- **Two-tier mode**: the monolith only. The adapter's `AdapterProperties.Table` builds a `TableSpec`
  with no params and a pushed feed, so it cannot declare a pull table at all; the refresh fence for a
  command's `refreshes` across tiers is #328.

**A pull table** (`feed: snapshot`, re-read on `refreshMs`, on invalidation, or on a command's
`refreshes`) is a GET of `table.<tableId>.url`. The body is a JSON array of objects, one row each; a
blank body (a 204) is no rows. Values map as for a query: string, bool, int64 (decimal for an integer
too big for one), float64; a nested object or array as its JSON text; null omitted. A read takes three
steps, in this order:

1. **Stamp.** For each param a placeholder in the URL's *path* consumed, a row lacking the param's
   column gets the scope's value in it. A resource addressed by that value belongs to it, and the column
   is a key column (`TableParams` refuses a param whose column is not), so without this a row of
   `/accounts/{account}/orders` could not even be keyed. A row that carries the column keeps its own
   value: if it disagrees, the host's ingest guard drops it rather than the plugin relabelling it. A
   param that reaches the service only in the query, by a query placeholder or as an *unconsumed* param
   (below), is never stamped, since the service may have ignored it.
2. **Key.** The row's key is its key columns' values in text form (below): one column's text, or, for
   several, each as `<n>:<text>` concatenated, where `n` is the text's `String.length()`, so no two
   distinct tuples share a key.
3. **Check.** A row missing a key column, a duplicate key, a body that is not an array of objects, or a
   non-2xx answer throws, and the host contains the throw as a failed refresh: the table keeps what it
   had. The one exception is a status listed in `table.<tableId>.emptyOn` (#329), read as no rows without
   parsing the body (it is still received, within `maxResponseBytes`), so the host removes what the
   table had: a scoped resource that has been deleted (`/api/runs/{runId}/agents` for a deleted run
   answers 404) then leaves the screen instead of staying on it. It is off by default, so a 404 from a misconfigured path still fails the refresh rather than
   silently emptying the panel, and it is per table. Each entry must be a status in 300–599 (three
   digits, no sign); any other entry refuses every read and `refuseScope`, naming the config key and the
   entry, since ignoring a typo would quietly keep a deleted resource's rows, and a 2xx would discard a
   body the service meant.

   Note what this means for a param that is not stamped (a query placeholder's, or an unconsumed one)
   whose column the rows lack: the column is a key column, so the whole read fails, not row by row.
   A carried param column must map to its declared type: a string param from a JSON string, an int64
   param from a JSON integer. A decimal param's column cannot be carried at all (a JSON integer that fits
   a long maps to int64, a fraction to float64, and `ScopeValues.matches` compares a decimal only with a
   decimal), nor can that of a float64 param whose values are whole numbers; such a param must be path-stamped,
   or declared int64 or string. A column that does not match drops every row at the guard.

At most `maxRows` rows are returned and the rest reported as truncation.

**`{param}` templates**, in table and command URLs, in the path or the query. A placeholder is `{`, a
param id, `}`; any other brace is a config error. It is filled from the scope (a table) or the params (a
command) with the value's **text form**: a string as itself, an int64 or timestamp (epoch micros) as its
decimal digits, a bool as `true` or `false`, a float64 as `Double.toString`, a decimal as plain text
after `stripTrailingZeros`, refused if its precision or the absolute value of its scale exceeds 128
(`ParamValues.MAX_DECIMAL_DIGITS`; a scope decimal already arrives within that bound, a command decimal
is bounded only by its text length, and `1E-999999999` renders to a gigabyte). Bytes have no text form
and are refused. The text is percent-encoded as one segment: every byte but RFC 3986's unreserved
characters, so a value cannot add a segment, a query parameter or a fragment. `""`, `.` and `..` are
refused, and so is a placeholder whose param is absent. A placeholder before the end of an absolute or
network-path (`//host/…`) URL's authority is a config error, and so is a `:` in a relative URL's first
segment (RFC 3986 §4.2; `{s}://{h}/x` is relative as written and absolute once filled), so a value can
never choose the host; the origin check against `baseUrl` runs after expansion as well. A table URL that
is not http(s) once resolved (a relative URL with no `baseUrl`) is refused as having no usable endpoint;
a command's malformed or origin-escaping URL rejects `ENDPOINT_MISCONFIGURED`, before anything is sent. Errors and logs name the table, command and
param id, never the client's value.

- **A table**: a scope param the template does not consume goes on the query string, keyed by its
  param id, joined with `&` if the URL already has a `?`. Before every read the plugin refuses a scope
  whose param the template needs and lacks, whose value is refused, or which names a
  `principalParams` entry whose declared provenance is not `principal` (below); `refuseScope` gives
  the same answer, one reason per kind, so the subscriber is told rather than left waiting. A table
  with no configured URL is refused the same way, and so is one whose `emptyOn` lists an entry that is
  not a status in 300–599.
- **A command**: a missing or refused value is a reject, `INVALID_PARAMS` (the code the framework and
  the system plugin already use) with a field error on that param, before the request is sent. The JSON
  body is unchanged: every param, consumed or not.

**Whose data.** The plugin sends the service no caller identity: a snapshot request carries params, a
filter and a row bound, and a command forwards only the trace headers. So the service cannot tell one
user from another, and a param that selects *whose* data a URL reads has to come from the session.
Since this plugin names no params, the host's entitlement refusal (ADR-0035 §6) never fires for it;
`table.<tableId>.principalParams` restores it per table. Every read, and `refuseScope`, refuses a
listed param whose `TableSpec.Param.provenance()` is not `PRINCIPAL`, so a document that declares one as
`client` gets a table that never fills and says why. A listed id the table does not declare is refused
the same way, naming the config key and the id: a typo must not switch the check off. An operator who lists nothing has made every value
of every client param safe for every role entitled to the table, which is ADR-0035 §6's invariant.

**A command refusal** (non-2xx), when the body is a JSON object, passes through field by field:

- `code`, if a string matching `[A-Za-z0-9_.-]{1,64}`, else `HTTP_<status>`;
- `message`, if a string, else "command rejected by the endpoint";
- `fieldErrors`, or `errors` when that is absent: an array of `{field, message}`, at most 50 entries. An
  entry is skipped unless `field` is a non-blank string of at most 128 characters with no control
  characters, and `message` a string. Skipped entries do not count toward the 50.

Each message, top-level or per field, has control characters replaced by spaces and is cut to 1024
characters. A body that is not a JSON object gives today's `HTTP_<status>` and generic message. The
service is the operator's, so its words are passed on; the plugin bounds their size and shape, and the
host passes a reject through unchanged. Only the status is logged.

- **Testing**: TCK (QUERY, COMMAND, and the snapshot suites over a scoped, templated table) + WireMock
  (types, keys, templates and their hostile values, refusal bodies) + an end-to-end case through the
  real plugin host: a scoped pull table is accepted, read at the templated URL, and re-read on
  invalidation.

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

`MarketSimulatorPlugin` (the built simulator; the sketch above is the target) serves the fixed table
ids `blotter`, `ohlc-bars` and, for the finance panels (#295–#298), `book` and `trades`. Any other id
is served as the prices table, whose id metadata chooses (`prices` in the bundled documents).

**One market model per plugin instance.** `book` and `trades` are two projections of one model. They
share it only when **one source serves both tables**: each metadata `dataSource` is its own plugin
instance. By default `prices` and `ohlc-bars` keep their own per-subscription walks and do not match
the book; with `pricesFromBook` they are projections of the same model (#302, below).

**The two tables converge; they are not atomic together.** Each event's changes are emitted under one
lock, in subscription order, so each table on its own always ends a tick equal to the model (as the
plugin emits it; an `inboundThrottle` on the source delays or, with `coalesce: false`, drops deltas, so
a book source should run unthrottled). But the
host gives each table its own cache, publisher and subscription, and a listener being resynced lags
until the next tick, so a client can briefly see a trade before the book row that marks it `last`, or
the reverse. No panel needs both tables at once (each panel has one subscription), so nothing relies
on cross-table atomicity.

- The model is deterministic in `seed`: the event sequence depends only on the seed, not on when
  anyone subscribes. It models the first `bookInstruments` symbols of the universe (`SIM00000`
  onward), and ticks `ticksPerSecond` times a second (at most 1000, #303), `bookEventsPerTick` events per tick,
  only while one of its tables has a subscriber (`book` or `trades`, and
  with `pricesFromBook` also `prices` and `ohlc-bars`). It pauses the moment the last one closes,
  even mid-tick from inside that subscriber's own callback (the feed rechecks before every event), and
  resumes where it stopped.
- Prices are integer multiples of `tickSize`. A symbol's book holds `bookDepth` levels per side,
  contiguous from the best bid down and the best ask up. The spread is at least one tick.
- An event picks a symbol, then either:
  - **a trade**: an aggressor side, and a size taken from the opposite best level. A depleted level
    leaves the book and the next level becomes best, widening the spread;
  - **a book change**: a level's size and order count are redrawn, never to zero (only a trade
    empties a level).
- A spread wider than one tick is narrowed by a level entering inside it, on a random side: with
  probability ⅓ per event, and always once it exceeds five ticks. That is what moves the mid: a
  depletion widens the spread, and the narrowing closes it from either side. Without the five-tick
  cap, the spread passed five ticks 505 times in 5,000,000 events on seed 1, reaching nine.
- Near the price floor the aggressor is forced to buy, so no price reaches zero.

**One market for every table: `pricesFromBook` (#302).** With `"pricesFromBook": "true"` on a source,
`prices`, `ohlc-bars` and the blotter's market-order fills are projections of the model for the
modelled symbols (the first `bookInstruments`), so a symbol's watchlist price, candle close, last trade
and fill price come from one market. The default is `false`, today's behaviour. The value is read as a
string, trimmed and compared case-insensitively to `true` or `false`; anything else refuses `init`,
including an empty one (an unset `${VAR}` resolves to empty, doc 07), because the SPI's `getBool`
would read a typo as `false`, silently. Default off because turning it on changes the default walk
that `M1SpikeFreshnessTest` (its own 10,000-instrument config) and the determinism tests pin, and
the bundled `demo.json` and `dev-harness.json` run `prices` alone at 5,000 updates a second
(dev-harness puts `ohlc-bars` and `book` on separate sources, so the option would change nothing
there). The market example (`examples/market`) turns it on. A one-source document without it still
serves disagreeing tables, as before.

- **`prices`**, per modelled symbol: `price` is the last trade's price, or before the first trade the
  symbol's start price (its initial best bid, which cannot move before a first trade: the spread
  starts at one tick, and only a trade's depletion widens it); `bidSize` and `askSize` are the sizes
  at the best bid and best ask; `lastUpdate` is the wall clock of the event that last changed the row
  (the same clock read as a trade's `time`; at construction, the construction time). An event that
  changes any of the three sends a patch of the changed columns and `lastUpdate`.
- **`ohlc-bars`**, per modelled symbol: one current bar, aggregated from the model's trades, by each
  trade's own `time` (the model's clock, so bars agree with the tape and a test clock drives them).
  A trade in the bar's bucket patches `high`, `low`, `close` and `volume` (its size added); a trade
  in any other bucket (later, or earlier if the clock stepped back, as today's walk does on `!=`)
  rolls the bar: one patch with the new `barStart` and `open = high = low = close` = its price,
  `volume` = its size. The first bar starts at the model's construction, at the start price with
  volume 0, and is a doji until the first trade. After that a bucket with no trade gets no bar: the
  row stays on its last bar until the next trade. The bar state lives in the feed and updates on
  every event, whoever is subscribed; a subscriber that failed is repaired by its resync (a full row),
  not by the walk's per-subscriber advance-on-success.
- **Market-order fills** (`cmd.order`, not `cmd.limitOrder`, which fills at its price as before), per
  modelled symbol: each fill is priced when it is emitted, at the model's best ask for a `BUY` and
  best bid for a `SELL` (another side as a `BUY`), read under the feed lock; the order row's `price`
  is that price when the order is placed. A fill does not take liquidity from the model: the book is
  not an exchange, and the order is the user's own, not the model's flow. The feed lock is taken
  before the blotter lock, never inside it, so the two locks have one order. A modelled symbol is
  an exact member of the model's symbol set (`SIM5` or `sim00005` from a client is not one, and takes
  the walk). With no feed built yet (nothing subscribed), the fill path builds it; a feed with no
  subscriber does not tick, so fills price at the paused book. After `stop()` it builds none: the fill
  is dropped, as today's `emitFill` drops a fill whose order is gone.
- **Unmodelled symbols** (`SIM` index ≥ `bookInstruments`, or a symbol outside the universe for an
  order) keep the walk: per subscription over those symbols only at `updatesPerTick`, and today's fill
  walk; with every symbol modelled there is no walk task. Modelled symbols update at the model's event
  rate instead.
- **Delivery.** The projections are two more table kinds of `MarketFeed`, emitted in the same pass
  and under the same lock as `book` and `trades`, so at every event boundary a synced subscriber of
  each holds the same last price for the symbol (the convergence of the two tables above, now over
  four). A `prices` or `ohlc-bars` subscription is a feed tap for the modelled symbols plus the walk
  for the rest: the tap is registered FIRST and the walk scheduled last, so a refused tap leaves
  nothing running (the #94 "register last" rule), and both halves are tracked so `stop()` and
  `close()` end both. The two call one listener concurrently, which the SPI allows for different keys
  (`SubscriptionListener`: "calls for the same key must not run concurrently … cross-key is free";
  plugin-spi.md), and their keys are disjoint by construction; every host layer serialises
  (`ThrottlingListener`'s lock, `SourceIngestBridge`'s write lock). Their sync sends every modelled
  row with `onRecord` and no `onClear`: the keys are the fixed symbols, so with an unchanged
  `instrumentCount` a full row replaces any stale one, and a clear would also wipe the walk's rows,
  which the other producer owns. (Shrinking `instrumentCount` leaves the dropped symbols' rows in the
  host cache, as today's walk does.) A subscriber is synced on the next feed tick, as `book` is, so
  its unmodelled rows can arrive first.
- **The model ticks while any of its tables has a subscriber**, and pauses when the last one leaves,
  as before. `init` already checks the model's own budget (`checkBookBudget` runs whether or not the
  option is on); building a projection adds a constant amount of work per event and subscriber. The
  budget covers the model, not the host's handling of four tables' deliveries on the one tick
  thread: that is measured in the implementation, at the budget's maximum with four synced taps.
- **Determinism.** The event sequence is still the seed's. As with `book`, what a subscriber holds
  is the model's state when it synced, so two `prices` subscribers no longer replay the same walk for
  modelled symbols: they see the same market. The walk part stays deterministic per subscriber. A
  modelled symbol's market-order fills follow the model at the moment each is emitted, so they are no
  longer reproducible from the seed (today they are drawn at placement from `seed × 31 + id`);
  unmodelled and out-of-universe symbols keep that walk (`MarketSimulatorBlotterTest` uses `AAPL`).
- **Pinned by:**
  - a `MarketFeedTest` case, on a manual scheduler: at every event boundary, for every modelled
    symbol, `prices.price` = `ohlc.close` = the last trade's price = the price of the book row whose
    `last` is true, and `prices.bidSize`/`askSize` = the best levels' sizes (mutation: feed `prices`
    from the walk → red);
  - a `MarketFeedTest` OHLC case on a manual scheduler and a test clock: the first-bar doji, a trade
    in the bucket (high/low/close/volume), a roll to a later bucket and to an earlier one (the patch
    carries the new `barStart` with `open = high = low = close` and the trade's volume), and no bar
    for a bucket with no trade (mutations: roll only on a later bucket; a roll patch without
    `barStart` → red);
  - a prices counterpart of `aNewSubscriberStartsFromAClearNotOnTopOfStaleRows`: a stale row is
    replaced by the sync's full row, with no clear;
  - TCK subclasses for `prices` and `ohlc-bars` with the option on and `instrumentCount >
    bookInstruments`, so `perKeyDeliveryIsNotConcurrent` and `listenerExceptionDoesNotBreakTheStream`
    run against both producers;
  - plugin tests for the strict boolean, the subscribe order (a refused tap schedules no walk), and a
    market order on a modelled symbol filling at the model's best opposite price;
  - the market example's e2e asserts no cross-table agreement, since each table is conflated
    separately on its way to the browser; the server tests are where agreement is checked.

**`book`**: one row per price from the deepest bid to the deepest ask, gap prices included, so a
ladder gets contiguous rows: at most `2 × bookDepth + 4` rows per symbol between events (104 at the
maximum depth), and one more for an instant mid-event, since an event's inserts are sent before its
deletes (105; pinned by `OrderBookMarketTest`, #295).

| Column | Type | Meaning |
|---|---|---|
| `symbol` | string | instrument |
| `price` | decimal | the level's price, a multiple of `tickSize`, always at scale 2 |
| `bidSize`, `askSize` | int64 | resting size; 0 on the side that has no order at this price |
| `bidOrders`, `askOrders` | int64 | order count; 0 with a zero size |
| `volume` | int64 | traded volume at this price, kept for prices within 10 × `bookDepth` ticks of the mid (pruned at the end of every event, after the spread may narrow) |
| `last` | bool | true on exactly the row at the last trade's price, when that price is in the book |

A price leaving the window is deleted, and one entering is inserted. Changes are emitted as a
per-symbol diff against the rows already sent.

**`trades`**: the last `tradeHistory` trades per symbol, as a ring, where
`slot = (seq − 1) mod tradeHistory`. The table holds at most `bookInstruments × tradeHistory` rows
and never grows (unlike the blotter before #93). A new trade overwrites its slot with a full row
(`onRecord`).

| Column | Type | Meaning |
|---|---|---|
| `symbol` | string | instrument |
| `slot` | int64 | ring position |
| `seq` | int64 | per-symbol trade sequence, from 1 |
| `tradeId` | int64 | plugin-wide trade sequence, from 1, increasing across every symbol: the order to sort by, linked or not (`time` can tie, and `seq` restarts per symbol) |
| `time` | int64 | epoch microseconds, wall clock (declared `timestamp` in metadata, as `lastUpdate` is) |
| `price` | decimal | trade price, at scale 2 |
| `size` | int64 | traded size |
| `side` | string | aggressor: `BUY` or `SELL` |

**Keys** are opaque: clients never parse them, and bind and sort by columns. They are canonical so
that one row has exactly one identity: a book key is `symbol|price` and a trade key is
`symbol#slot`, where `symbol` is the fixed-format `SIM%05d`, `price` is the scale-2
`toPlainString()` (never an exponent, so `1.0` and `1.00` cannot both occur), and `slot` is a decimal
integer. `SIM%05d` is formatted with `Locale.ROOT`: under the default locale, `ar-EG` renders
Arabic-Indic digits, which would change every symbol, key and link.

**Delivery.** A new subscriber is registered under the model's lock and synced on the next tick,
never inside `subscribe`, so a listener that throws on its first callback (the TCK's
`listenerExceptionDoesNotBreakTheStream`) cannot fail the subscribe call. A `book` or `trades` sync is `onClear`, then
every current row, and **every subscriber of those two starts with one**, not only a failed one. The host's cache
outlives a stream and a plugin instance (`SourceRuntime`: "the cache … outlive[s] the plugin
instance"), and an unscoped release evicts nothing. So a new stream can face rows from an earlier one:
book prices the market has since left (the book closed while `trades` kept the model moving), or
trades that a restarted instance's empty ring no longer has. Every emission runs under the lock, so a
tick never interleaves with a subscribe or close, and nothing is delivered after `close` returns,
including a `close` (or the plugin's `stop`) called from inside the subscriber's own callback: the lock
is reentrant, so a closed subscriber is flagged and skipped before every callback, and the delivery
loops iterate a copy of the subscribers, so the removal cannot skip the next one. A
listener that throws is synced again on the next tick, the whole clear-and-image sequence. The image
sends **one row per instrument in turn**, not one instrument's book then the next: the host applies
each callback on its own and its conflation timer can flush a client between any two
(`MaterializedTable`, `ConflationScheduler`), so a client may see any prefix of a sync. Both tables
are unscoped, so a clear is allowed (#241 refuses it only on scoped tables).

**Not scoped by params.** A pack view may not declare `params` in this release (ADR-0045 D5), so a
one-instrument panel narrows by linking with `resubscribe` on `symbol`, as the candlestick does on
`ohlc-bars`. The tables carry every modelled symbol.

**Consumers.** A pack view's rows mode subscribes one window, sorted by one column fixed in its
declaration (`pack-view.ts`, `subscribeSpec`), of at most 10,000 rows (`panel-sdk` `MAX_WINDOW`).
Linking narrows the subscription by `symbol`, but `PanelContext` tells the panel nothing about
whether it is linked (`contract.ts`). So each panel's behaviour must follow from its rows alone:

| Panel | Table | Slots | Sort | Window that holds one symbol | Unlinked |
|---|---|---|---|---|---|
| #295 order book | `book` | `symbol`, `price`, `bidSize`, `askSize` (+ orders) | `price desc` | `2 × bookDepth + 5` (105 at most; the window must hold the mid-event row too) | the panel shows "select an instrument" unless its rows are one symbol's whole book (rule below) |
| #296 depth chart | `book` | `symbol`, `price`, `bidSize`, `askSize` | `price desc` | as above | as above |
| #297 time and sales | `trades` | `tradeId` (bound to the panel's `sequence` slot), `time`, `price`, `size`, `side`, `symbol` | `tradeId desc` (the `sequence` slot) | `tradeHistory` (1,000 at most) | a mixed tape in true order, since `tradeId` is global; each symbol retains only its last `tradeHistory` trades, so a deep window can show a quiet symbol's older trades where a busy symbol's were evicted |
| #298 depth ladder | `book` | `symbol`, `price`, `bidSize`, `askSize`, `volume`, `last` | `price desc` | as the order book | as the order book |

**The book panels' rule:** draw a book only when the window holds **exactly one distinct `symbol`,
the whole subscription fits in it** (`data.total() === data.rows().length`), **and it holds a bid
level and an ask level** (some row with `bidSize > 0` and some with `askSize > 0`); otherwise show
"select an instrument". `total()` is the server's `totalRows` for the whole filtered result
(`PanelStore.total`, set from `delta.totalRows`), not the window's size. Both halves are needed: an
unlinked window sorted by price can hold only the highest-priced symbol's rows (Codex reproduced
this with two instruments, `bookDepth` 50, seed 1), so a distinct-symbol check alone would draw a
fragment of one book as if linked. **When the host applies the plugin's callbacks in the order it
sent them**, which is the monolith's in-process transport with no `inboundThrottle` on the source,
an unlinked book over two or more symbols fails the rule at every point a client can observe. Settled, `total()` exceeds the window or the window holds two symbols. During a
sync (first, resubscribe, or after a listener failure), the interleaved image means every prefix
holds two symbols or is a single row; that first row is a symbol's deepest ask, with no bid, which the
bid-and-ask condition refuses (design round 4 found that one symbol's book sent whole was otherwise
indistinguishable from a single-instrument book); the empty state just after `onClear` has no symbol
and fails too. Between syncs, an event changes only its own symbol's rows, and that symbol keeps at
least one row throughout: its inserts and patches are sent before its deletes, and in any case a best
price moves at most one tick an event, so the old and new windows share a row. `MarketFeedTest.noObservableMultiInstrumentBookLooksLikeOneInstrument`
checks the rule after every delivery across syncs, ticks and a failure, at two instruments (the
tightest case: one vanished symbol would leave exactly one) and four, depth 1 and 5, five seeds each;
it goes red with the sequential sync, and with the bid-and-ask condition dropped.

**A link change is one frame (#306).** The proof above covers the rows the plugin sends under one
filter. Linking re-scopes the view (`pack-view.ts` `onApplyFilter` → `updateFilter`), and the
re-scope emits a new total, Leaves and Enters. Before #306 those went out one by one and a flush
could fall between them. Codex's counterexample was an unlinked window holding only the
highest-priced symbol, then a link to a symbol of nearly the same row count: for a moment the client
held the new total, one wrong symbol and both sides, so the rule passed on the wrong instrument. Every
multi-delta view operation, a re-scope included, now reaches the client as one frame (view-engine.md,
"Frame atomicity"), so a client sees the unlinked window or the linked one, never a mix. Each plugin
callback is still its own operation, so the interleaved sync above is still what keeps the frames
between callbacks safe.

**Two-tier mode does not keep that order.** The transport SPI promises per-key order only
(`RecordHandler`: "cross-key is not"), and Kafka spreads keys over four partitions and applies a
poll's records partition by partition, so a client can see one partition's slice of a sync rather than
a prefix. Measured by emulating the key hash over random two-instrument books: some partition's slice
alone passes the rule in about 6% of states at `bookDepth` 1 or 2, and none of 20,000 at depth 5 or
10. No two-tier UI server exists yet; rows alone cannot close this, which needs link state in
`PanelContext` or an atomic batch in the transport. That is #304. The Kafka transport's `Clear`
assumes a quiescent source, which a sync (clear, then the image at once) is not; that suspected
defect is #305.

**A linked book with no rows** (`total() === 0`: the selected symbol is outside `bookInstruments`,
as most of `demo.json`'s 10,000 are) shows "No order book to show" (the panel's `EMPTY_TEXT`), not
"Select an instrument"; the tape shows "No trades to show".

**One rule, two copies, one fixture.** The rule is written once for the panels, as `bookState` in
`client/packs/finance/src/book-state.ts`, which #295, #296 and #298 all use. The simulator's proof
needs it in Java, so a second copy, `BookStateOracle` (simulator tests), is what
`MarketFeedTest.noObservableMultiInstrumentBookLooksLikeOneInstrument` asks. Both run the same
vector, `metadata/vectors/packs/finance-book-state.json` (`book-state.test.ts` and
`BookStateOracleVectorTest`): the two-instrument sync prefixes, a settled two-instrument window, the
price-sorted fragment, a single-instrument book, an empty result, gap rows, missing sizes and missing
symbols. A change to a clause the vector pins fails one side (#295, which mutated each clause in both
languages; features/packs/finance-order-book.md). With a single modelled instrument
(`bookInstruments` 1), the unlinked window is that instrument's whole book and the panel draws it,
which is correct: there is no other instrument to choose. Each panel pins the reachable
one-symbol-fragment case in its tests.

So the unlinked case needs no link state and no panel-SDK change, and the tape is meaningful mixed.
The panels' issues carry these rules.

**Config**, validated at `init`:

| Key | Default | Bound |
|---|---|---|
| `bookInstruments` | min(`instrumentCount`, 100) | clamped to [1, `instrumentCount`]; the bundled 10,000-instrument configs get a 100-symbol book |
| `bookDepth` | 10 | clamped to [1, 50] |
| `tradeHistory` | 50 | clamped to [1, 1000] |
| `bookEventsPerTick` | 10 | clamped to [1, 1000] |
| `tickSize` | `0.01` | a decimal in (0, 1] that is a multiple of 0.01 (the price scale); anything else **refuses `init`**, since there is no sensible value to clamp a malformed tick to |

Each key is clamped on its own, but the products cost memory and CPU, so three budgets **refuse
`init`** when exceeded:
- retained entries: `bookInstruments × (2 × bookDepth + 4 + tradeHistory + 20 × bookDepth + 1)`
  ≤ 250,000, counting book rows, the trade ring and volume-at-price (kept within 10 × `bookDepth`
  ticks of the mid); the defaults give 27,500. Round 7 found the volume maps uncounted: at depth 50
  with one trade, 2,380 instruments passed while holding 2.38 million volume entries; now 226 do;
- events: `ticksPerSecond × bookEventsPerTick` ≤ 100,000 a second (the defaults give 500);
- row evaluations: events a second × `(2 × bookDepth + 4)` ≤ 600,000, since every event rebuilds and
  diffs its symbol's whole window (the defaults give 12,000). Measured on one thread, saturated, at
  about 1.3 million a second (63,600 events/s at depth 10, 12,800 at depth 50); the events budget
  alone would admit 100,000 events/s at depth 50, which cannot run in real time.

The inputs are clamped ints, so the products are computed in `long` and cannot overflow. A refused
`init` takes the whole source down, as a malformed `tickSize` does: a mis-sized book is an operator
error to fix, not one to run degraded. `ticksPerSecond` itself is clamped to [1, 1000] for every tick
loop, the book's and the walks' (#303): before, the walks took it unbounded, and above 10⁹ their tick
period was zero, which `scheduleAtFixedRate` refuses, so every `prices` and `ohlc-bars` subscribe threw.
