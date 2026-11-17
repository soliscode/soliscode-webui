# Plugin SPI

## Module

`webui-datasource-spi` (depends only on `webui-common` per the doc 12 module rule; also ships
the plugin TCK as a reusable test kit).

## Responsibility

Defines the capability-based contract (ADR-0009) between the framework and plugins: streaming
subscribe, on-demand query, command execution and action servicing, plus the context services
plugins use instead of owning infrastructure. Everything an adapter can host — JDBC, REST, Kafka,
simulator, and third-party plugins — implements one of these interfaces
([06-backend-architecture](../../system/06-backend-architecture.md), plugin SPI).

Since ADR-0029 §8 (#148) there are **two** SPIs over one lifecycle. A plugin may serve data, service
actions, or both; `Plugin` is what it is either way.

## Public interface

```java
// The host-managed runtime object: identity, lifecycle, and the one command entrypoint.
public interface Plugin {
  PluginDescriptor descriptor();
  void init(PluginContext ctx);                 // before start; ctx is valid until stop returns
  void start();
  void stop();                                  // idempotent; bounded time, host enforces deadline
  HealthStatus health();                        // cheap, non-blocking; host polls
  default void reconfigure(Config cfg) {}       // O7 hot-patch: adopt patchable config keys live, no restart
  default void execute(CommandRequest cmd, CommandCallback cb)            { throw unsupported(); }
}

public interface DataSourcePlugin extends Plugin {
  // capability: SUBSCRIBE
  default Subscription subscribe(TableSpec table, SubscriptionListener l) { throw unsupported(); }
  // ADR-0035: the scoped form. `params` say WHICH DATA EXISTS and must be honoured; `filter` and
  // `maxRows` narrow data that already does and may be ignored. The default delegates above, so a
  // plugin that never heard of params keeps working. Three refusals at reconcile keep that default
  // from becoming a silent full-table read: the host will not start a source whose table uses a param
  // the plugin does not declare in `supportedParams` (ANY_PARAM, #318: any); whose param the plugin calls entitlement-bearing
  // but the document lets a client supply (it must be `provenance: principal`); or whose plugin
  // declares a param and never OVERRODE this method — a descriptor is a claim, and only the override
  // is the capability.
  default Subscription subscribe(TableSpec t, SubscriptionRequest r, SubscriptionListener l) {
      return subscribe(t, l);
  }
  // capability: SNAPSHOT (ADR-0035 §4). A PULL table is driven by the framework, which re-materialises
  // and diffs; the plugin answers this and holds nothing. (It is also how a SUBSCRIBE plugin seeds a
  // late subscriber, which is what the javadoc used to say it was FOR — one method, two callers.)
  default SnapshotResult snapshot(TableSpec table, SnapshotRequest req)   { throw unsupported(); }
  // ADR-0035 slice 9: that scope is no longer open — release what you hold for it. The pull path's
  // equivalent of closing the Subscription a push source returned, and the signal a watching source
  // cannot be written without. Not called for a push scope, nor on a plugin that does not override it.
  default void scopeReleased(TableSpec table, FieldMap params)            { }
  // ADR-0035 slice 8: why this scope cannot be served, asked once at SUBSCRIBE so a refused param is
  // a rejected subscription rather than a table that never fills. ADVISORY: best-effort, deadline-
  // bounded, skipped entirely for a plugin that does not override it, and NEVER a substitute for
  // confining on every read. The answer goes on the wire, so it must not discriminate among failure
  // modes that reveal state outside the source's own bound — one reason per kind of refusal, detail
  // to the log, and never a rendered exception (a FileSystemException's message is the path).
  default Optional<String> refuseScope(TableSpec table, FieldMap params) { return Optional.empty(); }
  // capability: QUERY
  default QueryCursor query(QuerySpec spec)                               { throw unsupported(); }
}

// ADR-0029 §8: services ACTIONS. Implementing it IS the declaration — no capability needed.
public interface ActionPlugin extends Plugin {
  default ActionParams params(ActionParamsRequest req) { return ActionParams.of(Map.of(), Map.of()); }
}
```

**`execute` is on `Plugin`, not on either subinterface.** Command execution is no longer intrinsically
a data-source operation — it is one interaction protocol used by whichever configured instance owns the
command's source. Declaring it on both subinterfaces would give a both-implementing plugin two
inherited defaults with one signature (which does not compile) and, worse, give the host two handlers
to choose between. One method, one dispatch.

**Declaring it is not the same as being eligible for it.** Eligibility is role-specific: a
`DataSourcePlugin` must declare `Capability.COMMAND`; implementing `ActionPlugin` *is* the declaration.
`Capability.COMMAND` therefore means "supports the data-source command path", not "can service UI
actions" — which is the conflation ADR-0029 set out to remove.

**Versions are per interface.** `PluginDescriptor` carries `spiVersion` (data-source) and
`actionSpiVersion` (action); each is null when the plugin does not implement that interface, and a
descriptor claiming neither describes nothing. `capabilities` enumerates interaction shapes *within*
the data-source SPI, so an action-only plugin declares none. The jar states the same versions in its
manifest — `SolisCode-SPI-Version` and `SolisCode-Action-SPI-Version` — and each header is required
**if and only if** the matching `META-INF/services` file is present, so a data-source-only plugin is
untouched and a mis-packaged jar fails at boot rather than at the first request that needs it.

```java

record PluginDescriptor(String pluginId,            // e.g. "soliscode.kafka-consumer"
                        Version pluginVersion,
                        Version spiVersion,         // data-source SPI, or null if it serves no data
                        Set<Capability> capabilities,   // SUBSCRIBE, QUERY, COMMAND — data-source only
                        Set<String> patchableConfigKeys,  // O7: keys adoptable live via reconfigure()
                        Version actionSpiVersion,   // action SPI, or null if it services no actions
                        Set<String> supportedParams,      // ADR-0035 §2: the params it can be scoped by;
                                                          // ANY_PARAM ("*") = named by its config (#318)
                        Set<String> entitlementParams) {  // ADR-0035 §6: ⊆ supportedParams, never "*"
  static final String ANY_PARAM = "*";
  boolean supportsParam(String id);                 // contains(id) || contains(ANY_PARAM)
}

// Hot-patchable config (ADR-0021 / O7): the Plugin Host hot-patches a source whose config change touches
// ONLY keys in patchableConfigKeys (it calls reconfigure(newConfig) on the live instance and remembers the
// value so a later restart re-inits from it); any other config key, or an empty set, restarts the source.
// reconfigure must be non-blocking (like health). Adding the component + the default method is an additive
// SPI minor bump (HostSpi.VERSION 0.1 → 0.2); pre-0.2 plugins still load and never see reconfigure.

public interface PluginContext {                    // one per source instance
  String sourceId();
  Config config();                                  // typed accessors; already schema-validated,
                                                    // ${...} placeholders resolved (doc 07)
  MeterRegistry metrics();                          // namespaced: plugin.<pluginId>.<sourceId>.*
  Logger logger();                                  // SLF4J, correlation fields pre-bound
  Scheduler scheduler();                            // the ONLY way to run work (below)
  void raiseNotification(NotificationEvent e);      // → Notification Service (entitlement-checked there)
  void tableStatus(String tableId, TableStatus s);  // LIVE | STALE | ERROR, propagated to clients
  void invalidate(String tableId, FieldMap params); // ADR-0035 slice 9: "this scope is stale" -- for
                                                    // THIS source's own tables only (routed by sourceId)
}

public interface Scheduler {                        // virtual-thread backed, host-owned
  void execute(Runnable task);
  ScheduledHandle scheduleAtFixedRate(Runnable task, Duration initial, Duration period);
  ScheduledHandle schedule(Runnable task, Duration delay);
}

record TableSpec(String tableId, List<String> keyColumns, TableSchema schema,
                 Map<String,String> sourceOptions,      // from the metadata table's sourceOptions (#217)
                 List<Param> params, Feed feed) {}      // ...or from webui.adapter.sources[].tables[]

public interface SubscriptionListener {            // plugin → host; host assigns seq downstream
  void onRecord(RecordKey key, FieldMap fields);   // upsert (full row)
  void onPatch(RecordKey key, FieldMap changed);   // changed fields only
  void onDelete(RecordKey key);
  void onClear();                                  // table reset; host triggers re-snapshot flow
}
public interface Subscription extends AutoCloseable { void close(); }

record SnapshotRequest(FieldMap params, Optional<FilterExpr> filter, int maxRows) {}
public interface SnapshotResult extends AutoCloseable {
  TableSchema schema();
  Iterator<Map.Entry<RecordKey, FieldMap>> rows();  // streamed; host chunks toward the bus
  boolean truncated();
}

record QuerySpec(String queryRef, FieldMap params, int pageSize) {}
public interface QueryCursor extends AutoCloseable {
  TableSchema schema();
  List<FieldMap> nextPage();                        // empty = done; bounded by pageSize
  void cancel();                                    // must be safe from any thread
}

record CommandRequest(String commandId, UUID routeId, FieldMap params,
                      Map<String,String> traceContext, Duration timeout) {}
public interface CommandCallback {                  // exactly one terminal call
  void ack();                                       // optional, before terminal
  void result(FieldMap payload);                    // the effect is visible to readers (#316)
  void reject(String code, String message, List<FieldError> fieldErrors);
}

record HealthStatus(State state, String detail) { enum State { UP, DEGRADED, DOWN } }
```

## Internal design (contract semantics)

**Capability declaration.** `descriptor().capabilities()` is the truth; the host never invokes
an undeclared capability, and metadata referencing one (e.g. a command targeting a
subscribe-only source) is rejected at publish time. Default methods throw, so partial plugins
stay small.

**Config schema declaration.** The descriptor's JSON Schema validates each `dataSource.config`
block before instantiation; secrets arrive already resolved from environment placeholders —
plugins never see `${...}` syntax and must not log config values marked `secret` in the schema
(the `Config` accessor returns redacting `toString`s).

**Snapshot consistency.** A `snapshot()` result must reflect at least every record the plugin
has already delivered to its `SubscriptionListener` (read-your-own-emits relative to the live
stream — e.g. a JDBC plugin must not snapshot from a replica lagging its own change feed). The
host captures the per-partition high-water `seq` before invoking `snapshot()` and reconciles by
replaying deltas above it (plugin-host.md), so `SnapshotResult` itself carries no sequence
numbers — seq assignment is host-owned. The TCK's reconciliation oracle (below) asserts this
contract.

**Class loading.** The host installs **your** class loader as the thread's context class loader for the
duration of every call it makes into you — including your constructor, the objects you return
(`SnapshotResult` while it is iterated and closed, `Subscription.close()`) and the tasks you submit to
`ctx.scheduler()` (ADR-0038). So a bundled library that resolves a class by name finds your copy, and you
do not have to arrange it. Two limits are yours, not the host's: **resources** are resolved host-first, so
a library that loads a configuration *file* by name still sees the host's; and a **one-shot static
initialiser** that ran before your `init` — `DriverManager`'s driver scan is the one that bites — cannot be
helped by a loader installed later, which is why the bundled SQL plugin loads its driver with an explicit
`Class.forName`. Host code you call back into — a `SubscriptionListener`, a `CommandCallback`,
`ctx.invalidate` — runs under the host's loader, so your loader never leaks into the ingest path.

**Making another plugin's table re-read.** `invalidate` is routed by the calling source's own id and
reaches only that source's tables: table ids are not source-private, so a context that could name any
table would let one plugin drive reads on another's. An action plugin whose command changes what a
data-source plugin's table shows does not call it. The command declares the table in metadata instead
(`"refreshes": ["runs"]`, doc 07 §A command's `refreshes`, #316), and the host re-reads it when the
command's result arrives. Neither plugin knows the other exists; the application author, who wired both
into one document, is the one who knows they are related.

That makes a contract of what `CommandCallback.result` already meant: **a result says the command's
effect is visible to readers.** The host re-reads the named tables the moment it arrives, so a plugin
that answers before it commits, or that only starts work it finishes later, gets a re-read of the old
state and nothing corrects it until the table's cadence. Such a plugin answers when the effect lands,
or, if it serves the table too, calls its own source's `invalidate` then.

**Threading contract.** Plugins create **no raw threads, executors, or timers** — all work runs
via `ctx.scheduler()` (virtual threads, host-owned, instrumented, and drainable at `stop`).
Listener/callback rules: `SubscriptionListener` may be invoked from any scheduler task but calls
for the *same key* must not be concurrent (per-key ordering is the plugin's obligation; the host
serializes downstream anyway but relies on call order for seq assignment). `CommandCallback` is
thread-safe and idempotence-guarded by the host (second terminal call is logged + ignored).
`health()`, `stop()`, `refuseScope()` and `scopeReleased()` may be called concurrently with anything —
including with each other, and including the last two **during or after** `stop()`. For `refuseScope`
that is not a loosening for convenience: the host reads the active instance without the source's monitor
(it cannot take it — the monitor is held across `subscribe`), and the supervisor deactivates before it
schedules the stop, so a reader that captured the instance a moment earlier is already inside. A plugin
that cannot answer once stopped returns empty; the host reads that as "nothing to say" and serves the
subscription. `scopeReleased` is exempt for the same structural reason arrived at from the other end:
the release runs under a lock the host will not hold across plugin code, so it is scheduled, and the
supervisor can deactivate in the gap. The host skips a call whose instance has been replaced; the same-instance window
it cannot close, so a source makes the method idempotent. It may also overlap an in-flight `snapshot`
for that scope, which runs to completion through the release — so a source must not arm per-scope state
inside `snapshot` without re-checking that the scope is still open.

**Error containment.** Exceptions thrown from any SPI method or escaping a scheduler task are
caught by the host: counted, logged with plugin/source tags, and mapped — subscribe-path errors
flip table status toward `STALE`/`ERROR`; command-path errors become `reject(INTERNAL)`;
repeated failures trigger the supervision restart policy (plugin-host.md). A plugin can degrade
its sources; it can never take down the adapter (classloader isolation is fault containment, not
a security sandbox — plugins are operator-installed, trusted artifacts per doc 09).

**A plugin→host call makes the declared version load-bearing.** Everything above is host→plugin, where
forgetting the bump costs nothing — the host simply never calls the new method. `PluginContext.invalidate`
(ADR-0035 slice 9) is the other direction, and a plugin jar does **not** carry the SPI (it is
shade-excluded), so the plugin links the host's copy at runtime. A plugin using new context surface while
declaring an older version satisfies the load policy, loads, and throws `NoSuchMethodError` at the first
call — contained, logged, and invisible. The refusal at load protects an *honest* declaration and nothing
else.

**A plugin whose params come from its config (`ANY_PARAM`, SPI 0.6, #318).** `supportedParams` is read
from the descriptor, and the descriptor is probed at discovery, before `init` and before any source's
config exists. A plugin that serves whatever endpoints an operator configures, such as the REST plugin,
cannot know its param names then. It declares `supportedParams = {ANY_PARAM}` instead, and the host's
*undeclared* refusal (above) passes every param id for it. What the declaration hands over:

- **The plugin owes the check the host can no longer make**, on every read: a read whose scope it cannot
  honour, wholly, throws. The ingest guard (`SourceIngestBridge.outOfScope`) still compares every row's
  param columns with the scope, but it can only catch a column the *source* supplied: a row that carries
  one that disagrees is dropped. A column the *plugin* fills in itself (the REST plugin stamps the
  params its URL path consumed, server-apps-and-plugins.md) is compared against the value the plugin
  copied from the scope, so a stamping mistake relabels rows and nothing drops them. That is why the
  rule for what is stamped is narrow, and why a test pins that a param reaching the service only in
  the query is never stamped. The TCK's `…RowsBelongToTheScopeAskedFor` cases are where a plugin's own build sees
  the rest.
- **The host's entitlement refusal (ADR-0035 §6) cannot fire**, because the plugin names no params, and
  `"*"` in `entitlementParams` is refused by the descriptor's constructor. Such a plugin restores it
  itself where it can: the REST plugin takes a per-table list of entitlement-bearing params in config
  and refuses, on every read, one whose `TableSpec.Param.provenance()` is not `PRINCIPAL`. With no list,
  ADR-0035 §6's invariant is the operator's: every value of a client param must be safe for every role
  entitled to the table.
- **It fails closed on an older host.** The constant is an element of the existing set, not a new record
  component, so the record's canonical constructor is unchanged; a host before 0.6 compares param ids
  against the literal `"*"`, matches none, and refuses the source. (A plugin declaring 0.6 does not load
  there anyway; this is the case of a left-behind declaration.) A scope param id must match `MetadataIds`'
  identifier shape (`TableParams`), so no real param is named `*`.

**SPI versioning.** The SPI carries its own semantic version, declared in the plugin jar
manifest (`SolisCode-SPI-Version`, doc 12) and in the descriptor. Host policy: a plugin built
against SPI `major.minor` loads on any host with the same major and `>=` minor. Additive
evolution uses default methods and new optional record components; breaking changes bump the
major and ship with one dual-support release cycle (ADR-0015 pattern). (The action SPI's 1.0.0, #355, shipped
without one, as a recorded exception: ADR-0029's last amendment.) Note what that policy does
**not** do: a plugin that uses newer surface while still declaring the older version loads anyway
and no test fails, so keeping a plugin's declared version in step with what it was built against is
a convention, not a gate.

## Plugin TCK (outline)

A reusable JUnit kit — **`webui-datasource-tck`, its own artifact since ADR-0037** (it was the
`webui-datasource-spi` test-jar; a test-jar cannot carry the JUnit its consumers need without leaking it
to everyone who depends on the SPI) — that every plugin module runs (doc 12). Add it at **test** scope and
JUnit comes with it. It is compiled
against Jupiter 6 and uses only the common `jupiter.api` surface, so 5.9+ runs it too (a version you pin
yourself wins — nearest definition):

1. **Descriptor**: id format, capabilities non-empty, config schema valid + rejects bad config.
2. **Lifecycle**: init→start→stop idempotence; stop within deadline; no scheduler leaks; no raw
   threads created (asserted via thread-factory interception).
3. **Subscribe** (if declared): listener call ordering per key; snapshot ⊕ subsequent deltas
   converge to the same state as a late snapshot (the reconciliation oracle); `onClear` behavior.
   The kit calls the **scoped** overload, because that is the one the host calls
   (`SourceRuntime`) — a plugin that overrides only the scoped form, as a parameterised source is
   meant to, was unrunnable until #209. The scope comes from a `scopeParams()` hook, defaulting to
   empty. Since **#210** it also asserts that the rows **come back scoped**:
   `subscribedRowsBelongToTheScopeAskedFor` and `snapshotRowsBelongToTheScopeAskedFor` check every
   delivered row against the scope asked for with the host's own `ScopeValues.matches`, re-keyed from
   param ids to row columns the way `SourceRuntime.byColumn` does. Both skip on an empty
   `scopeParams()`, and both **require at least one row** — a delete-only stream or an empty scope would
   otherwise satisfy the loop while asserting nothing. This is diagnostics, not containment: a source
   that ignores its params is already refused row-by-row at ingest
   (`SourceIngestBridge.outOfScope`), so what the kit adds is that the author learns it from a red test
   rather than from a short panel.
   **Snapshot** (if `providesSnapshot()`): rows are full rows, carry every key column, and are unique
   per key — asked with `scopeParams()`, and **not** gated on SUBSCRIBE, so a pull-only source is
   covered. The liveness companion (a snapshot after deliveries is non-empty) *is* gated on SUBSCRIBE,
   structurally: it streams the data it asserts on.
4. **Query** (if declared): paging exhaustion, page-size bound, cancel mid-stream releases
   resources.
5. **Command** (if declared): exactly-one-terminal property under concurrent completion attempts;
   timeout honored; fieldErrors mapping.
6. **Containment**: a listener that throws does not break subsequent deliveries; health reflects
   induced backend failure.
7. **Scope refusal** (if overridden): the answer is **total** — every scope produces a value rather
   than a throw — and it is **non-discriminating**: two scopes refused for reasons that differ only
   in state outside the source's bound yield the *same* string. The second is asserted by equality
   between two refusals, not by matching either against a pattern, because the leak this pins is a
   difference and only a comparison can see one. Plugins that do not override it are exempt by
   construction: the default answers empty and the host never asks.

`AbstractActionPluginTck` is the action-SPI counterpart (ADR-0029 §8), and a plugin implementing both
runs both suites. It pins what the host relies on and cannot check per call: that `params` **answers**
rather than throws, that an answer is a result or a failure and never an incoherent mixture, that
asking twice asks the same question, and that the answer's collections are immutable.

The TCK runs against the in-proc transport in monolith wiring, so passing it means the plugin
behaves identically in production two-tier mode.

## Interactions

Plugin Host (lifecycle, supervision, scheduler provision, seq assignment, throttle —
plugin-host.md), Metadata Service (source/table/command definitions referencing plugins),
Notification Service (`raiseNotification`), Transport SPI (indirectly — plugins never touch the
bus).

## Failure modes

Covered by containment above; the SPI's own failure design is "plugins fail loudly into the
host, never quietly into the data" — a plugin cannot emit a record the host doesn't sequence,
and cannot complete a command twice.

## Performance notes

- Adapter ingest budget (L1: 10 ms adapter hop) means `onRecord` must be cheap on the plugin
  side; heavy normalization belongs in scheduler tasks before emit, and helper codecs in this
  module (FieldMap builders, JSON/Avro converters per doc 06 multi-format note) are
  allocation-conscious.
- C4: per-source inbound throttling is host-side; plugins should still honor `sourceOptions`
  hints to avoid producing work the throttle discards.

## Testing notes

The TCK *is* the testing strategy for implementors; **the TCK module** tests the TCK against
reference good/bad plugin doubles (a conformant fake and a deliberately misbehaving one), plus
version-compatibility loading tests (manifest matrix).
