# 06 — Backend Architecture

## Process model and threading

Both server roles (UI server, adapter server) are Spring Boot 4 applications sharing framework
modules; the **monolith assembly** wires both role's components into one process with the
in-process transport (ADR-0002).

Threading (Java 25):

- **Virtual threads** for request-shaped work: WebSocket handshake/auth, queries, command
  execution in plugins, repository access, metadata operations.
- **Platform-thread event loops** for the hot path: bus consumption, view-engine apply, and the
  conflation/dispatch scheduler run on a small fixed pool (≈ cores) of dedicated threads with
  mechanical-sympathy patterns — single-writer per table shard, bounded MPSC queues between
  stages, no locks on the per-record path.
- Per-connection outbound writer: one logical writer per session (virtual thread parked on its
  flush queue) so a slow client blocks only itself (D3).

## Record model

```java
record RecordKey(String value) {}                 // stable per table (A8)
record TableRecord(String tableId, RecordKey key, long seq, long srcTimestampMicros,
                   FieldMap fields) {}            // FieldMap: columnId -> typed value
sealed interface RecordDelta permits Upsert, Patch, Delete, Clear {}
```

- `seq` is per (table, partition) monotonic, assigned at the adapter; the basis of gap detection.
- `Patch` carries only changed fields — the dominant case for market-style updates; the view
  engine maintains full current rows.
- Schemas are typed (`string, int64, float64, decimal, bool, timestamp, enum, bytes`), declared
  by plugins or metadata; protocol encoding is schema-aware (doc 08).

## Data-source plugin SPI (unified — ADR-0009)

One SPI, capability-based; a plugin declares which capabilities it supports. Full interface
design in `components/backend/plugin-spi.md`; the shape:

```java
public interface DataSourcePlugin {
  PluginDescriptor descriptor();                     // id, capabilities, config schema
  void init(PluginContext ctx);                      // metrics, logging, scheduler, config
  void start(); void stop();
  HealthStatus health();

  // capability: SUBSCRIBE — push keyed records
  Subscription subscribe(TableSpec table, SubscriptionListener listener);
  SnapshotResult snapshot(TableSpec table, SnapshotRequest req);

  // capability: QUERY — on-demand
  QueryCursor query(QuerySpec spec);

  // capability: COMMAND — execute with lifecycle
  void execute(CommandRequest cmd, CommandCallback cb);  // cb.ack/result/reject
}
```

- Plugins are discovered via `ServiceLoader` from plugin jars in a configured directory, each in
  an isolated child-first classloader; instances are created per *source definition* in metadata
  (one plugin class, many configured sources).
- `PluginContext` gives namespaced Micrometer metrics, SLF4J logger, config (validated against
  the plugin's declared schema), and a virtual-thread scheduler. Plugins never create raw threads.
- Failure isolation: listener exceptions and plugin crashes are contained by the host; health
  transitions emit table-status events that flow to clients as staleness.
- **Hot lifecycle and reconciliation** (ADR-0021, target end-state): the host is a
  `MetadataChangeListener`, so `dataSources[]` changes reconcile running sources at runtime (start /
  drain-stop / hot-patch-or-restart the one affected source, never the host — per-source fault
  isolation, ADR-0009); and a new/upgraded
  plugin jar loads into a fresh isolated classloader, runs side by side with the retired version
  during a drain, then the retired classloader is unloaded (metered retirement). No adapter restart;
  rolling restart (O1) is the fallback. Startup-only load is an interim state, not the design.
- **`TRANSFORM` capability** (ADR-0021, Phase 3): a plugin may contribute a keyed-stream operator
  usable in a virtual-table pipeline as `{ "op": "plugin" }` — the hot code escape hatch for the
  closed declarative operator set (R7), hosted on the same lifecycle and determinism rules.
- MVP plugins: **JDBC/SQL** (query + polling-subscribe + command via DML/procedures), **REST**
  (query + command), **Kafka consumer** (subscribe), **Market simulator** (subscribe + command;
  configurable rate for load tests).

## Virtual table model

Virtual tables are metadata-defined (doc 07), evaluated incrementally in the View Engine as a
DAG of keyed-stream operators:

```mermaid
flowchart LR
    SRC["source tables"] --> F["filter"] --> P["project/derive"] --> J["join"] --> A["aggregate"] --> V["published virtual table"]
```

| Operator | Semantics (incremental) |
|----------|--------------------------|
| `filter` | Predicate on fields; emits upsert/delete as rows enter/leave the set |
| `project`/`derive` | Column selection + derived columns via a safe expression language (CEL — Apache 2.0) |
| `join` | MVP: keyed stream-table join (left side stream, right side materialized lookup by key); n-way via chaining |
| `aggregate` | Group-by with incremental aggregates (sum, count, avg running; min/max/last indexed — `last` optionally ordered by a named column, else by arrival); emits group-row updates |
| `union` | Schema-aligned merge of tables |
| `plugin` | (ADR-0021, Phase 3) a `TRANSFORM`-capability plugin operator; hot-loaded, fault-isolated, and held to the same purity rule — the code escape hatch that keeps this declarative set closed (R7) |

- Each operator maintains only the state it needs (join right-side index, aggregate accumulators).
- Virtual tables are **shared**: one evaluation per UI server regardless of subscriber count;
  reference-counted by the Subscription Manager and torn down when demand drops (with linger).
- New virtual tables defined at runtime: Metadata Service validates the definition (schema
  compatibility, expression type-check, cycle check) and the View Engine instantiates on demand.
  Custom operator *logic* beyond the closed declarative set arrives as a hot-loaded `plugin` stage
  (ADR-0021), not by growing this table.
- Determinism rule: operators are pure per-record; wall-clock windows (Phase 2) will be the only
  time-dependent operators.

## View evaluation and windowing

Per client subscription the View Engine maintains a **ViewInstance**:

1. **Membership** — client filter applied over the (virtual) table → keyed membership set.
2. **Order** — server-side sort (multi-column, typed comparators) maintained in an order-statistic
   tree → stable row indices under churn.
3. **Viewport** — client-declared window `[firstRow, lastRow + overscan]`; only rows entering,
   leaving, or changing within the window generate client deltas. Scrolls move the window;
   the engine emits the delta between old and new windows (plus `totalRows` updates).
4. **Tree views** — hierarchy from a metadata-declared parent-key relation; collapsed subtrees
   are excluded from membership; expand state lives in the subscription.

Cost model: membership updates are O(log n) per record; a 100k-row table with a 50-row viewport
costs per-record index maintenance but emits only viewport-relevant deltas — this is what makes
C3 + C5 compatible with R1/R4.

## Conflation and throttling (ADR-0014)

- **Inbound (per source, adapter side)**: token-bucket rate limit + keyed coalescing window
  (configurable per source in metadata, e.g. "max 10 updates/sec/key"). Protects bus and cluster
  (C4).
- **Outbound (per connection, UI-server side)**: per-subscription keyed last-value map + dirty
  set; flushed by the Conflation Scheduler at session cadence (default 100 ms, per-view override
  33–100 ms, i.e. 10–30 Hz per L6; slower effective cadences — 200/500 ms — occur only via the D2
  degradation ladder). Flush merges dirty keys into one `DELTA` frame per subscription.
- **Priority lanes** per connection (D1): `COMMAND/ACK` ≻ session control ≻ snapshot ≻ conflated
  data. Implemented as separate queues drained in strict priority by the writer; data frames are
  size-capped so a snapshot can't starve an ack for more than one frame.
- **Non-conflatable events** (order lifecycle, notifications): bypass last-value conflation,
  delivered in order, batched only.
- **Backpressure**: writer queue depth per session is bounded; on sustained overflow the
  scheduler first halves cadence (D2), then drops the session's resume buffer and declares a gap
  (D4) rather than buffering unboundedly (D3).

## Session and resume

- Session state: identity, entitlements snapshot, subscriptions (spec + last-acked seq per
  subscription), resume buffer (ring of recent outbound data frames, default 30 s / 16 MB cap).
- `RESUME` with valid session token on the same instance → replay from last-acked seq; otherwise
  (expired, evicted, different instance) → `GAP` → client re-subscribes; snapshots flow with
  priority over other data (L9, O3).
- Sessions are server-local by design (no shared session store) — failover correctness comes
  from explicit gap + re-snapshot, not replication (ADR-0002 rationale).

## Command routing

- Commands are metadata-declared resources: id, parameter schema, target source, required role,
  timeout. The router validates, authorizes, audits, stamps `correlationId`, and forwards via
  transport to the adapter owning the target source; routing overhead is measured per L4.
- Lifecycle: `ACK` (accepted for delivery) → `RESULT | REJECT | TIMEOUT`. Adapter-side plugin
  callbacks map onto reply messages; timeouts fire at both router and client for defense in depth.
- Idempotency: client-supplied `correlationId` is unique per session; the router de-duplicates
  retries within a window (at-most-once delivery to the plugin; the plugin/downstream owns
  exactly-once semantics if required).

## Repository SPI (ADR-0010)

```java
public interface WorkspaceRepository { ... }   // workspaces by user
public interface SettingsRepository  { ... }   // cascaded settings values
public interface ThemeRepository     { ... }   // user-owned color themes (ADR-0017)
public interface MetadataRepository  { ... }   // app definitions, versioned
public interface AuditSink           { void write(List<AuditEvent> batch); }
```

- Default implementation: Spring JDBC over **standard SQL** (no vendor extensions; verified by
  running the full repository test suite against both H2 and PostgreSQL in `mvn verify`). Schema managed
  by Flyway.
- `AuditSink` is a separate SPI (may be SQL, may be Kafka→columnar store in Phase 2); writes are
  batched and async with a bounded buffer and an overflow counter (Q4: loss observable, never
  silent), except security-critical events which are written synchronously (doc 10).

## Multi-format support

Wire formats (client edge): Protobuf and JSON per connection (doc 08). Bus encoding: Protobuf
(internal, versioned with the protocol module). Plugin edge: plugins produce typed `FieldMap`s;
format conversion (e.g. source JSON/Avro → FieldMap) is plugin-internal, with helper codecs
provided in `webui-datasource-spi`.
