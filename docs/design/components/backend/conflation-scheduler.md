# Conflation Scheduler

## Module

`webui-conflation` (depends on `webui-common`, `webui-protocol`; sits between
`webui-view-engine` and `webui-gateway`).

## Responsibility

Outbound, per-connection conflation (ADR-0014): absorbs view deltas into per-subscription keyed
last-value state, flushes merged `DELTA` frames at the session cadence, enforces priority-lane
discipline and frame size caps toward the writer, and implements the bounded-backpressure
degradation ladder (D1–D4). It is the component that converts "update rate" into "frame rate"
([06-backend-architecture](../../system/06-backend-architecture.md), conflation and throttling).

## Public interface

```java
public interface ConflationScheduler extends ViewDeltaSink {
  void register(int subId, ConnectionHandle conn, int cadenceMs, EventClass klass);
  void deregister(int subId);
  void onViewDelta(int subId, ViewDelta d);     // hot path, engine thread
  void onLanePressure(ConnectionHandle conn, LaneStats stats);  // from gateway writer
}

enum EventClass { CONFLATABLE, ORDERED }        // ORDERED = non-conflatable, batch-only
```

## Internal design

**Per-subscription conflation state.** For each CONFLATABLE subscription:

- `lastValue: RecordKey → PendingRow` — the merged pending output per key. Merge rules: patch
  over patch = field-map union (later wins per field); upsert replaces; delete supersedes and
  pins (a later upsert revives). `moves` and `totalRows` are recomputed at flush from the final
  key set, not accumulated.
- `dirty: ordered set of RecordKey` — insertion-ordered for stable output; cleared at flush.

State is owned by the engine thread that owns the subscription's shard set (`onViewDelta` is a
same-thread call — no hand-off on the per-record path); the flush walks it from the scheduler
tick via a single-producer hand-off per subscription (a "claim" flag), keeping the hot path
lock-free.

*As implemented (v1, #245)*, the claim is a lock pair rather than a flag, with one rule that matters
more than the lock-free target: **the per-subscription state lock is a leaf** — nothing is called while
it is held, because views feed it under their table monitor. A flush claims the dirty set under it
(moving the keys and their as-sent values into an in-flight snapshot), releases it, delivers holding
only the scheduler's `flushLock`, and settles under it again: success advances the client mirror to the
snapshot (not to the current rows, which may have moved during delivery), failure — any `Throwable` —
puts the claimed keys back. `deregister` waits on `flushLock`, so a deregistered subscription receives
no further delivery; a nested flush from inside a delivery is refused. The whole session lock order is
in [session-manager.md §Lock order](session-manager.md).

**Flush timer wheel.** A hashed timer wheel (tick 10 ms, 512 slots) runs on a dedicated platform
thread of the engine pool. Each subscription occupies one slot per its effective cadence
(session default 100 ms; per-view override from metadata `updateCadenceMs`, clamped to policy —
doc 08 flow control). A tick gathers due subscriptions per connection, claims their dirty sets,
encodes one `DELTA` frame per subscription (upserts/patches/deletes/moves/totalRows/freshness_ts),
and enqueues on the DATA lane. Empty dirty sets are skipped without encoding (idle panels cost
~nothing — R2's server-side analog).

**Frame size caps and lanes.** Encoded DELTA frames are capped (default 256 KiB, gateway
contract); an oversized flush splits into consecutive frames with the remainder re-marked dirty
for the same tick. (Not implemented yet, and it must not be as written: one flush is one frame today,
which is what makes every frame a window the view held (view-engine.md, "Frame atomicity", #306). A
splitter cannot keep a view operation's batch whole, since `acceptAll` boundaries vanish into the
conflated state, so the cap needs a multi-frame transaction first: #307.) The scheduler writes only the DATA lane; SNAPSHOT chunks (from the
Subscription Manager) and COMMAND/CONTROL traffic ride their own lanes and always win the drain
(D1) — data frames being size-capped bounds priority inversion to one frame.

**Non-conflatable events (ORDERED).** Order lifecycle rows, notifications, query results: never
keyed-last-value'd. They flow through a per-subscription bounded FIFO and are flushed every tick
as ordered batches — delivered completely and in order, *batched only* (D2: never drop the
latest value of a key nor any non-conflatable event). Overflow of an ORDERED queue is treated
like resume-buffer overflow: gap declaration for that subscription (D4), never silent drop.

**Adaptive degradation ladder.** Driven by `onLanePressure` (writer queue depth + send latency)
per connection:

1. **Healthy**: flush at configured cadence (10 Hz default, up to per-view max).
2. **Pressure** (DATA queue > high-water for > 1 s): halve effective cadence — 10 → 5 Hz; still
   pressured → 5 → 2 Hz (D2). Conflation keeps merging, so the *latest* value per key always
   ships; only frequency drops. `cadence_achieved` reflects it (L6 floor: ≥ 5/sec normal-degraded,
   never frozen).
3. **Exhaustion** (still overflowing at 2 Hz, or resume buffer cap hit): drop the session's
   resume buffer and declare a gap (D4) — the client re-snapshots affected views. The session
   degrades alone (D3); recovery walks the ladder back up with hysteresis (must hold low-water
   for 5 s per step).

**Bounded-queue accounting (D3).** Every structure here is bounded: `lastValue`/`dirty` are
bounded by view membership (itself C3-capped), ORDERED FIFOs have explicit caps, and the DATA
lane bound is the gateway's. There is no point in the outbound path where an arbitrarily slow
client causes unbounded server memory — that property is asserted by a load test, not just
review.

## Interactions

View Engine (delta source, same-thread), Gateway (DATA lane sink, `LaneStats` feedback), Session
Manager (cadence policy, resume-buffer drop on D4, gap signaling to the client), Subscription
Manager (register/deregister, event class from view metadata), Notification Service (ORDERED
class producer).

## Failure modes

- Writer stalled entirely (client gone): pressure ladder bottoms out; the Session Manager's
  socket-loss path supersedes (SUSPEND → resume horizon).
- Flush thread falling behind (tick overrun): wheel processes late slots in order; overrun time
  is metered — sustained overrun is a capacity signal (R3 sizing), not a correctness issue since
  conflation absorbs the delay.
- Encode failure for a frame (schema bug): subscription is failed with `ERROR`, others unaffected.
  *As implemented (v1, #257):* there is no deterministic encode failure to fail on yet. The DELTA
  encoder maps every field carrier and leaves an unknown one unset, so a subscription is never failed
  with `ERROR`. What is guaranteed is the other half: **others unaffected, and the cadence survives.**
  A sink failure puts its keys back in the dirty set and the next tick resends their latest values, and the timer task isolates each
  subscription and lets nothing escape, because a periodic task that throws is cancelled for good. A
  failure that repeats is logged once per streak with its trace, then once on recovery.

## Performance notes

- L6: `swp.conflation.cadence_achieved` histogram per panel must sit in 10–30/sec normal,
  ≥ 5/sec degraded.
- L1 budget: conflation wait ≤ 100 ms worst (p95 ≈ 60 ms at 10 Hz) per the doc 03 budget table.
- D1: verified by lane ordering under saturation; D2/D4 ladder transitions metered as events.
- Metrics: `swp.conflation.cadence_achieved`, `swp.conflation.coalesce_ratio`
  (records absorbed / frames' rows emitted), `swp.writer.queue_depth{lane}`, ladder-step and
  gap-declared counters.
- R4: coalesce ratio plus deflate keeps heavy users ≤ 2 Mbit/s sustained.

## Testing notes

- Unit: merge-rule table (patch/upsert/delete interleavings ⇒ final PendingRow), ORDERED
  never-conflated property, wheel cadence accuracy under load, ladder hysteresis state machine.
- Property: for any delta sequence, (sum of flushed frames) applied client-side equals the
  engine's final viewport state — conflation loses no final values.
- Load: slow-client test — one byte/sec reader must not raise peer p99 (D3); SLO assertion run
  for L6 and coalesce ratio at C5 peak (25k row-updates/sec on one session).
- Coverage ≥ 90% branch (Q2 critical path).
