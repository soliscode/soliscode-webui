# 03 — Non-Functional Requirements and SLOs

All SLOs are normative. Each has a measurement method; the performance test suite (doc 13) fails
the build when a release candidate misses an SLO under the standard load model. Micrometer metric
names are the canonical measurement source (full catalog in doc 10).

## Capacity targets

| ID | Requirement | Measurement |
|----|-------------|-------------|
| C1 | 500 active **heavy users** and 2,500 connected users per deployment | Load test at 500 simulated heavy + 2,000 light clients |
| C2 | Per heavy user: 4–8 top-level windows, 20–40 active panels | Load-model parameters; client memory budget verified at max |
| C3 | Per heavy user: 25k–100k subscribed rows/entities | Subscription manager gauge `swp.subscriptions.rows` |
| C4 | 100k/sec normal, 500k/sec peak inbound source updates per cluster | Inbound counter `bus.records.in` during load test |
| C5 | 5k/sec normal, 25k/sec peak logical row updates affecting a single heavy user | Per-session counter `swp.session.row_updates` |

A **heavy user** is defined by C2 + C3 (assumption A9). A **light/connected user** holds a session
with ≤ 2 panels and ≤ 1k rows.

## Latency and freshness SLOs

"Excluding downstream systems" means measured from UI-server receipt to UI-server emission of the
correlated response (server-side span), per assumption A7. Freshness is source-ingress timestamp →
pixel-affecting DOM commit, measured via timestamped probe records and `requestAnimationFrame`
callbacks in instrumented clients (skew handling per A12).

| ID | SLO | Normal | Peak |
|----|-----|--------|------|
| L1 | Visible market-data freshness | p95 < 150 ms | p95 < 300 ms |
| L2 | Order/execution/blotter freshness | p99 < 250 ms | p99 < 500 ms |
| L3 | User input response while streaming (keystroke/click → visible reaction) | p95 < 50 ms, p99 < 100 ms | same |
| L4 | UI-server command-routing overhead (excl. downstream) | p99 < 25 ms | p99 < 25 ms |
| L5 | Command ack/reject shown to user (excl. downstream) | p95 < 150 ms, p99 < 300 ms | same |
| L6 | Visual update cadence per panel under conflation | 10–30 updates/sec | ≥ 5/sec, never frozen |
| L7 | Workspace restore: interactive | < 3 s | — |
| L8 | Workspace restore: fully hydrated (all panels showing live data) | < 10 s | — |
| L9 | Reconnect/resume after transient disconnect (≤ 30 s outage) | < 1 s, with explicit gap/stale signaling | — |

Notes:

- **L1/L2** are end-to-end through the full two-tier path (adapter → bus → view engine →
  conflation → wire → SharedWorker → render). The conflation interval is part of this budget;
  see the latency budget table below.
- **L3** is a client-side SLO: the data plane must never block the main thread long enough to
  delay input handling. Enforced by the rendering architecture (doc 05) and measured with the
  Long Animation Frames API plus synthetic input probes.
- **L6** the framework conflates to a negotiated cadence (default 10 Hz per panel, configurable
  per view in metadata up to 30 Hz); the SLO is that the achieved cadence stays in range, i.e.
  conflation works and panels neither flood nor starve.
- **L9** "explicit gap/stale detection": within 500 ms of detected disconnect every panel shows a
  stale indicator; on resume, either continuity is proven by sequence numbers or the panel shows
  a snapshot-refresh transition. Silent staleness is a defect.

### End-to-end freshness budget (L1 normal, 150 ms p95)

| Hop | Budget |
|-----|--------|
| Adapter ingest + normalize | 10 ms |
| Bus (Kafka produce→consume) | 25 ms |
| View engine apply + virtual table eval | 15 ms |
| Conflation wait (10 Hz flush ⇒ ≤ 100 ms, p95 ≈ 60 ms) | 60 ms |
| Encode + socket + decode | 10 ms |
| SharedWorker fan-out + rAF render | 25 ms |
| Headroom | 5 ms |

## Degradation policy (overload)

| ID | Requirement |
|----|-------------|
| D1 | Under overload, correctness and command responsiveness are preserved before visual fidelity: priority order is (1) commands/acks, (2) session control, (3) snapshots, (4) conflated deltas. |
| D2 | Conflation degrades by lowering cadence (10 Hz → 5 Hz → 2 Hz per panel) and never by dropping the *latest* value of a key or any non-conflatable event (order lifecycle events are never conflated away, only batched). |
| D3 | Backpressure is bounded end-to-end: every queue has a max size and a defined shed policy; an unbounded queue anywhere is a defect. Slow clients degrade only their own session. |
| D4 | When a session exceeds its resume buffer, the server declares a gap (no silent loss) and the client re-snapshots affected views. |

## Availability and operations

| ID | Requirement |
|----|-------------|
| O1 | Rolling server upgrades with no client downtime beyond one reconnect/resume cycle (≤ L9) per client. |
| O2 | Horizontal scaling of UI servers and adapters independently; adding a UI server requires no config change to peers. |
| O3 | Single UI-server failure: affected clients recover on another instance within 5 s via explicit GAP + re-subscribe/re-snapshot (sessions are server-local; cross-instance resume is never silently continuous — ADR-0002, doc 11). |
| O4 | New Application Definition versions deployable at runtime; active clients are notified and can adopt without reload for additive changes. |
| O5 | Deployment-portable: runs as plain containers; reference K8s manifests provided (A3). |
| O6 | **Hot code deploy** (ADR-0021; Phase 2/3, code tier): a data-source or `TRANSFORM` plugin jar can be loaded/upgraded without a process restart, and a client view bundle upgraded without a page reload — new and retired versions run side by side during a drain; retirement is **contained** — a classloader that fails to become collectable within its deadline is abandoned, alarmed, and counted (never silently leaked), and after a threshold of retire failures a circuit breaker refuses further hot reloads of that plugin and directs a rolling restart, so metaspace cannot grow unbounded. Rolling restart (O1) is the always-available fallback. |
| O7 | **Runtime source reconfiguration** (ADR-0021; Phase 2): adding, removing, or reconfiguring a `dataSources[]` entry via metadata reconciles the running Plugin Host — the affected source starts, drains/stops, hot-patches (patchable config keys) or restarts alone; peers and the host are undisturbed (per-source fault isolation, ADR-0009 / doc 04, not the D3 backpressure bound). |
| O8 | **Live panel re-adoption** (ADR-0021; Phase 2): on an additive `METADATA_UPDATE`, panels already open on an affected view adopt the additive change without a "reload panel" prompt (a client-side model diff, no server-side dual-version serving); breaking changes still badge for reload and serve the prior version through its grace period (doc 07). |

Note: O6–O8 are Phase 2/3 (ADR-0021); their measurement metrics and audit events (activation/reconcile
latency, drain deadline, `plugin.classloader.retire_failed`, circuit-breaker trips, panel re-adoption,
and the load/activate/drain/unload/reconcile audit events) are added to the doc-10 catalog with the
implementing slices (doc 14 tasks 33–37), per the general measurement contract above.

## Resource budgets

| ID | Budget |
|----|--------|
| R1 | Client memory: ≤ 500 MB per heavy-user browser profile (all windows) at C2/C3 max; ≤ 150 MB for a light user. |
| R2 | Client CPU: ≤ 25% of one core average per heavy user while streaming at normal load (idle panels near 0%). |
| R3 | UI server: ≤ 2 GB heap per 50 heavy users; conflation/dispatch threads sized to cores. |
| R4 | Wire bandwidth per heavy user: ≤ 2 Mbit/s sustained at normal load (Protobuf + permessage-deflate where beneficial). |

## Quality NFRs

| ID | Requirement |
|----|-------------|
| Q1 | All libraries OSI-approved (A2); enforced for the Maven dependencies by the parent's licence gate in every `mvn verify`, CI included (ADR-0056 D4). Nothing checks the client's npm dependencies yet (#283). |
| Q2 | Server code coverage ≥ 80% line / critical paths (view engine, conflation, protocol) ≥ 90% branch; client critical paths similarly. |
| Q3 | Protocol and metadata schema are versioned with documented compatibility rules (ADR-0015); cross-version client/server tests in CI. |
| Q4 | All user actions auditable (doc 10); audit loss is bounded and observable, never silent. |
| Q5 | Accessibility: keyboard navigation across panels/menus/forms; WCAG 2.1 AA color contrast in all built-in themes. Full screen-reader support for the grid is best-effort, not MVP-gating. |