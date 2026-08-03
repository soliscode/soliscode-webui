# View Engine

## Module

`webui-view-engine` (depends on `webui-common`, `webui-metadata` model types; consumed by
`webui-session`, feeds `webui-conflation`).

## Responsibility

Maintains materialized keyed tables from bus records, evaluates metadata-defined virtual tables
incrementally as a DAG of keyed-stream operators, and per client subscription maintains a
ViewInstance — membership, server-side sort, viewport windowing, tree hierarchy — emitting only
viewport-relevant view deltas ([06-backend-architecture](../../system/06-backend-architecture.md),
virtual table model and view evaluation).

## Public interface

```java
public interface ViewEngine {
  MaterializedTable materialize(TableDef def, RecordSource src); // source or virtual (DAG)
  Set<String> inputClosure(TableDef def);                        // transitive source tables, for demand
  ViewInstance createView(MaterializedTable t, ViewSpec spec, ViewDeltaSink sink);
}

public interface ViewInstance {
  void updateFilter(FilterExpr f); void updateSort(List<SortKey> s);
  void setViewport(Viewport w);    void setExpanded(RecordKey k, boolean expanded);
  long membershipSize();           // C3 accounting
  // Row queries answered from the order-statistic tree, off the loaded viewport (#53; docs 08 §Queries).
  LocateResult locatePrefix(String col, String prefix, int fromIndex, boolean forward); // type-ahead
  RangeResult  range(String anchorKey, String targetKey, int maxKeys, long maxKeyBytes); // selection span
  void close();
}
```

`locatePrefix` binary-searches the sort tree for the first row whose (string) primary-sort value starts
with a prefix (case-sensitive on the raw value), or `notFound`. `range` resolves two anchor keys to their
ranks and returns the row keys of `[lo, hi]` inclusive in sorted order — index-based, so it answers any
comparable sort. Both fail closed: an unanswerable/absent query returns `notFound`/`unresolved`, and a
`range` span over the count/byte bound returns `truncated` (no keys) so a too-large selection is never
silently partial-selected. Tree (hierarchy) views have no order tree and return the unanswerable defaults.

```java

public interface ViewDeltaSink {   // implemented by the Conflation Scheduler
  void onViewDelta(int subId, ViewDelta d);  // enters/leaves/patches/moves/totalRows
}
```

## Internal design

### Materialized table store — single writer per shard

Tables are partitioned into shards (`hash(recordKey) % shardsPerTable`, aligned with bus
partitions where possible). Each shard is owned by exactly one engine thread from the small
fixed platform-thread pool (≈ cores); a shard is `{open-addressed map RecordKey → RowSlot}`
where `RowSlot` holds the full current row (`Patch` deltas are merged in — plugins may send
changed fields only, the engine keeps whole rows), `seq`, and `srcTimestampMicros`. Inbound
RecordDeltas arrive on bounded MPSC queues, one per engine thread; all mutation of a shard, its
downstream operators, and the ViewInstances pinned to it happens on that thread — **no locks on
the per-record path**. Cross-shard reads (join lookups) use immutable row snapshots published
via release-store.

### Virtual table DAG

At materialization the metadata `pipeline` (doc 07) is compiled into an operator chain; virtual
tables referencing other virtual tables compose into a DAG (cycles already rejected at publish).
Each operator is a pure per-record function over `(delta in) → (deltas out)` plus private state:

| Operator | Incremental state | Notes |
|----------|-------------------|-------|
| `filter` | membership bit per input key | predicate flips emit Upsert/Delete downstream |
| `project`/`derive` | none (stateless) | CEL programs compiled once per instantiation; typed against column schema |
| `join` (stream-table, left-stream) | right-side index `key → row` + reverse index `joinKey → left keys` | left delta ⇒ lookup + emit; right delta ⇒ re-emit affected left rows via reverse index; n-way via chaining |
| `aggregate` | per-group accumulators: sum/count/avg (running), min/max (pair-heap with index for O(log g) retraction), last (seq-stamped) | emits group-row Upsert on accumulator change, Delete when count→0 |
| `union` | per-input key tag | key collisions resolved by input precedence; schema aligned at publish time |

Derived/CEL evaluation uses cel-java with the doc 09 allowlist (no reflection); programs are
compiled and type-checked at instantiation (already checked at publish — this is belt and
braces). Operator output keyed streams are themselves shard-affine: a virtual table whose key
differs from its input's key (aggregate `groupBy`) is re-sharded through the same MPSC mechanism,
preserving single-writer.

### ViewInstance

Per client subscription, pinned to its table's shard set:

1. **Membership** — the client filter evaluated per record; membership set is a key set with a
   generation stamp. The user filter (tables.md T8/T9) is a **structured `FilterSpec`** — an AND of
   per-column clauses, intersected with an optional OR group (`anyOf`) for full-text search across
   searchable columns — compiled by `RowFilters.compile` to a typed `RowFilter` (BigDecimal/long-micros/
   string-set compares) and validated against the table schema — not a free-form expression, so no
   parsing/eval runs on the row path (CEL stays for trusted virtual-table metadata only). Capped
   (clause/value/IN-set limits); an invalid spec is a client error → `SUBSCRIBE_REJECT {INVALID_FILTER}`.
   The Phase 3 `EntitlementFilter` SPI hook (doc 09) sits in this stage (evaluated as
   `entitlement && userFilter`); MVP installs a pass-through.
2. **Order** — an **order-statistic tree** (weight-augmented balanced BST) over
   `(sortKeyTuple, recordKey)` with typed multi-column comparators. The tree maps key → rank and
   rank → key in O(log n), giving stable row indices under churn. Trees are **shared per
   (table, sort-key list)**: views with identical sort share one tree and intersect it with their
   private membership at viewport evaluation; a per-view membership-count augmentation (each
   shared tree node carries per-view presence bits for up to k dense views, falling back to a
   private tree when sharing would cost more than it saves) keeps rank-within-membership O(log n).
3. **Viewport** — window `[first, last+overscan]`. For each record event the engine computes the
   old and new rank; only events whose old or new rank intersects the window produce output:
   *enters* (row + full fields), *leaves* (key), *moves* (index→index within window), in-window
   *patches* (changed fields only), plus `totalRows` whenever membership size changes. A
   `setViewport` (scroll) emits exactly the set difference between old and new windows.
4. **Tree views** — hierarchy from the metadata `parentKey` relation: a children index
   `parentKey → child keys` maintained alongside the table; collapsed subtrees are excluded from
   membership (their descendants don't count toward `totalRows` shown); the expand set lives in
   the subscription, and toggling expansion is a membership batch-update for the subtree
   (computed via the children index, depth-bounded).

### Memory accounting and cost model

Every shard tracks an estimated byte size (row count × schema-derived row width + index
overhead factor), rolled up to `view.engine.tables` / `view.engine.memory_bytes` (R3). The
governing cost model (doc 06): membership and order maintenance are O(log n) per record; a
100k-row table with a 50-row viewport pays index maintenance per record but emits only
viewport-relevant deltas — this is what makes C3 + C5 compatible with R1/R4. Operator state is
charged to the virtual table that owns it; the Subscription Manager's teardown (with linger)
frees exclusively-owned DAG nodes.

## Interactions

Transport SPI (record streams in, per-partition seq for gap detection), Subscription Manager
(materialize/createView lifecycle, input closure, membership size), Conflation Scheduler (sole
consumer of `ViewDeltaSink`), Metadata Service (TableDef/pipeline, runtime virtual-table
instantiation after validation).

## Failure modes

- Seq gap on input: shard marks the table stale, surfaces to the Subscription Manager for
  re-snapshot; downstream virtual tables inherit staleness (`TABLE_STATUS{STALE}` to clients).
- CEL runtime error on a record (e.g. divide by zero): the derived column yields null + a
  rate-limited warn + per-table error counter; the record still flows — one bad field never
  stalls a table.
- Engine queue overflow (D3): bounded MPSC; sustained overflow applies backpressure to the bus
  consumer (pause/resume), never unbounded growth; bus retention covers the pause.
- Pathological shared-tree churn (sort on a hot ticking column): falls back to per-view tree via
  the sharing heuristic; metric exposes fallback count.

## Performance notes

- L1 budget: `view.engine.apply_latency` target ≤ 15 ms p95 (doc 03 budget table).
- C4/C5: per-record path is allocation-light (RowSlot reuse, flyweight deltas); single-writer
  shards avoid coherence traffic at 100k–500k records/sec.
- R3: ≤ 2 GB heap per 50 heavy users — memory gauges + load-test verification at C2/C3 max.
- Sort-tree sharing targets the common case (many users, same blotter sort) to keep per-view
  marginal cost near zero.

## Testing notes

- Unit: operator algebra property tests — applying a random delta stream incrementally equals
  recomputing from scratch (the golden oracle), per operator and composed DAGs; order-statistic
  tree rank/iterate invariants under fuzzed churn; tree-view expand/collapse vs. oracle.
- Determinism: same input sequence ⇒ identical output sequence per shard (doc 06 determinism rule).
- Coverage gate: ≥ 90% branch on this module (Q2 critical path).
- Perf: JMH benches for apply path; load-model run asserting L1/C5 with 100k-row tables.
