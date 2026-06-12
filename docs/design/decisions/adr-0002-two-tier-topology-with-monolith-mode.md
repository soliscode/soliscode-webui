# ADR-0002 — Two-Tier Topology with Monolith Mode

**Status**: Accepted
**Date**: 2026-06-12

## Context

The defining engineering constraint is the update funnel: up to 500k/sec inbound source updates
per cluster (C4) reduced to 10–30 visual updates/sec per panel (L6), while serving 500 heavy /
2,500 connected users (C1). Source ingestion and client serving scale on different axes (O2):
adapters scale with sources and inbound rate; UI Servers scale with sessions, materialized
tables, and conflation work.

At the same time, risk R6 notes that a mandatory distributed deployment (Kafka, multiple
services) is prohibitive for dev, CI, and small adopters. And single-UI-server failure must be
recoverable within 5 s (O3) under rolling upgrades with at most one reconnect/resume cycle per
client (O1, L9).

## Decision

The architecture is **two-tier from day one**: an adapter tier hosting data-source plugins,
publishing normalized Records onto the Internal Bus, and a UI-server tier consuming the bus,
evaluating views, and terminating client connections
([04-system-architecture](../system/04-system-architecture.md)).

- **Monolith mode is a supported wiring, not a separate codebase**: the `webui-monolith-app`
  assembly wires both roles' components into one process over the in-process transport
  (ADR-0003). It is the topology for dev, CI, and small production deployments.
- **Sessions are deliberately server-local.** Session state (identity, subscriptions, resume
  buffers, materialized views) lives in UI-server memory only. There is no shared or replicated
  session store. Failover correctness comes from the protocol: resume on a different instance
  cannot prove sequence continuity, so the server declares an explicit `GAP` and the client
  re-subscribes and re-snapshots ([08-protocol](../system/08-protocol.md)). This meets O3 and L9
  with stale-marking instead of silent loss, and makes UI servers config-free to add (O2).

## Alternatives considered

- **Single-tier only (plugins inside the UI server).** Rejected: ingestion and serving could not
  scale independently; a hot source would multiply its inbound work by the number of UI servers
  with no bus to fan out once; per-source inbound throttling would run N times.
- **Two-tier only, no monolith.** Rejected: dev/CI friction and R6 — small adopters would carry
  Kafka and multi-service operations for workloads one process handles. The in-process transport
  also doubles as the SPI-contract test vehicle (ADR-0003).
- **Replicated/shared session state (session store, peer hand-off) instead of gap + re-snapshot.**
  Rejected: replicating resume buffers and materialized views at C4/C5 rates is expensive and
  hard to make correct; the explicit-gap design achieves the same user-visible bound (O3 < 5 s)
  with strictly simpler servers. Ephemeral state is by design recoverable, never authoritative
  ([11-deployment-and-operations](../system/11-deployment-and-operations.md)).
- **Three-tier (separate view-engine tier).** Rejected for MVP: an extra hop spends latency
  budget (L1's 150 ms is fully allocated in doc 03) for a scaling dimension nothing yet demands.

## Consequences

**Positive**: independent scaling of adapters and UI servers; one set of components, two wirings;
monolith integration tests cover the same code paths as production; LB-level session affinity is
the only routing requirement; rolling upgrades reduce to drain + reconnect.

**Negative**: failover and upgrades always cost a re-snapshot for affected subscriptions (bounded
by snapshot priority, D1); worst case every UI server materializes the same hot tables (accepted:
materialization is O(table size) and the bus fans out cheaply); commands in flight during a
failover surface as `UNKNOWN` outcome to the user (risk R12 — no silent retry by design).

**Follow-up obligations**: the monolith topology must remain a first-class, SLO-tested
configuration (M1 gate per [14-implementation-plan](../system/14-implementation-plan.md)); resume
buffer sizing (default 30 s / 16 MB) must be validated against L9 under the standard load model.
