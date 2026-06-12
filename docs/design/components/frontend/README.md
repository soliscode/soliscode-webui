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
| [theme-engine](theme-engine.md) | Color/density token sets as CSS custom properties, metadata themes, AntD bridge |
| [settings-framework](settings-framework.md) | Settings registry, scope cascade, schema-driven rendering, live propagation |
| [notification-center](notification-center.md) | Notification store, toasts, notification panel view, sound engine, Web Notifications |
| [forms-engine](forms-engine.md) | Metadata-driven AntD form generation, validation, command submission lifecycle |
| [app-shell](app-shell.md) | Boot sequence, metadata interpreter, METADATA_UPDATE adoption, error boundaries, telemetry |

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
| theme-engine | `@soliscode/theme` |
| settings-framework | `@soliscode/settings` |
| app-shell | `@soliscode/app-shell` |
| (generated SWP types + codec) | `@soliscode/protocol` — no separate design doc; generated from `protocol/swp/` via Buf |

## Dependency direction

`protocol` ← `connection` ← `data` ← `components`/`layout`/`theme`/`settings` ← `app-shell`.
Lower packages never import React except `components`/`layout`/`app-shell`; `connection` and
`data` are plain TypeScript and run partly in the SharedWorker (no DOM access).
