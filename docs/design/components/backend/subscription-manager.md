# Subscription Manager

## Module

`webui-session` (no dedicated module in doc 12; the registry is session state). Interfaces into
`webui-view-engine` (ViewInstance lifecycle) and `webui-transport-spi` (demand, snapshots).

## Responsibility

Maps client view subscriptions onto table demand: authorizes `SUBSCRIBE`/`QUERY` against
metadata roles, reference-counts demand toward the Internal Bus, triggers table materialization
(snapshot-then-deltas with sequence reconciliation), enforces row-count limits (C3), and routes
`SUBSCRIBE_UPDATE`/`VIEWPORT` changes to the owning ViewInstance without teardown
([04-system-architecture](../../system/04-system-architecture.md), subscribe flow).

## Public interface

```java
public interface SubscriptionManager {
  void subscribe(SessionHandle s, int subId, SubscribeSpec spec);   // → SUBSCRIBED | SUBSCRIBE_REJECT
  void update(SessionHandle s, int subId, SubscribeUpdate delta);   // filter/sort/expand in place
  void viewport(SessionHandle s, int subId, Viewport window);
  void unsubscribe(SessionHandle s, int subId);
  void query(SessionHandle s, int subId, QueryFrame q);             // routes to plugin QUERY capability
  long subscribedRows(SessionHandle s);                              // C3 accounting
}

record SubscribeSpec(TableRef ref, FilterExpr filter, List<SortKey> sort,
                     Viewport viewport, List<RecordKey> hierarchyExpand, int cadenceMs) {}
```

## Internal design

**Registry.** `(sessionId, subId) → SubscriptionEntry{spec, viewInstance, state}` plus a reverse
index `tableId → demand`. `sub_id` is client-assigned (doc 08); collisions on a live id are a
protocol violation (`ERROR{MALFORMED}`). Entries live on the session's virtual thread; the
registry is a concurrent map — reads on the hot path are lock-free.

**Authorization.** Resolved against the session's entitlements snapshot: the table/view
`requiredRoles` must intersect the session roles (doc 09); empty = any authenticated user.
Client-supplied filters are parsed into the safe CEL model with size/complexity caps before any
engine work. Rejects use the doc 08 codes: `UNAUTHORIZED`, `UNKNOWN_TABLE`, `LIMIT_EXCEEDED`,
`INVALID_FILTER`. Re-checked on `TOKEN_REFRESH` (session-manager.md).

**Demand reference-counting.** Demand is per (tableId) per UI server. First reference on a table
(counting virtual-table inputs transitively through the DAG — the View Engine reports the input
closure) signals demand on the Transport SPI and starts materialization; last release starts a
**linger timer** (default 30 s) before demand is withdrawn and the materialized table and any
exclusively-owned virtual tables are torn down. Linger absorbs panel close/reopen, resume
windows, and drain waves without re-snapshot storms. Suspended sessions hold their references
until the session reaper fires.

**Materialization triggering (snapshot-then-deltas).** On first demand:

1. Subscribe the record stream via the Transport SPI; deltas are staged in a bounded buffer
   (not yet applied).
2. Request a snapshot (adapter snapshot service). The snapshot carries a per-partition
   high-water `seq`.
3. Apply the snapshot to the table shard, then drain staged deltas, discarding those with
   `seq ≤` the snapshot watermark and applying the rest — exactly-once reconciliation per
   (table, partition).
4. If a staged delta reveals a gap above the watermark (missed records), restart from step 2;
   bounded retries, then `TABLE_STATUS{ERROR}`.

Subscriptions arriving on an already-materialized table skip all of this — tables are shared
(doc 06). The client-facing `SNAPSHOT` (viewport rows) is produced by the ViewInstance once the
table is consistent, chunked and size-capped on the SNAPSHOT lane.

**SUBSCRIBE_UPDATE / VIEWPORT.** Both mutate the existing ViewInstance: filter/sort changes
recompute membership/order (the View Engine emits the minimal viewport diff plus `totalRows`);
`hierarchyExpand` toggles update the expand set; `VIEWPORT` moves the window and the engine emits
only the rows entering the new window. No teardown, no re-subscribe, `sub_id` and seq continuity
preserved.

**Row-count limits (C3).** Each ViewInstance reports its membership size; the session sum is
`swp.subscriptions.rows`. A `SUBSCRIBE` that would exceed the per-session cap (policy: heavy-user
default 100k) is rejected `LIMIT_EXCEEDED`; an existing subscription whose membership *grows*
past the cap is not killed — the gauge alarms and new subscriptions are rejected (predictable for
users, visible to operators).

**Queries.** `QUERY` validates and authorizes like `SUBSCRIBE`, acquires the session's
query-concurrency permit, and routes to the plugin `query` capability via the transport; results
stream back as bounded `QUERY_RESULT` pages on the DATA lane, never conflated; `QUERY_CANCEL`
propagates to the cursor.

## Interactions

Session Manager (entitlements, limits, GAP fan-out, suspension), View Engine (ViewInstance
create/update/destroy, input-closure for demand, membership size), Transport SPI (demand,
snapshot, record stream, query routing), Conflation Scheduler (registers each subscription's
delta stream + cadence), Metadata Service (table/view definitions and roles), Audit (subscribe
parameter changes — doc 10).

## Failure modes

- Snapshot unavailable (adapter down): bounded retries with backoff; subscription completes with
  `TABLE_STATUS{STALE|ERROR}` rather than hanging — staleness is explicit (L9 spirit).
- Seq gap detected post-materialization (bus loss, adapter restart): re-run
  snapshot-then-deltas for the affected partitions; clients see `TABLE_STATUS{STALE}` then fresh
  data — never silently wrong rows.
  On the UI server this is `SourceTableFeed` (#331): it reports the table `STALE` from the gap until
  a replacement subscription is installed, then hands back the health the source last reported
  (`LIVE` if none). A failed snapshot resumes the stream from its start, which installs a subscription
  and is not retried. A recovery that installs nothing (the transport refuses the subscription, or the
  recovery executor rejects the stage) is retried from a fresh snapshot after an
  exponential backoff (1 s doubling, capped at 30 s) for as long as the feed is open — unbounded,
  unlike the initial-snapshot retries above, because giving up would leave a table frozen with no
  later event to unfreeze it; the table stays `STALE` meanwhile, so the staleness is explicit.
- Demand-count leak: linger timers and session reaper are the only release paths; an invariant
  checker (debug builds) asserts registry vs. refcount consistency.

## Performance notes

- C3: per-session row gauge + cap enforcement; `swp.subscriptions.active/.rows`.
- L7/L8 (workspace restore): subscriptions on shared tables are O(view) not O(table); snapshot
  lane priority keeps hydration ahead of deltas.
- Staged-delta buffer during materialization is bounded (D3); overflow restarts the snapshot
  (correct, just slower) rather than growing.

## Testing notes

- Unit: reconciliation property test — random interleavings of snapshot watermark vs. staged
  deltas converge to the same table state; refcount/linger state machine.
- Integration: two sessions sharing one table (single materialization observed on the bus);
  authorization matrix vs. metadata roles; C3 rejection; VIEWPORT scroll emits only window diff.
- Chaos: adapter restart mid-subscribe ⇒ STALE → re-snapshot → consistent.
