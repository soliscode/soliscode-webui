# ADR-0003 — Pluggable Transport SPI with Kafka as Production Default

**Status**: Accepted
**Date**: 2026-06-12

## Context

The Internal Bus carries everything between the tiers: record streams per Table (partitioned by
record key), snapshot request/response, command request/response, and demand signaling
([04-system-architecture](../system/04-system-architecture.md)). Its requirements come directly
from the SLOs:

- Sustain 100k/sec normal and 500k/sec peak inbound updates per cluster (C4) within the 25 ms
  bus hop of the L1 freshness budget.
- **Per-key ordering** within a table: the Record model's `seq` per (table, partition) is the
  basis of gap detection; out-of-order delivery per key would break it.
- **Replay and retention**: recovery is snapshot-then-deltas with sequence reconciliation;
  retention must cover the resume horizon so UI servers can join or rejoin streams mid-flight
  (gap-recovery fit, O3, L9).
- Monolith mode (ADR-0002) needs the same semantics with no broker at all.
- Risk R6: the bus must not be welded in — small adopters need lighter options later.

## Decision

The bus is abstracted behind a **Transport SPI** (`webui-transport-spi`): record streams,
snapshots, commands with reply correlation, and demand signaling. Two implementations ship:

- **`webui-transport-kafka`** — the production default. Record topics keyed by record key give
  partitioned per-key ordering; topic retention provides replay sized ≥ the resume horizon;
  compacted topics serve snapshot state where applicable; command topics + reply topics carry
  correlation ids; consumer groups give adapter scale-out and active/standby leases.
- **`webui-transport-inproc`** — direct bounded queues between plugin host and View Engine,
  identical semantics. Used by monolith mode and by integration tests as the SPI contract
  reference: every transport implementation must pass the same contract suite.

## Alternatives considered

- **Redis Streams.** Rejected: consumer-group semantics and per-key partitioned ordering are
  weaker fits (one stream is one total order; sharding by key is hand-rolled); durability and
  long retention at 500k/sec peak push Redis well outside its sweet spot (memory-bound
  retention); replay for gap recovery would need careful manual trimming policy. Attractive
  operationally for small sites — but monolith mode already covers that niche without a broker.
- **NATS JetStream.** Seriously considered: lightweight operations, good latency. Rejected as
  the *default*: per-key ordered partitioning must be modeled manually (subject sharding),
  sustained-throughput retention/replay at C4 peak is less proven than Kafka's log model, and
  the surrounding ecosystem (tooling, operational knowledge in target organizations, Kafka-source
  adapters) is thinner. Remains a strong candidate for a future lighter-weight SPI implementation.
- **Direct RPC between tiers (gRPC mesh, no bus).** Rejected: loses fan-out (each UI server would
  pull from each adapter), loses replay/retention for recovery, and pushes backpressure and
  ordering problems into application code that the log abstraction solves.

Kafka won on the combination the SLOs actually demand: durable log storage, partitioned per-key
ordering, replay/retention at C4 peak rates, and a natural fit for the snapshot-then-deltas
gap-recovery model — all under an OSI-approved license (Apache-2.0, per A2/Q1).

## Consequences

**Positive**: production gets a battle-tested log with the exact ordering/replay semantics gap
detection needs; dev/CI/small deployments run with zero broker; the SPI keeps a lighter bus
possible later (R6 mitigation); adapter scaling falls out of consumer groups.

**Negative**: Kafka is operationally heavy for mid-size adopters who outgrow the monolith but
not by much; the SPI is a real abstraction cost — features must be expressible in SPI terms, not
Kafka terms, and the contract suite must be kept honest.

**Follow-up obligations**: transport contract tests run against both implementations in CI;
retention sizing guidance (≥ resume horizon + snapshot fallback) documented in
[11-deployment-and-operations](../system/11-deployment-and-operations.md); revisit a lightweight
third implementation only on demonstrated adopter demand (tracked via R6).
