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
| `aggregate` | per-group accumulators: sum/count/avg (running), min/max/last (INDEXED — see §Indexed aggregates) | emits a group-row Upsert per input row in the group (not only on an accumulator change), Delete when count→0 |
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

   The value order is a **total order over carrier values**, shared by the sort path and by the
   indexed aggregates (§Indexed aggregates), and it is pinned as:

   **`null` < `NaN` < −Infinity < finite < +Infinity**

   The placement of `NaN` is the load-bearing choice, and it is deliberately NOT
   `Double.compare`'s convention (which ranks `NaN` above everything). `NaN` is the one value that
   is **not a number at all**, so it sorts beside `null`, the other non-value. That matters because
   this ordering feeds ranked windows: a top-N subscription sorts DESCENDING (the pie's
   `sort: [{value, desc}]` is the live example), and `NaN`-as-greatest would let garbage fill the
   window and push valid rows out of it — a no-data chart while real data sat outside the limit.

   **±Infinity, by contrast, stays rankable**, at the natural extremes. An infinity is a
   well-ordered value, not a non-value: `−Infinity < every finite < +Infinity` is what "largest"
   means, and a sort that demoted it would be lying about the data. The consequence is honest and
   worth stating: a source that emits `+Infinity` into a descending window WILL see it rank first,
   because it is first. That is a source-data problem, not an ordering problem — a far narrower
   contract than the blanket finiteness guarantee the chart docs used to carry.

   Against `RowFilters`' treat-non-finite-as-absent rule this is a partial, deliberate alignment:
   both treat `NaN` as absent rather than as a value. They differ in what they can do about it: a
   filter drops the row (fail-closed — a row it cannot compare must not silently match), while a
   sort must place every row it is given. An infinity is compared normally by both.

   Every FINITE comparison is unchanged, so no existing sort result moves. Note what that requires:
   the finite path STAYS on `BigDecimal` (under which `-0.0` compares equal to `0.0`, as today),
   and only the non-finite values are special-cased ahead of it. This closes **#128**: the
   comparator previously converted through `BigDecimal.valueOf(double)`, which THROWS on
   NaN/±Infinity, so a non-finite value on the ingest path killed the sort rather than ordering it.
   The one currently-passing path that moves is the mixed-carrier fallback (a `NaN` against a
   non-number, today compared as the string `"NaN"`).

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
5. **Frame atomicity (#306)** — a client is only ever shown a window the view actually held between
   two operations, never a half-applied one. One operation (an applied record, a filter, sort or
   full-state update, a scroll, an expansion change, a clear, a seed) can emit several deltas
   (`TotalRows`, then Leaves, Enters, Moves, Patches), and the conflation timer can flush between any
   two of them: a filter change from symbol A to symbol B could otherwise show B's total over A's
   rows. So every view operation that can emit more than one delta brackets its whole emission with
   `beginBatch`/`endBatch`, which the SWP seam (`SubSink`) hands to the scheduler as ONE `acceptAll`,
   atomic against a flush. A record change below the viewport emits at most `TotalRows`, one delta,
   and skips the bracket (the hot path stays one `accept`).

   Brackets nest: a reseed (#45) brackets every view's whole diff, and the per-record brackets inside
   it must not close it early. `WindowDiffer` counts depth and opens or closes the sink's bracket only
   at the outermost level, so a sink sees balanced, non-nested pairs.

   **What is guaranteed is the frame**: every `DELTA` frame carries a window the view held, because
   one flush encodes one frame (`ResumableSession.onConflatedFlush`) and the frame-size cap of the
   conflation spec is not implemented. That cap cannot simply keep a batch whole, since `acceptAll`
   boundaries vanish into the conflated per-key state and one operation can exceed the cap alone; it
   needs a multi-frame transaction first (#307).

   How each client consumer reads frames (`rg -n "\.onDelta\(" client/apps client/packages/app-shell/src`):
   `table-view`, `chart-view`, `pack-view`, `bound-toggle`, the param-control choice feed and the dev harness
   hand each frame to a `PanelStore`, which applies every pending frame before it notifies
   (`PanelStore.flush`, once per animation frame), so they render whole frames. `chart-history`
   accumulates a one-shot history load and renders nothing per frame. The record view's subscription
   renders early from the frame's own `totalRows` (whole, from one frame) and takes the row from its
   store on the next animation frame, by design (#260); it can show the new state with the previous
   frame's row value for one frame, never a half-applied frame.

   `ViewFrameAtomicityTest` models a client flushable at every point outside a bracket, and refuses
   a nested `beginBatch`. Each operation must show only its before or after window: filter, sort and
   full-state updates, scrolls, ingest that shifts the window, delete, clear, seed, tree expansion,
   sort, scroll and ingest, and a reseed (exactly one frame). A counting sink pins the hot path: a
   change below the viewport emits one delta with no bracket. Mutations, each red: either view's
   bracket removed, `WindowDiffer` without depth counting, and a bracket on the below-window path.

### Memory accounting and cost model

Every shard tracks an estimated byte size (row count × schema-derived row width + index
overhead factor), rolled up to `view.engine.tables` / `view.engine.memory_bytes` (R3). The
governing cost model (doc 06): membership and order maintenance are O(log n) per record; a
100k-row table with a 50-row viewport pays index maintenance per record but emits only
viewport-relevant deltas — this is what makes C3 + C5 compatible with R1/R4. Operator state is
charged to the virtual table that owns it; the Subscription Manager's teardown (with linger)
frees exclusively-owned DAG nodes.

### Indexed aggregates (#135)

`sum`/`count`/`avg` are maintainable from a running total plus a member count. `last`, `min` and
`max` are not: when the row holding the answer leaves or changes, the answer must come from the
remaining members, so each keeps a **per-group ordered index** of its members. Retraction is
`O(log g)`. The index lives **inside `GroupState`**, so it is discarded with the group when the
last member leaves and can never strand entries.

**`min`/`max`** order by their own `of` column and emit that column's value; `by` is not accepted
for them.

**`last` orders by arrival unless given a column — and the arrival form has a sharp limit.** Each
member carries a monotonic **sequence stamp** from a single per-operator counter (a `long`;
overflow is not reachable at any plausible rate), re-stamped whenever that row is upserted. Note
that the input layer promotes a `Patch` to a full-row update, so a patch to ANY column re-stamps
the member: "last arrived" means *most recently updated row*, even if the update touched nothing
this aggregate reads. That is the intended reading for a live feed.

Its limit: arrival order is defined **only over deltas observed after attach**. A tap seeds a new
consumer by iterating a materialized snapshot whose order is unspecified, and the pipeline is
rebuilt and re-tapped on a metadata reconcile, so after any reseed the arrival-ordered winner is
**unspecified** — it can change for every group with no data change, and the minimal reseed diff
faithfully ships that churn. Arrival ordering is therefore honest only where arrival IS the
meaning (reducing an append-only feed live).

For any value that must survive a reseed — above all the current-value-over-history pattern (#136)
— name an ordering column, **`by: "<column>"`**: the winner is the member with the greatest value
of it, so the data carries its own order and a rebuild reproduces the same answer.
`groupBy: ["core"] + last(of: percent, by: sampleTime)` is #136's shape, and #136 **requires** `by`
rather than merely permitting it. Ties on `by` break by sequence stamp.

**Output type: pass-through, not coercion.** The additive functions declare a numeric carrier up
front because they compute a NEW number. The indexed functions return a value that already exists
in a row, so they emit it **unchanged** and the output column's declared type is the `of` column's
own type. Consequently they are **not restricted to numeric inputs** — `last` of a string status or
of a `timestamp` is as meaningful as of a percentage, and the existing "input is not numeric"
rejection must not fire for them. Two mechanisms this requires, neither of which exists today and both
of which an implementer would otherwise guess:
- The carrier model cannot express it — `AggregateType` has only LONG/DOUBLE/DECIMAL, `AggregateSpec`
  requires a non-null one, and the pipeline publishes that carrier for EVERY aggregate — so an
  indexed spec must carry the `of` column's own `FieldType` and the output schema must publish
  that. Suppressing the numeric-input rejection is necessary but not sufficient.
- "Fails loudly on a carrier mismatch" is a mechanism, not an analogy: `sum` fails because its
  numeric conversion throws, and pass-through converts nothing, so NOTHING throws unless the
  operator is handed the `of` column's `FieldType` and checks the value's carrier on the row path.
  Without that check the outcome is exactly the silent carrier swap on the wire this rule exists to
  prevent.

**Candidate eligibility.** Eligibility is decided by the ORDER key: a member whose ordering value
is a **non-value** — null, absent, or `NaN` (§Order groups those) — is **excluded from the index
entirely** rather than ordered within it, so `firstEntry()` can never hand `min` a non-value. An
infinity is a legitimate extreme and remains a candidate, indexed at its natural position, exactly
as the sort ranks it. If no member of a group is eligible, the aggregate emits no value for that
group, the rule `avg` already applies to an all-null group. Separately, an eligible winner may still have a null `of` (a sample with a valid
timestamp but a missing value): the column is then omitted for that group rather than emitting a
null, and the operator does NOT fall through to the next candidate — the most recent row is the
answer even when that answer is "no value".

**Ordering semantics** reuse the view's existing total order over carrier values (`FieldValues`)
rather than a second, subtly-different one. That class is package-private in the `view` package
while this operator is in `view.vtable`, so sharing costs a **visibility widening within this
module** — deliberately not a move to `common.field`, tempting as that home is: this module carries
the ≥ 0.90 branch gate that the new non-finite branches (and the #128 fix's own cases) need, and
`webui-common` inherits the 0.00 default. Relocating it is a separate cleanup that must bring a
gate override with it.

Sharing forces the #128 fix (see §Order), which is the point: a second comparator would drift. The regression risk is
narrow but not nil: every non-finite value compared against another NUMBER throws today, so those
cases cannot regress, while the mixed-carrier fallback (a `NaN` against a non-number) does compare
today and moves — a malformed-row case, and the one behaviour change to a currently-PASSING path,
so this slice pins it with a test of its own in both directions.

**What a member retains**: its group, its additive contribution (as now), its sequence stamp, and
its previous ordering value — the last of these because the input layer merges a patch into the row
BEFORE the operator sees it, so the pre-patch ordering value is otherwise unrecoverable and the
index entry could not be retracted. Retraction happens on the same remove-then-add path the running
totals already use, before the old group is emitted on a cross-group migration.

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

Indexed aggregates (#135) carry their own obligations — under this module's branch gate each of
these is a case: an ineligible (null/absent) ordering value; an all-null
group; NaN and ±Infinity as ordering values; `by` present and absent; a tie on `by` broken by
sequence; deleting the current winner; a patch that changes ONLY `by`; a cross-group migration with
an index; and `onClear` mid-stream. The existing property oracle compares against the
order-INDEPENDENT net input state, so it cannot express `last`-by-arrival — that needs an
ordered-replay oracle instead. `FieldValues` has no non-finite case at all today; the #128 fix adds
them there.

- Unit: operator algebra property tests — applying a random delta stream incrementally equals
  recomputing from scratch (the golden oracle), per operator and composed DAGs; order-statistic
  tree rank/iterate invariants under fuzzed churn; tree-view expand/collapse vs. oracle.
- Determinism: same input sequence ⇒ identical output sequence per shard (doc 06 determinism rule).
- Coverage gate: ≥ 90% branch on this module (Q2 critical path).
- Perf: JMH benches for apply path; load-model run asserting L1/C5 with 100k-row tables.
