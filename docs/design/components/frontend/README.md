# Frontend Component Designs

These documents elaborate [05 — Frontend Architecture](../../system/05-frontend-architecture.md).
Each design covers one client component: its public interface, internal design, interactions with
the [SWP protocol](../../system/08-protocol.md) and the
[Application Definition metadata](../../system/07-metadata-schema.md), failure modes, and how it
meets its [SLOs](../../system/03-nfr-and-slos.md).

## Documents

| Doc | One-liner |
|-----|-----------|
| [connection](connection.md) | SharedWorker connection layer: one WebSocket per client, SWP codec, reconnect/resume, token custody, multi-window fan-out |
| [data-layer](data-layer.md) | PanelStore row maps, delta application, rAF flush scheduler, CommandTracker, series buffers |
| [grid](grid.md) | Custom high-rate grid: TanStack headless model + virtualizer, imperative cell updates, editing, hierarchy |
| [charts](charts.md) | ECharts wrapper: streaming series updates, metadata-driven bindings, token-derived theming |
| [layout-manager](layout-manager.md) | Dockview integration: dock trees, panel host contract, multi-window moves, workspace serialization |
| [theme-engine](theme-engine.md) | Two-tier-editable semantic palette (anchors → component aliases; optional seed→ramp) via CSS `var()` chains, density axis, user-theme editor + store, AntD/ECharts bridge |
| [panel-linking](panel-linking.md) | Client-only context links (FDC3-aligned): a panel follows the panels it is linked to, cross-window worker bus, retention + echo-suppression, metadata emit/consume |
| [settings-framework](settings-framework.md) | Settings registry, scope cascade, schema-driven rendering, live propagation |
| [actions-framework](actions-framework.md) | Scoped user-invocable actions (global/panel/view/row) over commands/built-ins/navigation/intents: registry, context binding, placement, enablement, lifecycle + uniform label/icon/description presentation with per-container label-style — **ADR-0019 (Accepted)** |
| [notification-center](notification-center.md) | Notification store, toasts, notification panel view, sound engine, Web Notifications |
| [forms-engine](forms-engine.md) | Metadata-driven AntD form generation, validation, command submission lifecycle |
| [app-shell](app-shell.md) | Boot sequence, metadata interpreter, METADATA_UPDATE adoption, error boundaries, telemetry |
| [dialogs](dialogs.md) | Dialog framework: fixed dialog table, four presentations (floating/drawers/detached window), metadata narrowing, settings-cascade persistence, catalog dialog — **ADR-0022 (Accepted)** |

## Component → npm package map

Packages are defined in [12 — Monorepo Layout](../../system/12-monorepo-layout.md)
(`client/packages/`, npm scope `@soliscode`). All version in lockstep with the repo release.

| Component design | Package |
|------------------|---------|
| connection | `@soliscode/connection` (codec from `@soliscode/protocol`) |
| data-layer | `@soliscode/data` |
| grid | `@soliscode/components` |
| charts | `@soliscode/components` |
| forms-engine | `@soliscode/components` |
| notification-center | `@soliscode/components` |
| layout-manager | `@soliscode/layout` |
| dialogs | `@soliscode/app-shell` (host + dialog table; AntD Modal/Drawer primitives) |
| panel-linking | `@soliscode/connection` (worker bus core) + `@soliscode/data` (context model + consume) + `@soliscode/layout` (header control) + `@soliscode/app-shell` (emit/metadata) |
| theme-engine | `@soliscode/theme` |
| settings-framework | `@soliscode/settings` |
| actions-framework | `@soliscode/app-shell` (registry/interpreter) + `@soliscode/layout` (placement/context) + `@soliscode/components` (rendering); reuses `@soliscode/data` (CommandTracker) |
| app-shell | `@soliscode/app-shell` |
| (generated SWP types + codec) | `@soliscode/protocol` — no separate design doc; generated from `protocol/swp/` via Buf |

## Dependency direction

`protocol` ← `connection` ← `data` ← `components`/`layout`/`theme`/`settings` ← `app-shell`
(authoritative edge list: [../../modules/README.md](../../modules/README.md)). `protocol`,
`connection`, and `data` are React-free plain TypeScript; `components`, `layout`, `settings`,
`theme`, and `app-shell` use React (hooks/chrome, React as a peer dependency). **Only
`connection` owns SharedWorker code** — the worker hosts the SWP socket, subscription registry,
and the panel-linking bus core; `data` runs in the window and reaches the worker through
`connection`'s proxies.
