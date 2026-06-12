# ADR-0012 — Java 25 + Spring Boot 4 Server Stack

**Status**: Accepted
**Date**: 2026-06-12

## Context

Both server roles share one stack. The workload is two-natured: **request-shaped work**
(handshake/auth, queries, command execution, repository and metadata access) that blocks on I/O
and benefits from cheap concurrency, and a **hot path** (bus consumption, View Engine apply,
conflation/dispatch) that must process up to 500k records/sec per cluster (C4) within a 15 ms
view-engine slice of the L1 budget and a 2 GB heap per 50 heavy users (R3) — work that needs
predictable scheduling, not elastic concurrency. Assumption A5 commits to Spring Boot 4.x /
Spring Framework 7 on Java 25. The team is one developer plus AI agents (A10), favoring
mainstream, well-documented technology.

## Decision

- **Java 25** (current LTS) with **Spring Boot 4 / Spring Framework 7**.
- **Virtual threads for request-shaped work**: WebSocket handshake/auth, queries, plugin command
  execution, repository access, metadata operations, and the per-connection outbound writer (one
  virtual thread parked on its flush queue per session, so a slow client blocks only itself, D3).
- **Platform-thread event loops for the hot path**: bus consumption, view-engine apply, and the
  conflation/dispatch scheduler run on a small fixed pool (≈ cores) of dedicated platform
  threads with mechanical-sympathy patterns — single-writer per table shard, bounded MPSC queues
  between stages, no locks on the per-record path
  ([06-backend-architecture](../system/06-backend-architecture.md)).
- **Jakarta WebSocket** for the client edge (container-provided endpoint, encoding negotiation in
  `webui-gateway`).
- **Library modules stay starter-free**: only the `*-app` assemblies (`webui-server-app`,
  `webui-adapter-app`, `webui-monolith-app`) depend on Spring Boot starters; library modules use
  plain Spring/`jakarta` APIs, keeping them framework-light and testable without a Boot context.
  Enforced by ArchUnit + Maven rules ([12-monorepo-layout](../system/12-monorepo-layout.md)).

## Alternatives considered

- **Reactive stack (WebFlux/Reactor end-to-end).** Rejected: virtual threads now give blocking
  code the scalability reactive promised, without the debugging/stack-trace cost — decisive for
  a solo developer (A10). And the hot path needs *explicit* thread ownership and bounded queues,
  which neither virtual threads nor Reactor schedulers provide; it is hand-built either way.
- **Virtual threads everywhere (no platform-thread loops).** Rejected: the conflation/dispatch
  loop wants core-pinned, steady-cadence execution and single-writer memory discipline; elastic
  virtual-thread scheduling adds jitter where the design needs determinism (L6 cadence, D2
  ladder).
- **Java 21 LTS.** Rejected: Java 25 is the current LTS with matured virtual threads (notably
  reduced pinning issues); starting a greenfield framework one LTS back buys nothing. Ecosystem
  maturity risk is tracked instead (below).
- **Netty directly (no Jakarta WebSocket).** Rejected for MVP: maximum control, but the gateway's
  needs (framing, TLS, permessage-deflate) are met by the standard API; Netty remains a fallback
  if gateway-level measurements ever demand it.
- **Quarkus/Micronaut.** Rejected: viable, but Spring Boot 4 has the deepest ecosystem and
  documentation pool; no requirement (startup time, native image) favors the alternatives.

## Consequences

**Positive**: blocking-style code on virtual threads keeps request paths simple and debuggable;
the hot path gets deterministic platform-thread scheduling sized to cores (R3); starter-free
libraries keep module boundaries honest and unit tests fast; the monolith assembly (ADR-0002)
wires the same libraries with no special cases.

**Negative**: leading-edge platform choice — Spring Boot 4 / Java 25 ecosystem maturity is a
standing assumption to re-validate (doc 15): virtual-thread pinning in JDBC/Kafka drivers is the
known hazard, with the documented fallback of platform-thread pools at the affected seams; the
two-threading-model split demands discipline about which side new code lands on.

**Follow-up obligations**: ArchUnit rules for the starter-free and SPI-dependency module rules;
pinning detection (`jdk.tracePinnedThreads`/JFR) in the M1–M2 perf runs; document the
threading-model decision rule for contributors in the backend component designs.
