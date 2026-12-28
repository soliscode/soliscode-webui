# 01 — Executive Summary and Assumptions

## Summary

SolisCode WebUI is an application framework — not a single application — for building web-based,
data-dense, real-time UIs such as trading front ends, operational dashboards, and control systems.
It consists of:

1. **A server framework** (Java 25, Spring Boot): a UI-server tier that terminates client
   connections, manages subscriptions, evaluates metadata-defined virtual tables, conflates and
   throttles outbound updates, and routes commands; plus an adapter tier that hosts data-source
   plugins and normalizes external sources onto an internal bus.
2. **A client framework** (React, TypeScript): a metadata-driven application shell with a
   high-performance virtualized grid, real-time charts, docking layout across multiple top-level
   browser windows sharing one backend connection, themes, settings, notifications, and forms.
3. **A wire protocol** (SWP): a single bidirectional connection carrying subscriptions, deltas,
   queries, commands, metadata, and notifications, with Protobuf and JSON encodings, explicit
   sequencing, resume, and gap detection.
4. **An example application**: a financial market app (watchlists, order blotter, charts, order
   entry) that exercises the framework end-to-end and validates the SLOs.

The defining engineering constraint is the update funnel: up to 500k/sec inbound source updates
per cluster must be reduced — by subscription filtering, viewport windowing, and conflation — to
10–30 visual updates/sec per panel, while command round-trips stay under interactive latency
budgets even at peak load. The architecture therefore treats **flow control as a first-class
concern at every hop**: per-source inbound throttling, keyed conflation inside the view engine,
per-connection outbound scheduling with priority lanes (commands and acks preempt data), and
client-side render batching on the animation frame.

Applications are defined by **metadata, not code**: an Application Definition (JSON) describes
views, virtual tables, commands, menus, and settings. New views and tables can be deployed at
runtime by publishing new metadata — no client redeployment. Custom code enters through two
plugin surfaces: data-source plugins on the server (unified SPI covering subscribe, query, and
command capabilities) and view/component plugins on the client. **Dynamic loadability is a
first-class goal** (ADR-0021): both surfaces — plus custom virtual-table operators and standard
data-source loaders — are designed to load and update at runtime to the maximum safe extent, with
new *code* hot-deployable (no restart/reload) as the target end-state and a rolling restart as the
always-available fallback.

## Goals

- Sub-150 ms p95 visible data freshness for market-style data under normal load (full SLO set in
  [03-nfr-and-slos](03-nfr-and-slos.md)).
- 500 active heavy users / 2,500 connected users per deployment, scaling horizontally.
- Runtime-deployable application metadata; rolling server releases with minimal client downtime.
- Dynamic loadability across every extension surface (ADR-0021): metadata, standard-loader configs,
  data-source plugins, custom virtual-table operators, and client view plugins are loadable and
  updatable at runtime — new code hot-deployable without restart/reload as the target, rolling
  restart as the fallback.
- Minimal client CPU/memory via server-side windowing: the client holds only visible rows plus a
  small overscan buffer, regardless of subscribed result-set size.
- OSI-approved licenses only, throughout the stack.

## Explicit assumptions

Numbered for reference from other documents (A1, A2, …).

1. **A1 — Naming.** Working product name "SolisCode WebUI". Maven groupId `com.soliscode.webui`,
   Java packages `com.soliscode.webui.*`, npm scope `@soliscode/*`. Repository
   `github.com/soliscode/soliscode-webui`.
2. **A2 — License.** The framework itself is licensed Apache-2.0. All dependencies must carry
   OSI-approved licenses; copyleft (GPL/AGPL) dependencies are excluded from shipped artifacts but
   permitted in test/dev tooling that is not redistributed.
3. **A3 — Deployment portability.** No hard dependency on Kubernetes or any cloud. The system is
   delivered as OCI container images plus deployment descriptors; K8s manifests are provided as a
   reference deployment, not a requirement (ADR-0001).
4. **A4 — Browsers.** Evergreen Chrome, Edge, Firefox, and Safari ≥ 16.4 (the floor for
   SharedWorker support). No IE, no legacy Safari.
5. **A5 — Spring Boot 4.x / Spring Framework 7** on Java 25, using virtual threads for blocking
   paths and platform threads for the hot conflation/dispatch loops.
6. **A6 — Identity provider.** Keycloak is the development/test IdP; production supports any
   OIDC-compliant provider. The framework never implements its own credential storage.
7. **A7 — Downstream systems are out of scope.** Order management, control actuation, and other
   command targets are external systems reached through plugins; their latency is excluded from
   command SLOs (per the SLO definitions).
8. **A8 — Data model.** All streamed data is representable as keyed records (a stable primary key
   per row within a table). Sources without natural keys must have keys synthesized by their
   adapter plugin.
9. **A9 — Sizing baseline.** A "heavy user" means 4–8 top-level windows, 20–40 active panels,
   25k–100k subscribed rows. SLO arithmetic in doc 03 uses these numbers.
10. **A10 — Solo developer + AI agents.** The implementation plan (doc 14) is sequenced as
    vertical slices for one person driving AI-assisted implementation, with heavy test automation
    substituting for review capacity. No calendar commitments; ordering and acceptance criteria
    only.
11. **A11 — GitHub.** Source control and issue tracking are on GitHub
    (`git@github.com:soliscode/soliscode-webui.git`); every gate runs locally, with no CI (ADR-0056 D5).
12. **A12 — Time.** All servers run NTP-disciplined clocks; freshness SLOs are measured with
    one-way timestamps assuming ≤ 5 ms clock skew within a deployment, plus round-trip-based
    measurement from the client where skew cannot be assumed.

## Key decisions (with ADR references)

| Decision | Choice | ADR |
|----------|--------|-----|
| Deployment model | Portable containers; K8s as reference deployment only | ADR-0001 |
| Topology | Two-tier (adapter → bus → UI server) from day one; monolith wiring for dev/small deployments | ADR-0002 |
| Internal bus | Pluggable transport SPI; Kafka default in production, in-process in monolith | ADR-0003 |
| Wire format | Protobuf default, JSON negotiable per connection | ADR-0004 |
| Multi-window connection sharing | SharedWorker owning the socket; `navigator.locks` leader-election fallback with BroadcastChannel fan-out | ADR-0005 |
| Data grid | Custom grid on TanStack Table + TanStack Virtual | ADR-0006 |
| Charts | Apache ECharts behind a thin streaming wrapper | ADR-0007 |
| Docking layout | Dockview (MIT) | ADR-0008 |
| Plugin SPI | Unified data-source SPI with subscribe/query/command capabilities | ADR-0009 |
| Persistence | Repository SPI; standard SQL, H2 (test) / PostgreSQL (prod default); pluggable audit sink | ADR-0010 |
| AuthN/AuthZ | OIDC (Keycloak default); role-based, resource-level authorization | ADR-0011 |
| Server stack | Java 25 + Spring Boot 4, virtual threads, Jakarta WebSocket | ADR-0012 |
| Client stack | React 19 + TypeScript + Vite + pnpm; Ant Design for chrome; data plane outside React | ADR-0013 |
| Conflation strategy | Keyed last-value conflation with priority lanes, adaptive flush interval | ADR-0014 |
| Versioning | Semantic versioning; protocol and metadata schema versioned independently | ADR-0015 |
| Panel linking | Direct panel-to-panel links over FDC3-aligned context channels; client-only worker bus; metadata emit/consume | ADR-0016, ADR-0031 |
| Theming | Two-tier-editable semantic palette (~15 AntD-aligned anchors → component aliases; seeds optional Tier-0); user-owned editable themes | ADR-0017, ADR-0020 |
| UI composition | Panels as app-arranged layouts of typed views (table/chart/form/editor/custom); the user docks panels, not the views within them | ADR-0018 |
| Actions | Scoped affordance layer over commands (global/panel/view/row); uniform `{label, icon, description}` + per-container label-style (metadata default, user-overridable) | ADR-0019 |
| Dynamic loadability | Config-tier hot today; code-tier (plugin jars, view bundles, `TRANSFORM` operators) hot-deployable via one discover→drain→retire lifecycle; trusted operator artifacts, not sandboxed | ADR-0021 |
| Dialogs & panel access | Four user-selectable dialog presentations (floating/drawers/window) with metadata narrowing + settings-cascade persistence; panel access consolidates on the catalog dialog ("Add Panel"); `open-panel` menu items removed at metadataVersion 1.1 | ADR-0022 |