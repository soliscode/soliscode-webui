# Backend Component Designs

Component-level designs for the UI Server and Adapter Server tiers. Each document elaborates
[06-backend-architecture](../../system/06-backend-architecture.md) (the governing doc) and
[04-system-architecture](../../system/04-system-architecture.md); none contradicts them. SLO ids
(L*, C*, D*, O*, R*, Q*) reference [03-nfr-and-slos](../../system/03-nfr-and-slos.md); protocol
message names reference [08-protocol](../../system/08-protocol.md); metadata structures reference
[07-metadata-schema](../../system/07-metadata-schema.md).

## Documents

| Doc | Component | One-liner |
|-----|-----------|-----------|
| [gateway](gateway.md) | Connection Gateway | WebSocket termination, SWP encoding negotiation, handshake auth, per-connection prioritized writer. |
| [session-manager](session-manager.md) | Session Manager | Session lifecycle, resume buffers and sequence tracking, token refresh, draining, session rate limits. |
| [subscription-manager](subscription-manager.md) | Subscription Manager | Subscription registry, authorization, demand reference-counting, materialization triggering, viewport routing. |
| [view-engine](view-engine.md) | View Engine | Materialized tables, virtual-table DAG evaluation, per-view filter/sort/viewport windowing, tree views. |
| [conflation-scheduler](conflation-scheduler.md) | Conflation Scheduler | Per-connection keyed last-value conflation, priority lanes, adaptive cadence, bounded backpressure. |
| [command-router](command-router.md) | Command Router | Command validation, correlation/idempotency, transport routing, lifecycle tracking, L4 budget. |
| [plugin-spi](plugin-spi.md) | Data-Source Plugin SPI | The unified capability-based plugin interface set, threading contract, SPI versioning, TCK. |
| [plugin-host](plugin-host.md) | Plugin Host | Adapter-role plugin discovery, source instantiation, supervision, inbound throttle, snapshots, leases. |
| [transport-spi](transport-spi.md) | Transport SPI | Internal Bus abstraction: record streams, snapshots, commands, demand; Kafka and in-proc mappings. |
| [metadata-service](metadata-service.md) | Metadata Service | Application Definition storage, publish/validate pipeline, runtime updates, entitlement filtering. |
| [repository-and-audit](repository-and-audit.md) | Repository + Audit | Repository SPI, standard-SQL implementation, Flyway discipline; AuditSink SPI and SQL sink. |
| [notification-service](notification-service.md) | Notification Service | Server-originated notifications: sources, entitlement-aware fan-out, recent-notification persistence. |

## Component-to-Maven-module map

Modules per [12-monorepo-layout](../../system/12-monorepo-layout.md). Several protocol-facing
components share `webui-session` (doc 12 defines no dedicated modules for the Subscription
Manager or Notification Service; they live where their state lives).

| Component | Maven module(s) |
|-----------|-----------------|
| Connection Gateway | `webui-gateway` (uses `webui-protocol`, `webui-security`) |
| Session Manager | `webui-session` |
| Subscription Manager | `webui-session` (interfaces into `webui-view-engine`) |
| View Engine | `webui-view-engine` |
| Conflation Scheduler | `webui-conflation` |
| Command Router | `webui-command` |
| Data-Source Plugin SPI | `webui-datasource-spi` |
| Data-Source Plugin TCK | `webui-datasource-tck` (ADR-0037) |
| Plugin Host | `webui-plugin-host` (adapter role; bundled plugins under `server/plugins/`) |
| Transport SPI | `webui-transport-spi`, contract suite `webui-transport-tck` (ADR-0037), impls `webui-transport-kafka`, `webui-transport-inproc` |
| Metadata Service | `webui-metadata` |
| Repositories | `webui-repository-spi`, `webui-repository-sql` |
| Audit | `webui-audit` |
| Notification Service | `webui-session` (delivery), persistence via `webui-repository-*` |
| Security primitives (JWKS, RBAC, rate limits) | `webui-security` |
| Metric names, tracing, log conventions | `webui-observability` |
| Assemblies | `webui-server-app`, `webui-adapter-app`, `webui-monolith-app` |

## Conventions used in these documents

- Java snippets are illustrative signatures, not final code; records and sealed interfaces follow
  the record model in doc 06.
- "Hot path" means the per-record flow: bus consume → view-engine apply → conflation → writer.
  Hot-path components run on platform-thread event loops; request-shaped work runs on virtual
  threads (doc 06, threading).
- All queues named in these documents are bounded with a stated shed policy (D3).
