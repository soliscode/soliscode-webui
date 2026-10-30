# 05 — Frontend Architecture

## Layering

The defining rule: **React renders chrome; the data plane bypasses React.** High-rate updates
never flow through React state/reconciliation — they flow through panel stores into imperative
cell/series updaters, batched on `requestAnimationFrame`. React owns structure (layout, panel
mounting, menus, forms, settings); the data plane owns cells, chart series, and tickers. This is
how L3 (input p95 < 50 ms while streaming) and R2 (CPU budget) are met.

```mermaid
flowchart BT
    subgraph SWW["SharedWorker (one per browser profile/origin)"]
        CONN["WebSocket · SWP codec (Protobuf/JSON) · reconnect+resume"]
        REG["subscription registry (subId → windowId) · freshness tracker"]
        TOK["auth token holder · outbound batching"]
    end

    subgraph WIN["Window (one per top-level window)"]
        STORES["Panel stores (plain TS, outside React):<br/>row maps, delta queues"]
        PANELS["Panels: view host components<br/>(grid, chart, editor, form, custom)"]
        LAYOUT["Layout manager (Dockview): panels, drag/dock, popout"]
        SHELL["React app shell: chrome, menus, dialogs, forms (AntD)"]
        STORES -- "bindings (viewport rows,<br/>series buffers, status)" --> PANELS
        PANELS --- LAYOUT
        LAYOUT --- SHELL
    end

    SWW -- "messages via MessagePort" --> STORES
```

### npm packages (detail in doc 12)

`@soliscode/protocol` (generated types + codec), `@soliscode/connection` (SharedWorker + window
client), `@soliscode/data` (panel stores, view models), `@soliscode/components` (grid, chart,
forms, notifications, editors), `@soliscode/layout`, `@soliscode/theme`, `@soliscode/settings`,
`@soliscode/app-shell` (metadata interpreter, composition root).

## Connection layer (SharedWorker)

- One SharedWorker per origin owns the WebSocket. Every top-level window connects with a
  `MessagePort` on startup and registers its window id.
- The worker speaks SWP outward and a thin structured-clone message protocol inward (decoded
  deltas as transferable typed structures; no double-encoding). Binary viewport row payloads are
  passed as `ArrayBuffer` transferables to avoid copies.
- **Fallback** (no SharedWorker): `navigator.locks`-based leader election; the leader window owns
  the socket and re-broadcasts via `BroadcastChannel`; leader death triggers re-election +
  resume. Same client API either way (ADR-0005).
- **Reconnect/resume**: exponential backoff from 250 ms; sends `RESUME {sessionToken, lastSeq
  per subscription}`; on `GAP`, marks affected subscriptions stale and re-snapshots. Worker
  pushes connection state to all windows; panels render stale overlays within 500 ms of
  disconnect detection (L9).
- **Electron/OpenFin**: the same connection module runs in the main/provider process instead of a
  SharedWorker; window transport becomes IPC. The interface (`ConnectionClient`) is
  container-agnostic; containers supply a `ConnectionHost` implementation.

## State model

Three distinct state domains, deliberately not unified into one store:

1. **Streaming data state** — per-panel `PanelStore` (plain TypeScript class): keyed row map for
   the viewport + overscan, pending delta queue, row-order index from server sort. Applies deltas
   in O(delta). Exposes `subscribe(listener)` for imperative renderers and a narrow
   `useViewportRows()` hook (snapshot-on-rAF) for low-rate React consumers.
2. **Application/UI state** — Zustand stores: workspace/layout tree, open panels, theme, settings
   values, notification list, connection status. Low rate; fine for React.
3. **Server-owned durable state** — workspaces, settings, metadata: fetched/persisted via SWP;
   client treats server as source of truth with optimistic local apply.

Forms use AntD Form with metadata-generated field configs; submission goes through the command
client (`CommandTracker`), which exposes per-correlation lifecycle state
(`sent → acked → result|reject|timeout`) consumed by React for inline status (L5 visibility).

## Rendering strategy

- **Grid** (component design in `components/frontend/grid.md`): TanStack Table for headless
  column/sort/filter/group model; TanStack Virtual for row virtualization; cell DOM updated
  imperatively from PanelStore deltas (cell renderers register update functions keyed by
  `(rowKey, columnId)`). Changed-cell flash via CSS class toggling, batched per frame. Row
  add/remove/reorder reuses pooled row elements. Hierarchical rows: server-flattened tree with
  depth + expand state; expand/collapse sends `SUBSCRIBE_UPDATE`.
- **Charts**: ECharts with `appendData`/incremental `setOption` per frame from series buffers;
  animations disabled on streaming series; `lazyUpdate` on. Downsampling (LTTB) applied in the
  panel store when buffer length exceeds panel width budget.
- **Frame discipline**: a single per-window rAF scheduler flushes all panel stores; if frame
  budget is exceeded (Long Animation Frame observed), the scheduler skips alternate panels'
  flushes (visual cadence degrades per D2, input stays responsive per L3).
- Heavy parsing (Protobuf decode) happens in the SharedWorker thread, not window main threads.

## Layout and windowing model

- **Dockview** (MIT, ADR-0008) provides the dock tree: tabbed panels, splits, floating groups,
  drag between groups. Each top-level browser window hosts one dock tree.
- **Top-level windows** opened via `window.open` to the app shell URL with a window id; they join
  the SharedWorker and register in a window registry (Zustand, synced via worker) so panels can
  be moved across windows (serialize panel state → close → reopen in target).
- **Workspace** = `{windows: [{bounds, dockLayout}], panels: {panelId: {viewState,
  framework}}}` (`viewState` per-view, view-owned; `framework` framework-owned, e.g. `linkSources`) —
  saved to server (debounced autosave + named save); restore opens windows (user gesture
  required by popup blockers → restore prompt lists windows to open), mounts panels, then
  hydrates subscriptions. Interactive at < 3 s (L7) because mounting does not await data;
  hydration completes asynchronously (L8).
- View state (columns, sort, filter, expand state, chart ranges) is part of workspace, keyed per
  view within its panel (`<panelId>/<viewId>`); views declare their state schema in metadata.

## Metadata-driven app shell

On login the shell fetches the Application Definition (doc 07), then: builds menus, registers
panels in the panel catalog, applies default workspace if none saved. Opening a panel mounts its
`layout` — a split tree of typed **views** the application arranges; each leaf view instantiates
the component named by its `type` (`table | chart | form | editor | custom`; `editor` is reserved
in the type set but ships in Phase 2, doc 02) with its config block. `custom` view types resolve
from a **runtime view-type registry** *(superseded: ADR-0045 pack view types; ADR-0046 compiles no pack
in, so every pack loads from `/packs`)*: compiled-in registration for first-party/offline apps, plus
(Phase 3, ADR-0021) metadata-referenced, content-hashed ES-module **bundles** loaded by direct
native dynamic `import()` (self-hosted / proxied same-origin by default; no runtime import-map
mutation) and negotiated against the client's component-contract major before
mount — an unreachable or incompatible bundle degrades to the "unsupported view type" placeholder,
never a broken panel. `METADATA_UPDATE` diffs the catalog live; **additive** changes are re-adopted
by already-open panels (O8), and **breaking** changes badge affected panels with "reload panel".

## Theming

Two independent axes (requirement): **color theme** and **density theme**
(compact/normal/spacious). The **color** axis is a **two-tier-editable semantic palette** (ADR-0020,
refining ADR-0017): ~15 AntD-v5-aligned **semantic anchors** (the editable layer, carrying the
light/dark values) which **component tokens** (table/dock/form/chart + the finance up/down/flash
domain tokens) alias by default; an optional Tier-0 seed→ramp (OKLCH) path remains for generated
brand ramps. Resolved through CSS `var()` reference chains on `:root` so overriding an anchor cascades
to components for free. All framework components consume only `--sc-*` variables. AntD is bridged at
the **semantic tier** into its ConfigProvider token set; density maps to AntD size + spacing tokens. Themes come from three
sources in one schema — built-in, app metadata, and **user-owned** (create/copy/edit/save, owner
only, persisted via the Theme service) — selectable and editable in settings; OS dark-mode sync
optional. Switching/editing is a `:root` variable swap (L3, R2). See
[themes.md](../features/themes.md), [theme-engine](../components/frontend/theme-engine.md).

## Settings framework

A settings registry keyed by scope: `global | app | view-type | panel`. Views contribute settings
schemas (subset of JSON Schema + UI hints) via metadata or code registration. The global settings
dialog (top-level window menu) renders all registered scopes; panels surface their `panel`-scope
settings in the panel header menu. Values resolve by cascade (panel → view-type → app → global →
default), persist via the Workspace/Settings service, and propagate live via a settings event bus.

## Panel linking

Panels can be **linked directly to the panels they follow** to share interaction context —
selection in MVP (ADR-0016 as amended by ADR-0031,
[panel-linking.md](../features/panel-linking.md)). The model mirrors FDC3 (App Channels + Context
Data) so the Phase-3 OpenFin/Interop bridge is a thin adapter. The
**context signal is client-only**: broadcasts ride the SharedWorker cross-window fan-out (the same
path as the settings bus and window registry) and **add no SWP message**. A linked panel's
*reaction* (filter / re-subscribe / scroll-to-highlight) applies a **non-persistent overlay** (kept on unlink only by a
`resubscribe` rule's `onUnlink: "keep"`, ADR-0050) via
the existing data-layer subscription path — which does produce ordinary subscription wire traffic,
like any view change. Channels retain context **per type** (joining syncs immediately); emit fires
only on **user** selection (loop safety) and a panel's links are **framework-owned panel state**
in the Workspace (not view `viewState`). What a view emits on selection and how it consumes
incoming context are **metadata-declared** (doc 07 `linking`).

## Notifications and sounds

`NOTIFICATION` messages and client-raised notifications enter the notification store →
AntD-based toasts (severity-styled, rate-limited with overflow grouping: "12 more…") and the
notification panel view (a framework-provided table view over the store, with severity filter and
ack state). Sound map: event-class → sound asset, defaults shipped with the app, overridable per
user in settings; played via a single `AudioContext` with per-class throttles. Optional Web
Notifications API integration for background windows (permission-gated).

## Error handling and staleness UX

- Every panel has a status strip: live / stale (with age) / gap-recovering / error. As built (#184
  slice 4c) this is a badge in the view's own toolbar carrying source health plus the subscription's
  data state (`incomplete`); the age and the dimming overlay are not built. See
  tables.md T22 — until 4b/4c neither end of the health signal existed, which a sentence like this
  one is very good at hiding.
- Connection loss: global non-blocking banner + per-panel stale overlays. No modal interruptions
  while streaming.
- Command failures surface inline at the submission site and in the notification panel; never
  only as a toast.

## Client observability

The client emits to the server (batched, low priority): user-action audit events (doc 10),
client metrics (frame drops, long-frame counts, apply-latency histograms, memory estimate), and
error reports (window `error`/`unhandledrejection`, component error boundaries) — satisfying
"server-side logging/metrics/action recording" for the client.
