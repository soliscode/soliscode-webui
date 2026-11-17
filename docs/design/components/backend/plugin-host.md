# Plugin Host

## Module

`webui-plugin-host` (adapter role; depends on `webui-datasource-spi`, `webui-transport-spi`,
`webui-metadata` model, `webui-common`; assembled in `webui-adapter-app` and
`webui-monolith-app`).

## Responsibility

Runs data-source plugins on the Adapter Server: discovers plugin jars, instantiates one plugin
instance per *source definition* in metadata, supervises lifecycle and health, contains
failures, throttles inbound updates before the Internal Bus, serves snapshots, assigns sequence
numbers, and arbitrates active/standby for singleton sources within an `adapterGroup`
([04-system-architecture](../../system/04-system-architecture.md), adapter tier).

## Public interface

```java
public interface PluginHost {
  void loadPlugins(Path pluginDir);                       // discovery, no instantiation; REPLACES the registry
  boolean hasPlugin(String pluginId);                     // registered here (bundled or discovered), running or not; #327
  SourceHandle startSource(DataSourceDef def);            // metadata-driven instantiation
  void stopSource(String sourceId);
  ReconcileResult reconcile(Collection<SourceDefinition> desired);  // O7: add / hot-patch / restart / remove
  Collection<SourceStatus> status();                      // for /health/ready and metrics
}

public interface SourceHandle {
  String sourceId(); SupervisionState state();
  void demand(Set<String> tableIds);                      // from Transport demand signaling
  void demandScopes(Set<TableScope> scopes);              // ADR-0035: demand WITH params
}

enum SupervisionState { NEW, STARTING, RUNNING, DEGRADED, RESTARTING, FAILED, STANDBY }
```

## Internal design

**Discovery.** Each shaded plugin jar in the configured directory gets an isolated
**child-first classloader** (plugin classes win over host classes except for the SPI package,
`…datasource.spi`, which holds `Plugin`, `DataSourcePlugin` and `ActionPlugin` (ADR-0029's #355
amendment), and `webui-common`, which are parent-pinned so SPI types are shared; an unpinned copy of `ActionPlugin` bundled by a badly shaded jar would make
`instanceof ActionPlugin` false for a plugin that plainly is one).

**SLF4J is the host's when the host has it (#263).** A plugin's `META-INF/services/` lookups see only its
own jar, so a plugin bundling `slf4j-api` (Kafka for kafka-clients, the system plugin for OSHI) used its
own `LoggerFactory`, found no provider, and logged to the no-op logger whenever it was loaded from the
plugin directory. Each loader therefore decides ONCE, for slf4j-api's four packages together (`org.slf4j`,
`.event`, `.helpers`, `.spi`; not the `org.slf4j.` prefix, which also names `bridge`, `simple` and other
artifacts a plugin may bundle): if the host can load `org.slf4j.LoggerFactory`, every class in them comes
strictly from the host, provider and all; otherwise every one comes from the plugin, as before. Never per
class — an API split across two loaders fails at link time. `MDC` is then shared too: a value either side
puts on a thread shows in the other's log lines. It is not a pin: a host built on `webui-plugin-host` alone has no SLF4J, and a
pin would turn a plugin's silent logging there into `NoClassDefFoundError`. A plugin may keep bundling
the API; the host's must be the same major (2.x) for its calls to link.

**The host installs a plugin's own loader as the thread context class loader while plugin code runs**,
and restores the host's for host code a plugin calls back into (ADR-0038). Isolation alone is not enough
for a bundled library that resolves a class *by name* — `ServiceLoader`, a class-typed config default,
`DriverManager` — because by-name resolution asks the context loader, and the host's threads carry the
host's. That is what stopped `soliscode.kafka-consumer` subscribing inside the monolith at all (#221).
The guarantee covers class-by-name resolution and the moment of the call: **resources** are still
host-first (`getResource` is not overridden, and the `getResources` override covers only
`META-INF/services/`), and a one-shot static initialiser that already ran — `DriverManager`'s driver scan
— is past caring, which is why `SqlPlugin` still loads its bundled driver explicitly.

A jar may register
`DataSourcePlugin` providers, `ActionPlugin` providers, or both; each SPI's manifest header
(`SolisCode-SPI-Version` / `SolisCode-Action-SPI-Version`) is checked against that SPI's own host
version (plugin-spi.md) **before any class is touched**, and a header is required if and only if the
matching service file is present. A jar with the pre-#355 action service file
(`META-INF/services/com.soliscode.webui.plugin.spi.ActionPlugin`) is refused first, with a message that
names the rebuild it needs; the generic header/service-file messages would otherwise send the operator
looking for a packaging mistake that is not there.

Providers are then **grouped by class before anything is instantiated**. Service files are per
interface, so a class listed in both would be constructed *twice* by `ServiceLoader` — two objects over
one connection pool, two `init`/`start`/`stop` sequences, and a `stop()` on one leaving the other live.
One class becomes one registry entry however many roles it fills, and the roles are read off the class
rather than from a flag that could disagree with it. Discovery builds a registry `pluginId → factory`;
a duplicate id, whether across jars or from two classes in one jar, fails startup loudly.

A **source is a configured plugin instance**, not necessarily a data source: it is where a plugin gets
its lifecycle, its config and its id — and the id is what a command's `source` names. An action-only
plugin is configured the same way and serves no tables; declaring tables for one is the operator
mistake, and it is refused at configuration rather than as a per-table open failure later.

**Source instantiation.** For each `dataSources[]` entry in the active Application Definition
whose `adapterGroup` matches this instance's group: resolve `${...}` placeholders from the
environment, validate config against the plugin's declared schema, construct a fresh plugin
instance (one plugin class → many sources, one instance per source), build its `PluginContext`
(namespaced metrics, logger, virtual-thread scheduler scoped to the source), then
`init → start`. Table definitions whose `source` matches are registered as the source's
`TableSpec`s; subscriptions toward the plugin are opened lazily on bus demand (`demand()`),
not at start.

Since ADR-0035 the unit of demand is a **scope**, not a table: open streams are keyed by
`TableScope` and each is subscribed with its own params through the widened
`subscribe(TableSpec, SubscriptionRequest, SubscriptionListener)`. A table can be demanded at
several scopes at once — two viewers on two directories — which a per-table stream could not
represent. All scopes of a table share one last-value cache (safe, because §3 requires every param
to be a KEY column, so scopes are disjoint), which is why a snapshot is filtered to the requesting
scope and the last release of a scope evicts its rows. Scope membership is decided by the param
**columns in a row's fields**, never by its `RecordKey` — the key is an opaque plugin-chosen string.

**Runtime reconciliation (O7, ADR-0021).** On metadata activation the host is driven by
`reconcile(desired)` (a `MetadataChangeListener` parses the active definition's group `dataSources[]`
into `SourceDefinition`s and calls it): it diffs the desired set against the running sources and, per
source, **starts** an added source, **drains + stops** a removed one, **hot-patches** a source whose
change touches only `patchableConfigKeys` (`reconfigure()` on the live instance; the context config is
updated so a later restart re-inits from it), or **restarts** just that one source for any other change
(plugin/tables/throttle/singleton, or a non-patchable config key). Each source's action runs on its own
virtual thread and is time-bounded, so a failing or hung plugin is contained to its own source — peers
and the host are undisturbed (`ReconcileResult` reports per-source started/stopped/patched/restarted and
any contained failures). Reconciles serialize so two rapid activations can't race a source's stop→start
(e.g. re-acquiring a singleton lease). A rolling restart remains the always-available fallback (O1).

**Supervision.** A supervisor per source runs the state machine above: health is polled
(default 10 s) via `health()`; `DEGRADED`/`DOWN` and escaped exceptions feed a restart policy —
exponential backoff (1 s → 2 → 4 … cap 60 s), jittered, with a failure budget (default 5
restarts / 10 min) after which the source parks in `FAILED` until operator action or metadata
republish. Every state transition publishes **table-status** events for the source's tables onto
the bus (`LIVE | STALE | ERROR`), which UI servers forward as `TABLE_STATUS` — staleness reaches
panels within the doc 11 bound (< 1 s visible). `stop()` is enforced with a deadline; a hung
stop abandons the instance (its classloader and scheduler are isolated, so leakage is bounded
and metered).

**Sequence assignment.** The host — not the plugin — assigns `seq`, per (table, partition)
monotonic (doc 06 record model), at the point of normalization into `TableRecord`s; this is the
basis for gap detection across the bus and downstream snapshot reconciliation.

**Inbound throttle.** Per source, from metadata `inboundThrottle` (doc 07): a **token bucket**
(rate = `maxUpdatesPerSecPerKey` × active-key estimate, plus an absolute per-source cap) in
front of a **keyed coalescing stage** — a last-value map + dirty set per table (same structure
as the outbound conflation, simpler policy): when the bucket is empty or the per-key rate is
exceeded, updates merge into the pending entry instead of publishing; a drain tick (default
100 ms) flushes coalesced records. With `coalesce: false`, excess updates are *dropped-counted*
(`adapter.throttle.dropped{source}`) — explicit metadata choice, never silent. This protects the
bus and cluster (C4) at the source, before fan-out multiplies cost.

**Snapshot service.** Serves Transport snapshot requests per table. Strategy per capability:
if the plugin implements `snapshot()`, delegate (streaming, chunked toward the bus, size-capped
chunks); otherwise the host maintains a **stream-built cache** — a keyed last-state map fed by
the subscription itself — and serves from it. Either way the host captures the per-partition
high-water `seq` immediately **before** taking the snapshot and attaches it to the response
(the plugin never sees seqs — the host assigns them); UI-server reconciliation replays deltas
above the watermark (subscription-manager.md). This converges because a plugin snapshot must
reflect every record the plugin has already emitted (the snapshot-consistency contract,
plugin-spi.md) and keyed last-value semantics make snapshot rows newer than the watermark
harmless. Snapshot serving runs on virtual threads off the ingest path.

**adapterGroup and active/standby lease.** Instances are assigned a group by configuration;
sources whose definition targets that group are theirs. Naturally-partitioned plugins (Kafka
consumer) run on all group members via consumer groups. Singleton-by-nature sources (a REST
poller) elect one active member via a **bus lease**: a single-partition, delete-retention
`swp.lock` log keyed by sourceId, with the broker `LogAppendTime` of each record as the **logical
election clock** (so a bootstrap replay of the log reaches the identical holder as live tailing —
accept/ignore decisions never use wall time; issue #44). The holder heartbeats a `RENEW` (TTL ~3 ×
heartbeat) and others stay `STANDBY` with the plugin instantiated but not started; the first
`ACQUIRE` against a free/expired lease wins (a bid against a live holder is ignored). On lease
expiry a standby acquires; the **fencing token is the lease epoch = the acquisition record's log
offset + 1** (unique per tenure, monotone), carried in published records' headers so a zombie's
late publishes are discardable. Member ids are process-unique (a per-process UUID, operator-
pinnable) so co-located and cross-process members contend correctly. Failover bound: lease TTL +
start time, within the doc 11 adapter-crash budget. Retention on `swp.lock` is kept well above the
TTL so the current tenure's renewals are always in the window; a fresh bootstrap coinciding with an
active split-brain (a network partition — two members writing `RENEW` within a TTL) is the one
residual, self-healing via re-election and covered by the record-path epoch fence.

## Interactions

Transport SPI (publish records/status, snapshot serving, command delivery to `execute`, demand
signaling in), Plugin SPI (everything plugin-facing), Metadata Service (source/table/command
definitions; re-instantiation on activation of a new version), Command Router (command envelopes
in, replies out), Notification Service (forwarding `raiseNotification`).

## Failure modes

- Plugin crash/exception: contained per plugin-spi.md; supervisor restarts with backoff;
  tables stale-marked throughout — UI servers re-snapshot on recovery via seq gap detection.
- Adapter process crash: group peer takes over (consumer group / lease); doc 11 failure table.
- Bad metadata config (schema-invalid after env resolution): source enters `FAILED` at
  instantiation with a publish-visible error; other sources unaffected.
- Source backend flapping: restart budget prevents hot-looping; `FAILED` is sticky and alarmed.

## Performance notes

- L1 budget: adapter ingest + normalize ≤ 10 ms — normalization and seq assignment are on the
  ingest path; throttle/coalesce drain is timer-driven and allocation-light.
- C4: throttle holds cluster inbound to 100k/s normal, 500k/s peak; per-source counters
  `bus.records.in{source}`, `adapter.throttle.dropped/.coalesced{source}`.
- `adapter.ingest_latency{source}` timer; `plugin.health{plugin,source}` gauge.

## Testing notes

- Unit: classloader isolation (same class name, different jars), supervision state machine with
  fake clocks, throttle token/coalesce math, lease acquire/renew/fence property tests.
- Integration: TCK-passing simulator plugin under kill/restart chaos — assert stale propagation,
  seq continuity or gap, snapshot watermark correctness; two-member group lease failover timing.
- Load: simulator at C4 peak through throttle to a real Kafka transport (Testcontainers).
