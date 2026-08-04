# ADR-0005 — SharedWorker-Based Connection Sharing Across Windows

**Status**: Accepted
**Date**: 2026-06-12

## Context

A heavy user runs 4–8 top-level browser windows with 20–40 panels (C2, A9), and the requirement
is a **single bidirectional connection** per client. Per-window sockets would multiply server
sessions, duplicate subscriptions and resume buffers, and break per-session conflation and rate
accounting (ADR-0014). The connection owner must also: decode Protobuf off the window main
threads (L3, R2), survive individual window closes, hold tokens away from page JS
([09-security](../system/09-security.md), ADR-0011), and work in Electron/OpenFin containers.
Assumption A4 sets the browser floor at evergreen Chrome/Edge/Firefox and **Safari ≥ 16.4 — the
floor chosen precisely because it is where SharedWorker support lands**. Risk R3 records known
behavioral differences (Safari worker lifecycle, eviction).

## Decision

- A **SharedWorker (one per browser profile/origin) owns the WebSocket** across all top-level
  windows. It speaks SWP outward and a structured-clone message protocol inward over per-window
  `MessagePort`s; it owns the codec, reconnect + resume, the subscription registry
  (subId → windowId), freshness tracking, and auth-token custody
  ([05-frontend-architecture](../system/05-frontend-architecture.md)). "Single bidirectional
  connection" means a single session with a single owner: the optional server-policy-enabled
  auxiliary data-only socket (doc 08, OQ1) is owned by the same worker, shares the session and
  resume semantics, and does not create a second session.
- **Fallback where SharedWorker is unavailable**: `navigator.locks`-based leader election — the
  leader window owns the socket and re-broadcasts via `BroadcastChannel`; leader death releases
  the lock, triggering re-election + resume. The fallback presents the same `ConnectionClient`
  API and is a first-class, CI-tested path on all three engines (R3 mitigation), not an
  afterthought.
- **Electron/OpenFin**: the same connection module runs in the main/provider process as a
  `ConnectionHost` implementation; window transport becomes IPC. `ConnectionClient` is
  container-agnostic.

## Alternatives considered

- **One WebSocket per window.** Rejected: N sessions per user defeats per-session conflation,
  multiplies subscriptions/resume buffers server-side (working against R3 server heap and C1
  capacity), and makes cross-window consistency (one freshness state, one auth state) impossible
  to guarantee.
- **Leader-election-only design (no SharedWorker anywhere).** Rejected as primary: the socket
  dies with the leader window on every leader close, forcing a resume cycle per leader change;
  decode work lands on a window main thread, eroding L3/R2. Kept as the fallback because it is
  unavoidable where SharedWorker is absent.
- **ServiceWorker as connection owner.** Rejected: ServiceWorkers are event-driven and
  termination-prone by design; holding a long-lived WebSocket in one fights the platform's
  lifecycle model.
- **Lowering the browser floor below Safari 16.4.** Rejected: would make the fallback the
  *primary* Safari path permanently; A4 instead pins the floor at SharedWorker support.

## Consequences

**Positive**: exactly one session per user profile; Protobuf decode and resume logic run once,
off main threads; tokens never touch `localStorage` or page-readable storage; windows can open
and close freely without connection churn; the same architecture maps cleanly onto desktop
containers.

**Negative**: two connection-ownership code paths (worker + leader fallback) must be maintained
and tested forever; SharedWorker debugging tooling is weaker than page context; cross-browser
worker lifecycle quirks (R3) are a standing test burden; binary payloads must be transferred
(`ArrayBuffer` transferables) to avoid copy costs at C5 rates. *(Amended 2026-08-04)* In fallback
mode the token-custody guarantee necessarily degrades: the leader holds tokens in a window realm
and takeover requires sharing the custody set over the same-origin `BroadcastChannel`
(connection.md §Fallback details) — accepted as inherent to any design in which a window can own
the socket; the SharedWorker path is unaffected.

**Follow-up obligations**: CI runs the connection suite on Chromium, Firefox, and WebKit in both
modes ([13-testing-strategy](../system/13-testing-strategy.md)); re-validate the A4 Safari floor
against the actual user base before GA (doc 15 standing assumptions); specify the Electron
hardening checklist in the Phase 3 container design.
