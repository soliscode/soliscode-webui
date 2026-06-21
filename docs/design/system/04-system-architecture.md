# 04 — System Architecture

## Overview

Three tiers plus a pluggable internal bus. In **two-tier mode** (production) the tiers run as
separate services; in **monolith mode** (dev, tests, small deployments) the same components are
wired in one process via the in-process transport (ADR-0002, ADR-0003).

```mermaid
flowchart TB
    subgraph CLIENT["Client (per user)"]
        WIN["Window 1..N<br/>(React app shell, panels)"]
        SW["SharedWorker: connection owner, codec, resume,<br/>subscription registry"]
        WIN <-- "MessagePort (per window)" --> SW
    end

    SW <-- "1 WebSocket — SWP (Protobuf or JSON) via LB (sticky)" --> GW

    subgraph UIS["UI Server (×N)"]
        GW["Connection Gateway → Session Manager → Subscription Manager"]
        VE["View Engine<br/>(virtual tables, filter/sort/window)"]
        CS["Conflation Scheduler<br/>(per-connection, priority lanes)"]
        SVC["Command Router · Metadata Service ·<br/>Workspace/Settings/Theme · Audit ingest"]
        GW --- VE
        VE --- CS
        GW --- SVC
    end

    UIS <-- "Transport SPI (subscribe / command)" --> BUS
    UIS -- "Repository SPI" --> DB[("SQL store<br/>(H2 / PostgreSQL)")]

    subgraph BUS["Internal Bus (Kafka or in-proc)"]
        TOPICS["record topics (partitioned by table/key) · command topics"]
    end

    BUS <--> ADP

    subgraph ADP["Adapter Server (×M)"]
        PH["Plugin Host: data-source plugins<br/>(SQL, REST, Kafka, simulator, …)"]
        TH["inbound throttling · normalization · snapshot service"]
        PH --- TH
    end

    ADP --> EXT["external sources & downstream systems"]
```

## Component responsibilities

### Client tier

| Component | Responsibility |
|-----------|----------------|
| **SharedWorker connection layer** | Owns the single WebSocket per browser profile; encodes/decodes SWP; reconnect + resume; routes messages to windows by subscription id; tracks freshness/staleness; falls back to leader election where SharedWorker is unavailable (ADR-0005). |
| **App shell** | Loads Application Definition metadata; renders top-level chrome (menus, settings, notifications); instantiates panels (each laying out one or more views); owns workspace save/restore. |
| **Data layer** | Per-panel row stores living outside React; applies deltas off the render path; exposes viewport-windowed bindings to renderers; flushes on `requestAnimationFrame`. |
| **Component library** | Grid, charts, forms, editors, notification center, theming — designed for delta-driven updates (doc 05). |

### UI Server tier

| Component | Responsibility |
|-----------|----------------|
| **Connection Gateway** | WebSocket termination, SWP framing/encoding negotiation, authn on handshake, per-connection outbound writer. |
| **Session Manager** | Session lifecycle, resume buffers + sequence tracking, token refresh, session-scoped rate limits. |
| **Subscription Manager** | Maps client view subscriptions to table demand; reference-counts demand toward the bus; enforces authorization and row-count limits. |
| **View Engine** | Maintains materialized keyed tables from bus records; evaluates metadata-defined virtual tables (filter/project/join/aggregate) incrementally; per-view sort/filter/viewport windowing; emits view deltas. |
| **Conflation Scheduler** | Per-connection keyed last-value conflation, priority lanes (D1), adaptive cadence, bounded queues (ADR-0014). |
| **Command Router** | Validates commands against metadata + roles, assigns correlation ids, routes to the owning plugin via the transport, tracks ack/result lifecycle, enforces L4 overhead budget. |
| **Metadata Service** | Stores, validates, versions Application Definitions; serves them on connect; pushes updates to subscribed clients. |
| **Workspace/Settings/Theme Service** | Owner-scoped CRUD for workspaces, user settings, and user color themes (ADR-0017) via the Repository SPI; one `WS_*` resource family with a `workspace\|setting\|theme` kind. |
| **Audit ingest** | Receives batched client user-action events; enriches (session, user, server time); writes via Audit Sink SPI. |
| **Notification Service** | Server-originated notifications (system + plugin-raised) fanned out to entitled sessions. |

### Adapter tier

| Component | Responsibility |
|-----------|----------------|
| **Plugin Host** | Loads/configures data-source plugins from metadata; supervises lifecycle and health; isolates plugin failures. |
| **Data-source plugins** | Unified SPI (ADR-0009): capabilities `subscribe` (stream records), `query` (on-demand), `command` (execute + ack/result). Normalize source data to keyed Records with a declared schema. |
| **Inbound throttle** | Per-source rate limiting and coalescing before the bus (requirement: per-source inbound throttling). |
| **Snapshot service** | Serves current-state snapshots for new subscriptions (from plugin or adapter-side cache) so UI servers can join a stream mid-flight. |

### Internal bus (Transport SPI)

Abstracts: record streams per table (partitioned by record key), snapshot request/response,
command request/response, and demand signaling (which tables need to flow). Implementations:

- **Kafka** (production default): record topics keyed by record key for per-key ordering;
  compacted snapshot topics where applicable; command topics + reply topics with correlation ids.
- **In-process** (monolith): direct queues between plugin host and view engine; identical
  semantics, used by integration tests to validate the SPI contract.

## Data flow walkthroughs

### Subscribe + stream (hot path)

1. Panel opens → for each table/chart view it lays out, the window sends
   `SUBSCRIBE {tableRef, filter, sort, viewport}` via SharedWorker.
2. Subscription Manager authorizes (role vs table/view resource), registers demand. If the table
   is not yet materialized on this UI server, it requests a snapshot via the transport and begins
   consuming the record stream (snapshot-then-deltas with sequence reconciliation).
3. View Engine materializes the table (or reuses it — tables are shared across sessions),
   evaluates the view (filter → virtual-table operators → sort → viewport), emits
   `SNAPSHOT` rows for the viewport, then incremental `DELTA`s.
4. Conflation Scheduler conflates per (subscription, key), flushes at the session cadence into
   the connection writer; the data lane yields to command/control lanes.
5. SharedWorker routes to the owning window; data layer applies deltas to the panel store; grid
   renders changed cells on next animation frame.

Scroll/sort/filter changes send `VIEWPORT`/`SUBSCRIBE_UPDATE` — the server recomputes membership
and sends only the new window's rows (windowing keeps client memory at O(viewport), not O(rows)).

### Command (order entry)

1. Form submits → `COMMAND {commandId, correlationId, params}` (command lane, head of line).
2. Command Router: validate against metadata schema + role; audit; route via transport to the
   plugin owning the command; immediately send `COMMAND_ACK {received}` if routing succeeded.
3. Plugin executes against the downstream system; result/reject flows back on the reply topic →
   `COMMAND_RESULT`/`COMMAND_REJECT` to the client; lifecycle timeouts produce explicit
   `COMMAND_TIMEOUT` status (never silence).
4. Resulting state changes (e.g. new order row) arrive independently through the data path.

### On-demand query

`QUERY` → Subscription Manager routes to plugin `query` capability → results stream back in
chunked `QUERY_RESULT` pages (bounded page size); cancellable via `QUERY_CANCEL`. Queries share
the data lane but are windowed and never conflated.

### Metadata update at runtime

Admin publishes Application Definition vN+1 → Metadata Service validates → persists → pushes
`METADATA_UPDATE` to connected clients entitled to the app → client adopts additive changes live
(new panels appear in menus); breaking changes mark affected open panels for reload-on-demand.

## Scaling model

- **UI servers** scale horizontally; clients land via LB with session affinity. Each UI server
  materializes only tables demanded by its clients. Worst case every server materializes the same
  hot tables — acceptable because materialization is O(table size) memory and the bus fans out
  cheaply; per-key ordering comes from bus partitioning.
- **Adapters** scale by source: partition sources (or source partitions) across adapter instances
  via static assignment in metadata (MVP) — e.g. Kafka-source plugins scale naturally with
  consumer groups. Dynamic rebalancing is Phase 2.
- **Resume on failover**: resume buffers are per-UI-server (in-memory). If a client resumes on a
  different instance, sequence continuity cannot be proven → explicit gap → snapshot re-sync
  (meets O3 without shared session state; see doc 11).

## Where requirements land

| Requirement | Where satisfied |
|-------------|-----------------|
| Single bidirectional connection | Gateway + SharedWorker (docs 05, 08) |
| Optional second connection for performance | SWP supports an auxiliary data-only socket per session (doc 08, §multiplexing); off by default |
| Minimize client CPU/memory | Server-side windowing + conflation; client data plane outside React (doc 05) |
| Runtime view deployment | Metadata Service + `METADATA_UPDATE` (doc 07) |
| Pub/sub + on-demand queries | Subscribe and Query flows above |
| Multiple wire formats | SWP encoding negotiation (doc 08) |
| Per-source and per-client throttling | Adapter inbound throttle; Conflation Scheduler |
| Virtual tables at runtime | View Engine + metadata table definitions (docs 06, 07) |
| Observability | Doc 10 |
| Rolling releases | Doc 11 |