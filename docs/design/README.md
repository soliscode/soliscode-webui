# SolisCode WebUI — Design Documentation

SolisCode WebUI is a web-based application framework for real-time, data-dense applications:
financial market apps, operational dashboards, and control systems.

This tree is the complete design, suitable for driving implementation.

## Reading order

Start with `system/`, in numbered order. ADRs in `decisions/` record the rationale for the major
choices referenced throughout. Feature specs, component designs, and module designs elaborate the
system docs and are the working references during implementation.

## Structure

| Folder        | Contents |
|---------------|----------|
| `system/`     | Architecture and general design docs (numbered, read in order) |
| `features/`   | Feature specifications (user-visible behavior) |
| `decisions/`  | Architecture Decision Records (ADRs) |
| `components/` | Component designs (`frontend/`, `backend/`) |
| `modules/`    | Module designs (Maven modules, npm packages) |

## System documents

| Doc | Contents |
|-----|----------|
| [01-executive-summary](system/01-executive-summary.md) | Summary, goals, explicit assumptions |
| [02-scope-and-phases](system/02-scope-and-phases.md) | MVP scope, later phases, out of scope |
| [03-nfr-and-slos](system/03-nfr-and-slos.md) | Measurable non-functional requirements and SLOs |
| [04-system-architecture](system/04-system-architecture.md) | Tiers, components, responsibilities, data flow |
| [05-frontend-architecture](system/05-frontend-architecture.md) | Client layers, state model, windowing, rendering |
| [06-backend-architecture](system/06-backend-architecture.md) | Services, plugin SPI, virtual tables, conflation |
| [07-metadata-schema](system/07-metadata-schema.md) | Application-definition metadata with JSON examples |
| [08-protocol](system/08-protocol.md) | SWP — the bidirectional client/server protocol |
| [09-security](system/09-security.md) | Authentication, authorization, transport security |
| [10-observability-and-audit](system/10-observability-and-audit.md) | Logging, metrics, tracing, user-action audit |
| [11-deployment-and-operations](system/11-deployment-and-operations.md) | Scaling, rolling upgrades, failure recovery |
| [12-monorepo-layout](system/12-monorepo-layout.md) | Repository, Maven modules, npm packages, build |
| [13-testing-strategy](system/13-testing-strategy.md) | Unit, integration, performance, browser, security testing |
| [14-implementation-plan](system/14-implementation-plan.md) | Sequenced milestones, tasks, acceptance criteria |
| [15-open-questions-and-risks](system/15-open-questions-and-risks.md) | Unresolved questions and risk register |
| [16-first-public-release](system/16-first-public-release.md) | First public release: goals, panel catalog, publishing, blockers |

## Canonical vocabulary

Used consistently across all documents:

- **Client** — browser (or Electron/OpenFin) application; possibly multiple top-level windows.
- **UI Server** — the gateway tier a client connects to over a single WebSocket.
- **Adapter Server** — the source tier hosting data-source plugins (two-tier mode).
- **Internal Bus** — pluggable transport between tiers; Kafka in production, in-process in monolith mode.
- **SWP** — SolisCode Wire Protocol, the bidirectional client/server protocol.
- **Record** — a keyed row `{tableId, key, fields}`; **RecordDelta** — upsert/patch/delete.
- **Table** — a named, keyed, typed stream of Records (source table or virtual table).
- **View** — a typed leaf inside a panel (`table | chart | form | editor | custom`) projecting a
  table or command: for table views, filter, sort, viewport window.
- **Panel** — a dockable unit that lays out one or more views (a split tree the application
  arranges; the user docks and resizes panels but not the views within one); **Workspace** — a
  saved layout + per-view panel state.
- **Application Definition** — versioned JSON metadata describing an application's panels (and
  their views), tables, commands, and settings; interpreted by the client at runtime.