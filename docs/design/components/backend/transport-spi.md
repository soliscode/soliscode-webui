# Transport SPI (Internal Bus)

## Module

`webui-transport-spi` (depends only on `webui-common`); implementations
`webui-transport-kafka` (production) and `webui-transport-inproc` (monolith/tests), per
ADR-0002/ADR-0003 and [04-system-architecture](../../system/04-system-architecture.md).

## Responsibility

Abstracts the Internal Bus between UI-server and adapter tiers: keyed record streams per table,
snapshot request/response, command request/reply with correlation, and demand signaling — with
identical semantics across implementations so the monolith and integration tests exercise the
same contract production runs on.

## Public interface

```java
public interface Transport extends AutoCloseable {
  RecordPublisher recordPublisher(String tableId);                  // adapter side
  RecordSubscription subscribeRecords(String tableId, RecordHandler h);  // UI-server side
  SnapshotServer snapshotServer(String tableId, SnapshotProvider p);     // adapter side
  CompletionStage<SnapshotResponse> requestSnapshot(String adapterGroup, String tableId,
                                                    SnapshotRequest req); // routed by table
                                                    // (Kafka: swp.snap.req.<tableId>, fan-out);
                                                    // the owning holder is fenced by lease epoch
  CommandClient commandClient();                                    // see command-router.md
  CommandServer commandServer(String adapterGroup, CommandHandler h);
  DemandPublisher demandPublisher(String uiServerId);               // UI server declares demand
  DemandView demandView();                                          // adapter unions all demand
  // ADR-0035: the scoped forms — demandScopes(Set<TableScope>) / demandedScopes(), same full-set
  // semantics, carrying the params that say WHICH DATA a source should load.
}

public interface RecordHandler {
  void onRecord(int partition, TableRecord rec);          // rec.seq per (table, partition)
  void onGap(int partition, long expectedSeq, long gotSeq); // detected here, handled above
  void onStatus(TableStatus status);                       // LIVE | STALE | ERROR propagation
}

record SnapshotResponse(TableSchema schema, Stream<TableRecord> rows,
                        Map<Integer, Long> highWaterSeqByPartition, boolean truncated) {}
```

## Internal design

### Contract semantics (implementation-independent)

- **Partitioning**: record streams are partitioned by `RecordKey` hash; all deltas for one key
  land on one partition — per-key ordering is guaranteed, cross-key ordering is not.
- **Sequence**: `seq` is assigned by the adapter per (table, partition), strictly monotonic
  +1 per published record. The subscriber side tracks expected seq per partition and reports
  any discontinuity via `onGap` — the transport never papers over loss; recovery (re-snapshot)
  is the caller's policy (subscription-manager.md). Duplicates (`seq ≤` last seen, e.g. after a
  producer retry) are dropped silently by the SPI layer — at-least-once delivery below, effective
  exactly-once above.
- **Snapshots**: request/response, streamed, carrying `highWaterSeqByPartition` so callers can
  reconcile snapshot ⊕ live deltas deterministically.
- **Commands**: at-most-once delivery toward `adapterGroup` with reply correlation by `routeId`;
  replies are routed only to the requesting UI-server instance.
- **Demand**: UI servers publish their demanded table set (idempotent, full-set semantics);
  adapters observe the union across UI servers and may stop producing undemanded tables.
  Demand is advisory for naturally-flowing sources (Kafka) and load-bearing for polling sources.
- **Scoped demand** (ADR-0035 §3): the unit is a `TableScope` — a table id plus the params that say
  *which data exists* — so a parameterised source learns what to load. `demandScopes` /
  `demandedScopes()` are the scoped forms of `demand` / `demandedTables()`, with the same full-set,
  idempotent semantics: a scope that stops being named is released. Both default to deriving unscoped
  scopes from the table union, which is correct for a table that declares no params and **a lie for one
  that does** — so a transport that cannot carry params does not approximate them. Today the in-process
  transport carries scopes; Kafka does not, and until `swp.demand` carries scope sets (#205) a parameterised
  table is simply not demandable there.
- **Snapshots are scoped too.** `SnapshotRequest.params` names the scope being asked for. All scopes of
  a table share one last-value cache, so a request that did not say which scope it wanted would be
  served whatever the table happens to hold — including rows from a directory the caller never opened.
  Releasing the last demand for a scope evicts its rows locally; nothing is published, because a
  release is not the source saying those rows ceased to exist.

### Kafka mapping (`webui-transport-kafka`)

| Concept | Mapping |
|---------|---------|
| Record stream | Topic `swp.records.<tableId>`, partitioned by record key (murmur2 on `RecordKey`); message value = Protobuf `TableRecord` (bus encoding versioned with `webui-protocol`) |
| Headers | `traceparent`/`tracestate` (doc 10 — trace context across the bus), `schemaVersion`, `leaseEpoch` (fencing, plugin-host.md), `srcTsMicros` |
| Table status | `swp.status.<adapterGroup>` low-volume topic, compacted per (tableId) |
| Snapshot | Request **fanned out** on `swp.snap.req.<tableId>` (every member that registered a provider sees it; the holder whose lease epoch ≥ the request's `fromEpoch` responds, a superseded holder stays silent); response streamed on `swp.snap.resp.<uiServerId>` in size-capped chunks correlated by request id, each stamped with a `serveId` (dedupe at-least-once redelivery; a higher-epoch serve supersedes) and a 0-based `chunkSeq` (the requester detects a dropped chunk and fails closed rather than complete a partial snapshot). Request/reply, not compacted topics — snapshots are point-in-time, and a compacted topic cannot carry the watermark atomically |
| Command | `swp.cmd.<adapterGroup>` keyed by `routeId`; replies on `swp.cmd.reply.<uiServerId>` |
| Demand | Compacted topic `swp.demand`, key `(uiServerId)` — **the whole demanded set is the VALUE**, not one record per table; tombstone on release; adapter side materializes the union. (This row read `(uiServerId, tableId)` until ADR-0035 §3 was written against it and the code disagreed: `KafkaTransport.publishDemand` has always keyed by `uiServerId` alone. The set-in-value shape ADR-0035 needs for scopes is therefore what already exists.) UI-server liveness TTL — **specified here and implemented nowhere**: a publisher tombstones on `close()`, a server that dies writes nothing, no expiry consumer exists, and a TTL needs a periodic heartbeat republish that nothing specifies. #205 owns it (ADR-0035 slice 6 was deferred to it) |
| Lease | Single-partition, **delete-retention** (`message.timestamp.type=LogAppendTime`, retention ≫ TTL) `swp.lock` log, key = `sourceId`, value = `(memberId, kind∈{ACQUIRE,RENEW,RELEASE}, acqOffset)`; single-active election for singleton sources (plugin-host.md §adapterGroup). Broker append-time is the logical election clock so replay ≡ live; epoch (fencing token) = acquisition offset + 1, carried in the record `leaseEpoch` header |
| Consumer groups | Record consumption: **one group per UI-server instance** (`ui-<instanceId>`) — every instance independently consumes the tables it demands (fan-out by design, doc 04 scaling). Snapshot request servers: **fan-out** (a unique group per registered provider, manual assign + seek-to-end) so every holder sees every request and the epoch fence — not the consumer group — picks the one that answers; a work-sharing group would starve the valid holder when a superseded one grabs the request. Command servers: one shared group per `adapterGroup` (work-sharing). |
| Retention | Record topics: time retention ≥ resume horizon (30 s) with a large safety factor — default 1 h — since UI-server recovery beyond it falls back to snapshot anyway (doc 11: retention sized ≥ resume horizon + snapshot fallback); reply/snapshot topics: short (minutes) |

Producer settings: `acks=all`, idempotent producer, `linger.ms` small (bus hop budget 25 ms,
doc 03). Consumer: manual assignment of demanded topics (no group rebalance storms on the
fan-out path), pause/resume used for engine backpressure (view-engine.md, D3).

### In-proc mapping (`webui-transport-inproc`)

Bounded MPSC queues (same bounds discipline, D3) connecting publisher and subscriber registries
in one process; partitioning simulated with the same hash so per-key ordering and seq semantics
are bit-identical; snapshot and command paths are direct virtual-thread calls behind the same
async interfaces. No serialization by default; an optional "serialize anyway" mode (planned, not built) runs the
Protobuf codec round-trip in tests to catch encoding bugs the monolith would otherwise hide.

## Interactions

Plugin Host (publish, snapshot serve, command handle, demand view), View Engine / Subscription
Manager (subscribe, gaps, snapshots, demand publish), Command Router (command client),
observability (`bus.consume.lag{topic}`, `bus.records.in/out`).

## Failure modes

- Broker partition unavailable: subscribers see stalled partitions → table stale flows from
  status/lag monitoring; recovery is snapshot-then-deltas (doc 11 failure table).
- Producer fencing: stale lease epoch records are discarded at subscribe (header check).
- Gap vs. retention: a consumer resuming past retention necessarily gaps — reported as `onGap`,
  never as silent truncation.
- In-proc queue overflow: publisher backpressure (bounded block with deadline), surfacing as
  ingest latency — same observable shape as Kafka lag.

## Performance notes

- L1 budget: bus hop ≤ 25 ms p95 (produce→consume) — measured by `bus.consume.lag` and probe
  records.
- C4: 500k records/sec peak across topics; partition counts sized from the load model
  (default 12 per hot table).
- Fan-out cost is bus-side and cheap (page-cache reads); UI-server count scales without adapter
  involvement (O2).

## Testing notes

The contract, and what tests it today. `webui-transport-tck` (`AbstractTransportTck`) runs against both impls
and holds items 1, 3, the seq half of 2 and the union half of 5, with table-wide Clear and notification
fan-out. A green kit is not proof of the rest: Kafka's gap and duplicate handling is in
`KafkaTransportGapTest`, and the in-proc command replies in `InProcCommandTransportTest`.

1. Per-key ordering under concurrent multi-key publish.
2. Seq monotonicity, duplicate suppression, induced-gap reporting (drop a record in a test
   shim ⇒ exactly one `onGap`).
3. Snapshot watermark correctness: snapshot ⊕ post-watermark deltas ≡ direct final state
   (shared oracle with the TCK).
4. Command reply correlation under interleaving; at-most-once on redelivery.
5. Demand union semantics incl. UI-server death (TTL expiry).
6. Backpressure boundedness (D3): slow consumer never grows publisher memory unboundedly.

Kafka impl additionally runs under Testcontainers with broker kill/restart chaos.
