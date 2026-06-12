# ADR-0014 — Keyed Last-Value Conflation with Priority Lanes

**Status**: Accepted
**Date**: 2026-06-12

## Context

The update funnel is the system's defining constraint: 100k–500k/sec inbound updates per cluster
(C4), up to 25k/sec logical row updates affecting one heavy user (C5), reduced to a 10–30
updates/sec visual cadence per Panel (L6) — while command acks stay visible within L5 budgets
even at peak. The degradation policy is normative: priority of commands over visuals (D1),
degrade by cadence, never by dropping a key's latest value or any non-conflatable event (D2),
bounded queues everywhere (D3), and explicit gaps instead of unbounded buffering (D4). Conflation
wait is the largest single line in the L1 freshness budget (≤ 100 ms at the 10 Hz default), so
the mechanism must add no hidden latency of its own.

## Decision

Outbound flow control at the UI Server is **per-connection keyed last-value conflation with
strict priority lanes** ([06-backend-architecture](../system/06-backend-architecture.md)):

- **Keyed last-value conflation**: per subscription, a keyed last-value map plus a **dirty set**.
  Each Record update overwrites the key's pending value; the Conflation Scheduler **flushes the
  dirty set at the negotiated session cadence (default 100 ms**, per-view override 33–100 ms —
  10–30 Hz per L6 — client-advertised via `cadence_ms` and clamped by server policy). A flush merges dirty keys
  into one `DELTA` frame per subscription.
- **Strict priority lanes** per connection, drained in order by the writer:
  **`COMMAND`/`ACK` ≻ session control ≻ snapshot ≻ conflated data** (D1). Data frames are
  size-capped so a snapshot cannot starve an ack for more than one frame.
- **Bounded queues** at every stage (D3): writer queue depth per session is bounded; a slow
  client degrades only its own session (its writer is an independent parked virtual thread).
- **Degradation ladder**: on sustained writer overflow the scheduler first **halves the cadence**
  (10 Hz → 5 Hz → 2 Hz, D2); if overflow persists beyond the resume buffer, it drops the
  session's buffer and **declares a gap** (D4) — the client re-snapshots. Never unbounded
  buffering, never silent loss.
- **Non-conflatable event classes** (order lifecycle events, notifications): bypass last-value
  conflation entirely; delivered in order, batched only (D2's hard guarantee).

## Alternatives considered

- **Time-based sampling / drop-oldest queues.** Rejected: dropping arbitrary frames can discard a
  key's *latest* value or an order lifecycle event — both outlawed by D2. Last-value-per-key is
  the only shedding policy that preserves eventual visual correctness.
- **Single FIFO per connection (no lanes).** Rejected: a viewport snapshot or data burst would
  head-of-line-block command acks, violating D1/L5 exactly when it matters (peak load).
- **Unbounded buffering for slow clients.** Rejected by definition: D3 declares any unbounded
  queue a defect; memory would scale with the slowest client.
- **Rate limiting without keying (token bucket on frames).** Rejected: throttles bandwidth but
  cannot merge updates, so it delays latest values instead of conflating toward them — worse
  freshness at the same wire cost.
- **Conflation at the adapter/bus only.** Rejected as sufficient: per-source inbound coalescing
  exists (protects the bus, C4) but cannot see per-connection viewports, cadences, or lanes;
  per-connection conflation is where client-specific reduction must live.

## Consequences

**Positive**: meets the funnel arithmetic by construction — wire rate per panel is bounded by
cadence regardless of input rate; commands stay interactive at peak (D1, L5); overload behavior
is a defined ladder, observable at each step, rather than emergent collapse.

**Negative**: conflation wait is inherent latency (p95 ≈ 60 ms of the L1 budget at 10 Hz) — the
cadence default is a freshness/throughput trade made explicitly; per-subscription keyed maps and
dirty sets cost UI-server memory within the R3 heap budget (risk R4); patch-merging semantics
(later `Patch` onto pending `Upsert`, `Delete` clearing pending state) must be exactly right or
clients render torn rows.

**Follow-up obligations**: property-based tests for conflation merge semantics and lane ordering
([13-testing-strategy](../system/13-testing-strategy.md)); cadence/ladder transitions exposed as
metrics (doc 10) and asserted in the load model (L6 "in range, never frozen"); scheduler runs on
the platform-thread hot path per ADR-0012.
