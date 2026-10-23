# 02 — Scope and Phases

## MVP scope (Phase 1)

The MVP is the smallest system that demonstrates the framework's defining capability — metadata-
driven, SLO-compliant real-time views — end to end, validated by the financial market example app.

### Server (MVP)

- UI server: connection gateway (WebSocket, SWP v1, Protobuf + JSON), session management with
  resume/gap detection, subscription manager, per-connection conflation and priority scheduling.
- View engine: server-side filter, sort, and viewport windowing over keyed tables; virtual tables
  with filter/project/join/aggregate operators defined in metadata.
- Unified data-source plugin SPI (subscribe / query / command capabilities) with three MVP
  plugins: SQL (JDBC), REST, and Kafka-consumer; plus a market-data simulator plugin for the
  example app and load testing.
- Transport SPI with both implementations: in-process (monolith mode) and Kafka (two-tier mode).
- Metadata service: load, validate, version, and hot-publish Application Definitions.
- Repository SPI over standard SQL (H2 test, PostgreSQL prod): workspaces, settings, user color
  themes (owner-scoped, ADR-0017), metadata, audit. Audit sink SPI with SQL implementation.
- Security: OIDC login (Keycloak), JWT validation on connect, token refresh over the socket,
  role-based resource authorization (views, tables, commands).
- Observability: SLF4J structured logging, Micrometer metrics (Prometheus format), OpenTelemetry
  tracing, user-action audit ingestion. Grafana reference dashboards.

### Client (MVP)

- Connection layer in a SharedWorker (leader-election fallback), protocol codec, auto-reconnect
  with resume, freshness/staleness tracking.
- Metadata-driven app shell: load Application Definition, render menus, open views as panels.
- Docking layout (Dockview) with multiple top-level windows sharing the connection; workspace
  save/restore.
- Grid component (custom, TanStack-based): virtualized rows, real-time cell updates with change
  flashing, sorting, filtering, searching, column show/hide/reorder/resize, column groups,
  editable columns, hierarchical (tree) rows with expand/collapse.
- Chart component (ECharts wrapper) with streaming append/update; line, bar, area (candlestick moved to the finance panel pack at the first public release, ADR-0045 D9)
  in MVP.
- Forms engine (metadata-driven fields + validation), used by order entry and settings.
- Notifications: toasts + notification panel (recent-notifications table); default sounds with
  user-customizable mapping.
- Theming: two-tier-editable semantic color themes (anchors → component aliases; light/dark) ×
  density themes (compact/normal/spacious), independent axes; user-owned themes (create/copy/edit/
  save, owner-only, live switch) alongside built-in and app themes (ADR-0017).
- Panel linking: direct panel-to-panel links (FDC3-aligned context) sharing selection context across panels
  and windows, metadata-driven emit/consume (ADR-0016).
- Settings framework: global settings dialog, per-view contributed settings, panel settings menu.
- Login/logout UX against Keycloak (OIDC Authorization Code + PKCE).

### Example app (MVP)

Market app: instrument watchlist (high-rate updates), order blotter (hierarchical:
order → executions), price chart panel, order-entry form with command ack/reject lifecycle,
notifications on fills, and **panel linking** (selecting a symbol in the watchlist re-points the
chart and blotter linked to the watchlist). Backed by the simulator plugin with configurable rates
for SLO validation.

### MVP acceptance gate

All SLOs in doc 03 demonstrated against the example app under the doc-13 load model, in two-tier
deployment, including reconnect/resume and a rolling UI-server upgrade with **no silent data
loss**: affected views recover via explicit GAP + re-snapshot, staleness is signaled per L9, and
in-flight commands surface as UNKNOWN outcome (R12) — per ADR-0002 and the doc 11 failure table.

## Phase 2 — Hardening and breadth

- Additional chart types, one tracked feature per type (gauge/pie/scatter/heatmap first — features/charts.md T2, #122).
- Text/code editor component (Monaco) and editor-backed views.
- Additional data-source plugins: document DB (MongoDB), time-series (e.g. TimescaleDB/InfluxDB),
  RabbitMQ.
- Virtual table enhancements: multi-stage aggregations, table-table joins beyond stream-table,
  window functions.
- Query paging/cursors for very large on-demand result sets.
- Per-panel data export (CSV), printing.
- Settings sync conflict handling across concurrent sessions.
- Theme sharing between users (copy semantics, shared "owned-resource" primitive) and admin
  app-wide theme promotion.
- Panel-linking breadth: action **intents** (open-view / `raiseIntent`) and more context types
  (time-range, filter/scope, position/order/portfolio).
- Admin UI: metadata publishing workflow, session/subscription inspector, kill-switch per source.
- ClickHouse/OpenSearch audit sink implementation; audit query UI.
- **Dynamic loadability, config + code tiers** (ADR-0021, [dynamic-loading.md](../features/dynamic-loading.md)):
  runtime source reconciliation and config hot-patch (Plugin Host as a `MetadataChangeListener`);
  hot data-source plugin classloader lifecycle (load → drain → unload, no adapter restart, metered
  retirement); live panel re-adoption of additive definition changes (O8).

## Phase 3 — Desktop and ecosystem

- Electron container with native multi-window (connection in main process), tray, auto-update.
- OpenFin / Interop.io support: FDC3 intents and **external** channel linking — a bridge exposing
  the in-app context channels (ADR-0016) to other desktop apps, not a reimplementation.
- Client view-plugin SDK (ADR-0021): third-party panel types loaded at runtime from
  metadata-referenced, content-hashed ES-module bundles via direct native dynamic `import()`
  (self-hosted / proxied same-origin by default; not Webpack Module Federation and not runtime
  import-map mutation), behind a versioned component contract.
- Custom virtual-table operator plugins: a `TRANSFORM` SPI capability (ADR-0021) hosting
  plugin-supplied keyed-stream operators in a `{ "op": "plugin" }` pipeline stage — the hot code
  escape hatch that keeps the declarative operator set closed (R7).
- Graph database and NoSQL plugins.
- Row/field-level entitlements (designed-for hook exists from MVP; see doc 09).
- Multi-deployment federation (one client, views from multiple clusters).

## Out of scope (no current phase)

- Mobile/touch-first layouts; offline operation.
- Server-side rendering; SEO concerns.
- Built-in credential storage or user management (delegated to the IdP).
- Workflow/BPM, scheduling, or general application logic hosting — the framework hosts views and
  routes commands; business logic lives in downstream systems behind plugins.
- Historical data warehousing; the framework queries stores, it is not one.
- Collaborative editing (shared cursors, CRDTs).
- Internationalization beyond externalized strings (full l10n/RTL deferred indefinitely).