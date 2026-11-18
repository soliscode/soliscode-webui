# Feature Specifications

User-visible behavior of the SolisCode WebUI framework, elaborating the system design in
[../system/](../system/01-executive-summary.md). Each spec states its phase, numbered functional
behaviors (T*n*) for test traceability, relevant SLOs from
[../system/03-nfr-and-slos.md](../system/03-nfr-and-slos.md), and its Application Definition
surface per [../system/07-metadata-schema.md](../system/07-metadata-schema.md).

## Index

| Spec | Summary | Phase |
|------|---------|-------|
| [tables.md](tables.md) | Virtualized real-time grid: flashing conflated updates, server-side sort/filter/search, column layout/groups, editable columns, tree rows, selection, keyboard | MVP |
| [charts.md](charts.md) | ECharts-based streaming charts: shared streaming/zoom/legend behavior + the type catalog; per-type specs under [charts/](charts/) (one doc per type, #127) | MVP (line/bar/area); Phase 2 (per-type catalog, charts.md T2/#122) |
| [packs/](packs/) | Panel-pack view types (ADR-0045), the finance pack: [finance-candlestick.md](packs/finance-candlestick.md) — OHLC bars + volume pane; [finance-order-book.md](packs/finance-order-book.md) — one instrument's bid and ask levels, and the book panels' shared draw rule; [finance-depth-chart.md](packs/finance-depth-chart.md) — cumulative bid and ask depth against price; [finance-time-and-sales.md](packs/finance-time-and-sales.md) — the trade tape; [finance-depth-ladder.md](packs/finance-depth-ladder.md) — the price ladder | first public release (#274, #295, #296, #297, #298) |
| [kpi-tile.md](kpi-tile.md) | The KPI or stat tile (`kpi`): one value, its change against a reference, a trend line; a core type declared on the panel contract (ADR-0052) | first public release (#278) |
| [markdown-panel.md](markdown-panel.md) | The Markdown or text panel (`markdown`): one string column of one row as Markdown or plain text, with no HTML sink; a core type declared on the panel contract (ADR-0052) | first public release (#279) |
| [layout-and-windowing.md](layout-and-windowing.md) | Dockview panels (tabs/splits/float/drag-dock), multiple top-level windows on one connection, panel moves, panel header anatomy | MVP |
| [workspaces.md](workspaces.md) | Named workspaces, autosave, restore SLOs (L7/L8), per-panel view state, default from metadata, multi-device | MVP |
| [themes.md](themes.md) | Independent color × density axes; two-tier-editable semantic palette (anchors → component aliases; seeds optional); built-in/app/user-owned themes; light/dark, OS sync, WCAG 2.1 AA | MVP (sharing Phase 2) |
| [panel-linking.md](panel-linking.md) | Direct panel-to-panel links (FDC3-aligned context) sharing selection across panels/windows; metadata-driven emit/consume; client-only bus | MVP (intents/external FDC3 bridge later) |
| [notifications-and-sounds.md](notifications-and-sounds.md) | Severity-modeled notifications: rate-limited toasts, notification panel, customizable event-class sounds | MVP |
| [forms.md](forms.md) | Metadata-driven fields/forms mirroring command param schemas; full command lifecycle UX | MVP |
| [editors.md](editors.md) | Monaco text/code editor panels with save-as-command flow | Phase 2 |
| [settings.md](settings.md) | Scoped settings cascade, global dialog, view-contributed settings, panel settings menu, live propagation | MVP |
| [authentication-ux.md](authentication-ux.md) | OIDC login/logout UX, silent re-auth, reconnect/DRAINING/stale-session behavior, IdP error states | MVP |
| [alerts.md](alerts.md) | Alerts as server-raised notifications; display + sounds only in MVP, condition definition in Phase 2 | Thin MVP; Phase 2 |
| [dynamic-loading.md](dynamic-loading.md) | Hot deployment across all extension surfaces: config-tier (metadata/source config) vs code-tier (plugin jars, view bundles, `TRANSFORM` operators); the explicit live-vs-restart contract | MVP config-tier; Phase 2/3 code-tier |

## Requirements traceability (front-end bullets of [../design_prompt.md](../design_prompt.md))

| Requirement | Spec |
|-------------|------|
| Multiple panels in multiple top-level windows sharing one connection; user-customizable layout | [layout-and-windowing.md](layout-and-windowing.md), [workspaces.md](workspaces.md) |
| Multiple customizable themes; independent color (light/dark) and spacing axes | [themes.md](themes.md) |
| Panel linking — share selection/context between linked panels and windows (new feature) | [panel-linking.md](panel-linking.md) |
| Tables: efficient real-time updates; sort/filter/search; column layout; editable columns; column groups; hierarchical expand/collapse | [tables.md](tables.md) |
| Charts: efficient real-time updates; large variety of types | [charts.md](charts.md) |
| Text/code editors | [editors.md](editors.md) |
| Fields and forms | [forms.md](forms.md) |
| Alerts and notifications: toasts; notification panel | [notifications-and-sounds.md](notifications-and-sounds.md), [alerts.md](alerts.md) |
| Sounds: defaults, user-customizable | [notifications-and-sounds.md](notifications-and-sounds.md) |
| Secure login/logout; multiple auth providers (Keycloak default) | [authentication-ux.md](authentication-ux.md) |
| Settings framework: global dialog via window menu; views contribute settings; panel settings menu | [settings.md](settings.md) |
| Data windowing / minimal client load; reactive real-time updates | [tables.md](tables.md), [charts.md](charts.md) (per [../system/05-frontend-architecture.md](../system/05-frontend-architecture.md)) |

Front-end *architecture* bullets (reactive framework, observability, browser targets,
Electron/OpenFin) are covered by
[../system/05-frontend-architecture.md](../system/05-frontend-architecture.md) and
[../system/02-scope-and-phases.md](../system/02-scope-and-phases.md) rather than feature specs.
