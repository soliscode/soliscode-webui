# Data Layer

**Package**: `@soliscode/data`.

> **Status (#48):** the `@soliscode/data` package now exists and owns the `CommandTracker` (moved out of
> `@soliscode/connection` per the Codex M5.19 design review, #19 — forms depend on data, not connection
> directly). The `PanelStore`s and the rAF `FrameScheduler` still ship from `@soliscode/connection` for
> now; migrating them here (their React hooks in a `react/` subtree, per the arch layering) is a follow-up.

## Responsibility

The streaming-data state domain: per-panel `PanelStore`s that hold viewport rows and apply
RecordDeltas outside React, the single per-window rAF flush scheduler, the `CommandTracker`
command lifecycle, and series buffers for charts. This is the layer that lets the data plane
bypass React (doc 05 layering rule) while exposing narrow bindings to renderers.

## Public interface

```ts
class PanelStore {
  constructor(channel: SubscriptionChannel, schema: ColumnSchema[]);
  readonly totalRows: number;
  getRow(key: RowKey): Row | undefined;
  rowAt(viewIndex: number): Row | undefined;          // server-sorted position
  subscribe(listener: (change: ChangeSet) => void): Unsubscribe;  // post-flush, per frame
  bindViewport(binding: ViewportBinding): Unsubscribe; // imperative renderers (grid)
  series(binding: SeriesBinding): { buffer: SeriesBuffer; dispose: Unsubscribe }; // charts; per-feed teardown
  status(): 'live' | 'gap_recovering';                 // the store's data-epoch health (see below)
  onStatusChange(cb: () => void): Unsubscribe;         // enter/leave gap_recovering
  beginResnapshot(): void; commitResnapshot(): void;   // arm on the worker re-SUBSCRIBE, swap on its echo
  dispose(): void;
}
// Two status axes: the store's `status()` is the data-epoch health (`live` | `gap_recovering`); the
// server SOURCE health (LIVE | STALE{ageMs} | ERROR) is a separate stream on
// `SubscriptionChannel.onStatus`. A consumer overlays them (recovery takes precedence).

interface ViewportBinding {
  onRangeChange(first: number, last: number, total: number): void; // structure changed
  onRowMoved(key: RowKey, from: number, to: number): void;
  onCells(key: RowKey, changedFields: ReadonlySet<string>): void;  // patch hot path
  onStatus(s: SubStatus): void;
}

interface ChangeSet { upserted: RowKey[]; patched: RowKey[]; deleted: RowKey[];
                      moved: boolean; totalRows: number; freshnessTs: number; }

function useViewportRows(store: PanelStore, range?: Range): Row[];  // low-rate React consumers

class CommandTracker {
  submit(ref: string, params: unknown, opts?: { timeoutMs?: number }): CommandHandle;
}
interface CommandHandle {
  readonly correlation: number;
  readonly state: CommandState; // 'sent'|'acked'|'result'|'reject'|'timeout'
  onChange(cb: (s: CommandState, detail?: CommandDetail) => void): Unsubscribe;
  // detail carries COMMAND_RESULT payload or COMMAND_REJECT {code, message, field_errors[]}
}
```

## Internal design

**Keyed row map.** `Map<RowKey, Row>` for the viewport + overscan only (never the full table —
C3 rows stay server-side), plus an order array `keys: RowKey[]` indexed by position-in-viewport
and `firstIndex` anchoring it in the server-sorted view. Rows are plain objects with a
monotonically bumped `rev` for cheap change detection. Memory is bounded by viewport+overscan
regardless of `total_rows` (R1).

**Delta application algorithm.** `DELTA` carries server row indices (positions in the
server-sorted view, doc 08) so the client never sorts:

1. `deletes[{key}]` — remove from map; splice from order array if present.
2. `upserts[{index, key, fields}]` — full row at a position: insert/replace in map; splice into
   order array at `index - firstIndex` (rows pushed past the overscan edge are evicted).
3. `patches[{index, key, changed_fields}]` — merge fields into the existing row, record the
   changed-field set for cell-level updates; if the row is unknown (race with viewport move),
   treat as upsert of a partial row and flag it for snapshot reconciliation.
4. `moves[]` — relocate keys whose sort position changed within the viewport (splice old→new).
5. Update `totalRows`, `freshnessTs`.

Deltas are not applied on arrival: they append to a **pending queue**, and application happens
inside the flush so listeners observe one coalesced `ChangeSet` per frame. Queued patches for the
same key coalesce (union of changed fields, last value wins) — application is O(delta) and
allocation-light.

**Re-snapshot epoch swap (GAP recovery).** When the worker re-SUBSCRIBES a stream after a gap
(`RESUMED{GAP}`) or a non-resumed reconnect — and ONLY then (never on first connect or a user resort,
which keep their epoch) — it posts the window an internal `resnapshot` signal (not an SWP wire frame).
The store `beginResnapshot()`s: it discards any unflushed pre-gap deltas and enters `gap_recovering`,
but keeps the current rows rendered (no clear yet). The fresh `SUBSCRIBED` echo then drives
`commitResnapshot()`, which schedules the swap so it runs even if the new snapshot is empty (otherwise
an emptied table would strand stale rows — the L9 silent-staleness defect). The swap happens inside one
flush: clear the row map + reset `totalRows` + `clear()` every live `SeriesBuffer` (no points cross the
epoch boundary — charts.md), THEN apply the new-epoch deltas, THEN notify — so listeners transition
old-epoch → new-epoch atomically, never seeing an empty or mixed-epoch frame. (A multi-frame chunked
snapshot swaps on its first chunk and fills progressively; a true per-chunk "swap on done" would need a
SNAPSHOT_DONE wire frame — a follow-up.)

**rAF flush scheduler.** One `FrameScheduler` per window (`createFrameScheduler`, shipped in
`@soliscode/connection` — the package this doc calls "`@soliscode/data`"). Every visible participant
registers a **member** via `scheduler.member()`, which returns a `requestAnimationFrame`-shaped adapter
passed where a store/chart expects its `raf`: a grid registers one member (its `PanelStore` flush — the
grid reacts to the post-flush notify, it has no rAF of its own); a chart registers two (its store flush
+ its paint). All members run off the scheduler's single rAF instead of each self-scheduling an
independent one. Each frame the scheduler runs every dirty member — applying that store's queued deltas
and notifying its listeners/bindings — then times its own work. **Degradation (D2/L6):** over `budgetMs`
for `enterFrames` consecutive frames ⇒ it splits members into two balanced cohorts (a new member joins
the smaller one, so the split stays ±1 under open/close churn) and runs alternate cohorts per frame —
each member's cadence halves (input latency preserved per L3) but per-frame work is bounded, so a
pathological panel count never freezes the window (each cohort still runs ~30/s at 60 fps, far above the
L6 ≥5/s floor). It restores via a full-work **probe** frame (every `exitFrames`-th degraded frame runs
all members, timed against real full cost) that comes in under budget — not by mistaking a half-work
frame for recovery. The drain is **snapshot-then-run**: each frame's callbacks are taken and cleared
*before* any runs, so a callback that re-enqueues mid-frame (a store flush whose notify synchronously
drives the chart's `requestPaint`) lands in the *next* frame and never double-runs. Long-Animation-Frame
observation is a follow-up; v1 times only its own flush duration (the deterministic, testable signal).
**Hidden panels** (background tab, collapsed group) still flush at 1 Hz keep-alive only, realized
per-store by `PanelStore.setKeepAlive` (a hidden store uses its own ~1 s timer and never enqueues to the
shared rAF, so the scheduler only ever degrades *visible* panels); the chart wrapper toggles it from its
panel `visibility`. While keep-alive is on, deltas coalesce over the ~1 s window and the feed pumps the
latest row state per flush, so an append-mode time series coarsens to ≈1 point/sec for the hidden span
(latest-wins, consistent with conflation).

**Subscription handle API.** `subscribe()` is the coarse path: one callback per flushed frame
with the coalesced `ChangeSet`. `bindViewport()` is the grid's fine-grained path —
`onCells` fires per patched row with the changed-field set so cell updaters touch only changed
DOM. `useViewportRows()` wraps `useSyncExternalStore` with a snapshot taken at flush time,
explicitly documented as for low-rate consumers (forms, summaries) — never the grid body.

**CommandTracker lifecycle.** Allocates `correlation`, sends `COMMAND` via `ConnectionClient`,
then drives the state machine `sent → acked → result | reject | timeout`. A client-side timer
(command `timeoutMs` from metadata + RTT margin) covers a lost `COMMAND_TIMEOUT`; reconnect while
in-flight ⇒ `timeout` with `detail.reason='disconnected'` (commands are never auto-retried —
idempotency is the application's call). Handles are observable by React for inline status (L5)
and feed the notification store on reject/timeout. After a reconnect or a metadata push, until the
window has adopted the refreshed model, a submit is refused at once with a local reject
(`METADATA_REFRESHING`), never queued (ADR-0055 D11; the hold is the worker's, per port).

**Series buffers.** Per chart series: a ring buffer of `(ts, value)` appended from deltas or
queries, capped by history depth from view config. When `length > panelWidthBudget` (≈ 2× pixel
width), LTTB downsampling produces a render array; raw retention is separate from render output
so zoom can re-downsample from raw. The chart wrapper consumes `SeriesBuffer.renderData()` at
flush time (see [charts](charts.md)). `series()` returns the buffer plus a per-feed `dispose` so a
`seriesKey` fan-out can evict one series' feed without tearing down the whole store (issue #22).

## Interactions

- **Upstream**: `SubscriptionChannel` from [connection](connection.md) — `SNAPSHOT`, `DELTA`,
  `TABLE_STATUS`, status; `COMMAND_*` for CommandTracker; `SUBSCRIBE_UPDATE`/`VIEWPORT` sent on
  sort/filter/expand/scroll changes requested by panels.
- **Downstream**: [grid](grid.md) via `ViewportBinding`, [charts](charts.md) via `SeriesBuffer`,
  [forms-engine](forms-engine.md) via `CommandTracker`, panel status strips via `status()`.
- **Panel linking** ([panel-linking.md](panel-linking.md)): the worker-hosted bus core is in
  `@soliscode/connection`; this layer holds the context model and the **consume translation** —
  turning an incoming context into a non-persistent overlay (`userFilter AND linkFilter` via
  `SUBSCRIBE_UPDATE`, a link-scoped re-subscribe, or a `PanelStore` highlight), cleared on unlink
  unless a `resubscribe` rule keeps it (ADR-0050).
  No new server protocol.

## Failure modes

- `RESUMED{GAP}` / `D4` overflow: store enters `gap_recovering`, keeps stale rows rendered, and swaps
  atomically when the re-`SUBSCRIBED` echo commits the new epoch (even an emptied table swaps, so stale
  rows are never stranded — silent staleness is a defect, L9 note). See the re-snapshot epoch swap above.
- Patch for unknown key: reconcile-via-snapshot flag, never a throw on the hot path.
- Scheduler starvation (pathological panel count): cohort skipping bounds per-frame work; cadence
  floor ≥ 5/s per L6 peak, panels never freeze.
- Command ack never arrives: client timer guarantees terminal state; surfaced inline + notification.

## Performance notes

L3 (no React on hot path; flush work bounded per frame), L6/D2 (cohort degradation), L1 (rAF
render share of the 25 ms budget; measured via `client.apply_latency`, `client.freshness`),
R1 (viewport-bounded memory), R2 (O(delta) apply, coalesced queues, idle panels near 0%).

## Testing notes

PanelStore is pure TS: property-based tests assert map+order-array equivalence to a reference
model under random delta streams (including index races and moves). Scheduler tested with a fake
rAF clock, asserting cohort-skip behavior and recovery. CommandTracker against scripted frame
sequences (ack-only, reject with field_errors, lost timeout, mid-flight disconnect). LTTB output
checked against the reference implementation. Benchmarks in `dev-harness` gate apply latency.
