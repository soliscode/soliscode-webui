# Module Designs — Client Packages (@soliscode/*)

pnpm workspace packages; each builds with **Vite lib mode (ESM only)**, TypeScript strict,
versions in lockstep with the repo release
([../system/12-monorepo-layout.md](../system/12-monorepo-layout.md)). Allowed dependency edges
are in [README.md](README.md) — anything not listed there is forbidden. React and AntD are
peerDependencies wherever used. Architecture context:
[../system/05-frontend-architecture.md](../system/05-frontend-architecture.md).

### @soliscode/protocol

- **Purpose**: generated SWP TypeScript (Protobuf-ES) + the codec (Protobuf and JSON
  encodings) — see [protocol.md](protocol.md).
- **Public exports**: message types, `MsgType`, `SwpCodec` (encode/decode `Frame`),
  protocol-version constants. `src/gen/**` is re-exported through a stable index; deep imports
  forbidden.
- **Dependencies**: none internal; `@bufbuild/protobuf`.
- **Testing**: Vitest running the shared vector suite (`protocol/swp/vectors/`) — codec
  round-trips and pinned wire bytes.

### @soliscode/connection

- **Purpose**: connection ownership — SharedWorker host, per-window client, reconnect/resume,
  leader-election fallback, auth-token holding (doc 05 §Connection layer; ADR-0005).
- **Public exports**: `ConnectionClient` (container-agnostic window API: subscribe, query,
  command, request/response, connection-state events), `ConnectionHost` interface (browser
  SharedWorker impl provided; Electron/OpenFin supply their own), `createSharedWorkerHost`,
  resume/freshness state types.
- **Internal**: worker script, subscription registry (subId → windowId), backoff machinery,
  `navigator.locks` leader election, OIDC token storage.
- **Dependencies**: `@soliscode/protocol`.
- **Testing**: Vitest with mocked WebSocket/MessagePort/locks — reconnect/resume state
  machine, leader-election machine, gap handling; real multi-window behavior covered by
  Playwright in dev-harness.

### @soliscode/data

- **Purpose**: the data plane outside React — panel stores, view models, command tracking
  (doc 05 §State model).
- **Public exports**: `PanelStore` (keyed viewport row map, O(delta) apply,
  `subscribe(listener)`, `useViewportRows()` snapshot-on-rAF hook), series buffers with LTTB
  downsampling, `CommandTracker` (`sent → acked → result|reject|timeout`), the per-window rAF
  flush scheduler (with long-frame skip policy).
- **Internal**: delta queues, row-order index maintenance, frame-budget heuristics.
- **Dependencies**: `@soliscode/connection`, `@soliscode/protocol`.
- **Testing**: Vitest property-style tests — delta application equals batch recompute;
  command-tracker lifecycle; scheduler tests with mocked rAF.

### @soliscode/components

- **Purpose**: delta-driven component library — grid, charts, forms, editors, notification
  center.
- **Public exports**: `Grid` (TanStack Table/Virtual + imperative cell writers keyed by
  `(rowKey, columnId)`, `textContent` only), `Chart` (ECharts incremental), metadata-driven
  `CommandForm`, `Editor`, `NotificationCenter` + toast pipeline, panel status strip
  (live/stale/gap-recovering/error), cell formatters (`price`, `compactInt`, …).
- **Internal**: row-element pooling, flash batching, sound playback (`AudioContext`,
  per-class throttles), ECharts option assembly.
- **Dependencies**: `@soliscode/data`, `@soliscode/theme`, `@soliscode/protocol`; peers:
  React, AntD, echarts, TanStack.
- **Testing**: Vitest + Testing Library (forms, notifications, status strip); grid delta
  rendering via jsdom unit tests; visual/perf behavior via Playwright in dev-harness
  (screenshots per theme-axis combination).

### @soliscode/layout

- **Purpose**: Dockview integration and the multi-window manager (doc 05 §Layout and
  windowing).
- **Public exports**: `DockHost`, panel host registration, `WindowManager`
  (`window.open` lifecycle, window registry synced via worker, move-panel-across-windows),
  workspace serialize/restore (`{windows, panels}` shape), restore prompt component.
- **Internal**: Dockview adapter, panel-state (de)serialization, popup-blocker handling.
- **Dependencies**: `@soliscode/connection` (window registry sync, workspace persistence
  calls), `@soliscode/theme`; peers: React, dockview.
- **Testing**: Vitest for serialize/restore round-trip and registry logic; multi-window and
  drag/dock flows in Playwright (Chromium + Firefox + WebKit).

### @soliscode/theme

- **Purpose**: the two theme axes — color and density — as CSS custom-property token sets,
  plus the AntD ConfigProvider bridge (doc 05 §Theming).
- **Public exports**: `applyTheme(colorTheme, densityTheme)`, token-set types (matching
  metadata `themes` entries), `useTheme`, AntD token mapping, built-in
  `light/dark × compact/normal/spacious`, OS dark-mode sync helper.
- **Internal**: token → AntD mapping tables, `:root` variable writer.
- **Dependencies**: none internal; peer AntD for the bridge entry point only.
- **Testing**: Vitest (mapping completeness, cascade of metadata token overrides); visual
  regression via dev-harness Playwright.

### @soliscode/settings

- **Purpose**: settings registry, cascade resolution, and dialogs (doc 05 §Settings
  framework).
- **Public exports**: `SettingsRegistry` (scopes `global|app|view-type|panel`; JSON-Schema-
  subset + UI hints), `resolve()` cascade (panel → view-type → app → global → default),
  settings event bus, `SettingsDialog` and panel-scope settings menu components.
- **Internal**: schema → AntD form rendering, persistence via `WS_*` request/response,
  optimistic apply.
- **Dependencies**: `@soliscode/connection` (persistence), `@soliscode/theme`; peers React,
  AntD.
- **Testing**: Vitest — cascade resolution (the doc-13 named case), registry/live-propagation;
  dialog flows in Playwright.

### @soliscode/app-shell

- **Purpose**: composition root — metadata interpreter and application chrome; thin app
  entries (like `examples/market-app/web`) depend on this one package.
- **Public exports**: `createApp(config)` bootstrap (OIDC login → fetch Application
  Definition → menus/view catalog/default workspace), panel-type registry
  (`table|chart|form|editor|composite|custom` + custom component map), `METADATA_UPDATE`
  live-adoption handling ("reload view" badging), user-action audit capture, client-metrics
  emitter.
- **Internal**: metadata → component wiring, workspace autosave debounce, error boundaries +
  error reporting.
- **Dependencies**: all other `@soliscode/*` packages (only package allowed to).
- **Testing**: Vitest with a fixture Application Definition (catalog building, authz-filtered
  menus, update diffing); full flows in Playwright against the example app.

### client/apps/dev-harness

- **Purpose**: component playground and manual/automated browser test app — not published.
- **Key contents**: pages per component family fed by a scripted fake connection and by the
  monolith + simulator; SharedWorker-disabled mode flag (leader-election testing); theme-axis
  switcher; Playwright fixtures.
- **Dependencies**: any `@soliscode/*` package; builds with Vite app mode.
- **Testing**: it *is* the Playwright host for component-level browser tests (multi-window,
  visual regression, resilience UX — doc 13 §Browser tests).
