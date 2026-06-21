# Layout Manager

**Package**: `@soliscode/layout`.

## Responsibility

Dockview integration and the windowing model: one dock tree per top-level window, the panel host
contract every view implementation mounts under, cross-window panel moves, the window registry,
and workspace serialization/restore. It is the structural layer — React-owned, low rate — between
the app shell and view implementations.

## Public interface

```ts
interface LayoutManager {
  openPanel(panelId: string, opts?: { target?: GroupRef; floating?: boolean }): PanelId;
  closePanel(panelId: PanelId): void;
  movePanelToWindow(panelId: PanelId, windowId: string): Promise<void>;
  serialize(): WindowLayout;                 // this window's dock tree + panel states
  restore(layout: WindowLayout): void;
  onLayoutChange(cb: () => void): Unsubscribe;   // feeds debounced workspace autosave
}

// The contract each leaf view implementation receives (grid, chart, form, editor, custom):
interface PanelHostProps {
  panelId: PanelId;
  view: ViewModel;                           // resolved leaf-view metadata incl. config block
  store: PanelStore;                         // created per view by the host (table/chart views)
  settings: SettingsAccessor;                // cascade-resolved, panel-scoped (settings-framework.md)
  status: PanelStatusApi;                    // set/clear status strip: live|stale|gap|error
  viewState: { get<T>(): T; set(next: unknown): void };  // view-owned, keyed <panelId>/<viewId> (Workspace)
  selection: SelectionApi;                   // panel reports user/link-origin selection (panel-linking.md)
  visibility: { visible: boolean; onChange(cb: (v: boolean) => void): Unsubscribe };
}

// Linkable panels (grid, chart, custom) report selection through this; the host maps user-origin
// selection to a context broadcast and applies consume reactions as link-origin selection.
interface SelectionApi {
  current(): SelectionEvent | undefined;
  report(sel: SelectionEvent): void;                         // panel -> host (origin: 'user')
  onApply(cb: (sel: SelectionEvent) => void): Unsubscribe;   // host -> panel (origin: 'link')
}

interface WindowRegistry {                   // Zustand store, synced via the worker
  windows: Record<string, { title: string; bounds: Bounds; panelIds: PanelId[] }>;
  openWindow(): Promise<string>;             // window.open to app-shell URL + windowId
}
```

## Internal design

**Dock tree per window.** Each top-level window hosts one Dockview instance (ADR-0008): tabbed
panels, splits, floating groups, drag between groups. Panels are registered with Dockview via a
single generic `PanelHost` frame component that mounts the panel's `layout` — an app-arranged
split tree of views — and, for each leaf view, resolves its `type` to an implementation (from the
app shell's component map) and supplies `PanelHostProps` (a single-view panel is the one-leaf
case). The user docks and resizes *panels*; the views *within* a panel are fixed by the layout.
The host also renders the panel chrome shared by all types: title, status strip, **link-group control**
(colored channel join/leave — panel-linking.md), panel header menu (panel-scope settings,
close/float/move-to-window). A panel's channel is **framework-owned panel state**
(`panels[panelId].framework.linkChannel` in the Workspace, workspaces.md) — *not* the view's
`viewState` — so it persists and survives cross-window moves; the host calls the link bus
`join`/`leave` on mount, restore, move, and control changes.

**Panel lifecycle.** `openPanel(panelId)`: look up the panel in the catalog → add a Dockview
panel and mount its `layout` → the host creates a `PanelStore` per table/chart leaf view (and
owns its `dispose()`) → each leaf view component mounts and binds. Close reverses it: unbind →
`dispose()` each view's store (which
unsubscribes via the connection layer) → remove from tree. Visibility (hidden tab, minimized
floating group) propagates through `visibility` so stores can drop to keep-alive cadence.

**Floating groups and drag.** Dockview's native floating groups and inter-group drag are used
as-is; floating-group bounds are part of the serialized layout. Dragging a tab to another
top-level window's dock is implemented as serialize → close → reopen (below) triggered by a
drop-target overlay the registry renders in each window during a cross-window drag (drag intent
broadcast via the worker).

**Cross-window panel move.** Panels cannot literally move DOM across windows, so:
`movePanelToWindow` = (1) capture `{panelId, viewState, framework}` (including
`framework.linkChannel`) + dock position hint, (2) close locally (store disposed, subscription torn
down), (3) send `PANEL_OPEN{...}` to the target window via the worker's window registry channel,
(4) target opens the panel, rejoins its link channel, and hydrates a fresh subscription from
`viewState`. Brief re-snapshot is accepted; the panel shows the standard hydrating state.

**Window registry.** A Zustand store mirrored in every window, synced through the SharedWorker
(registration in [connection](connection.md) doubles as registry membership). Tracks window ids,
titles, bounds (best-effort via `moveend`/`resize`), and panel ids — powering the "move to
window" menu and workspace capture. Worker port death removes a window from the registry; its
layout fragment remains in the last-saved workspace.

**Workspace serialization.** Per doc 05:

```json
{ "windows": [ { "windowId": "w1", "bounds": {...}, "dockLayout": { /* Dockview toJSON */ } } ],
  "panels": { "panel.watchlist": {
                "viewState": { "<viewId>": { /* view-owned, per view-state schema */ } },
                "framework": { "linkChannel": "red" } /* framework-owned, panel-linking.md */ } } }
```

`dockLayout` is Dockview's own serialized tree referencing panel ids (each a catalog panel);
`panels` is flat so view state survives layout edits. `viewState` is view-owned, keyed per leaf
view (`<viewId>`); `framework` is framework-owned panel state the view cannot reset (currently
`linkChannel`). Saved via `WS_PUT` (debounced autosave on `onLayoutChange` + named
saves); restore: open windows (popup blockers require a user gesture → restore prompt listing
windows), apply each window's `dockLayout`, mount panels with stored `viewState`, then hydrate
subscriptions asynchronously — interactivity does not await data (L7/L8).

## Interactions

- [app-shell](app-shell.md): provides the panel catalog and view-`type` component map; invokes
  restore on boot; routes menu `open-panel` items to `openPanel`.
- [connection](connection.md): window registration, registry sync, cross-window messages.
- [data-layer](data-layer.md): PanelStore creation/disposal per view.
- [settings-framework](settings-framework.md): builds the panel-scoped `SettingsAccessor`.
- Protocol: `WS_GET/WS_PUT/WS_LIST` for workspaces; `ACTION_LOG` events for panel
  open/close/move (doc 10 capture list).

## Failure modes

- Restore references a removed view (breaking metadata change): panel renders the "reload panel"
  placeholder instead of the type component; layout intact.
- Popup blocked during restore: prompt lists unopened windows; their panels stay pending, the
  rest of the workspace proceeds (no all-or-nothing restore).
- Cross-window move target dies mid-move: reopen falls back to the source window (the serialized
  capture is held until the target acks).
- Corrupt/incompatible `dockLayout` (Dockview version migration): fall back to default workspace,
  keep `panels` map so views reopen in a fresh tree; raise a notification.

## Performance notes

L7 (< 3 s interactive: restore mounts panels without awaiting data), L8 (< 10 s hydrated:
subscriptions hydrate async, measured via `client.workspace.restore_*`), C2 (20–40 panels,
4–8 windows: layout ops are O(panels), autosave debounced ≥ 2 s), R1 (closed panels release
stores promptly).

## Testing notes

Unit: serialization round-trip (layout → JSON → layout), registry reducer logic, panel host
prop wiring with stub panel types. Playwright multi-window: open/move/float/cross-window-move,
kill-target-window fallback, restore-prompt flow with popup blocking simulated. Restore-time
assertions for L7/L8 run in the perf suite against the simulator app (doc 13).
