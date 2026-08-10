# Layout and Windowing

**Phase:** MVP (Electron/OpenFin containers: Phase 3)

## Summary

Users arrange Panels in dockable layouts (Dockview) across multiple top-level browser windows
that share one connection through the SharedWorker. Layouts, window bounds, and per-panel view
state form the Workspace ([workspaces.md](workspaces.md)). Architecture:
[../system/05-frontend-architecture.md](../system/05-frontend-architecture.md) (layout and
windowing model), ADR-0008 (Dockview).

## User stories

- As a heavy user, I run 6 windows across 3 monitors with 30 panels and one back-end connection.
- As a user, I drag a blotter tab out into a floating group, then dock it in another window.
- As a user, I close the browser and restore my whole multi-window arrangement next morning.

## Functional behavior

### Dock layout (per window)

- T1. Each top-level window hosts one Dockview dock tree supporting: tabbed panel groups,
  horizontal/vertical splits (drag a tab to an edge target), floating groups within the window,
  and drag-and-dock between groups with visual drop targets.
- T2. Panels open from the **panel-catalog dialog** (the topbar's Add Panel affordance,
  ADR-0022 — click-to-add targets the active group; drag-out docks at the indicated position),
  from other views (e.g. context-menu "open chart for symbol" via `target.openPanel` actions),
  or by workspace restore.
- T3. Tab affordances: reorder within group, tear off to float, close button, overflow dropdown
  when tabs exceed group width. Double-click a group header maximizes/restores the group within
  the window.
- T4. Layout changes (any dock-tree mutation, move, resize) mark the workspace dirty and trigger
  debounced autosave.

### Panel header anatomy

- T5. Every panel header contains, in order: panel **title** (view title, user-renamable),
  **status indicator** (live / stale-with-age / gap-recovering / error — the compact form of the
  status strip), **link-group control** (colored channel join/leave for panel linking,
  [panel-linking.md](panel-linking.md); shown only for views that declare a `linking` block),
  **settings menu** (gear: panel-scope settings per [settings.md](settings.md), view-specific
  actions, "reset view state"), and **close**.
- T6. Panels with a pending "reload panel" badge (breaking `METADATA_UPDATE`) show it in the
  header next to the status indicator.

### Multiple top-level windows

- T7. Secondary windows open via `window.open` to the app-shell URL carrying a window id; each
  window joins the SharedWorker via MessagePort and registers in the cross-window window
  registry. All windows share the single WebSocket session (in the no-SharedWorker fallback, the
  elected leader owns the socket — behavior is identical to the user).
- T8. Per-user capacity target: 4–8 top-level windows, 20–40 active panels (C2); the shell warns
  (not blocks) past configured soft limits.
- T9. A panel moves between windows by serializing its `{panelId, viewState}`, closing it in the
  source dock tree (subscription torn down with the panel's store), and reopening it in the
  target window's tree, which hydrates a fresh subscription from the view state
  (serialize → close → reopen, [../components/frontend/layout-manager.md](../components/frontend/layout-manager.md)).
  The user sees the standard brief hydrating/stale state — never silent data loss.
- T10. Drag-out gesture: dragging a tab beyond the window edge offers "open in new window"
  (creates a window and docks the panel); inter-window tab drag is provided via the window
  registry's move command (native cross-window DOM drag is not assumed).
- T11. Closing a window prompts if it is the last window (ends the session UX) and otherwise
  just removes its dock tree from the workspace; its panels' subscriptions are released.

### Workspace save/restore (windowing aspects)

- T12. Restore recreates each saved window with its bounds and dock layout. Because browsers
  require a user gesture per `window.open`, restore shows a **restore prompt** listing the
  secondary windows to open with a one-click-per-window (default per OQ5,
  [../system/15-open-questions-and-risks.md](../system/15-open-questions-and-risks.md)); the
  primary window's layout restores immediately without a prompt. Skipped windows remain listed
  in a "reopen windows" menu.
- T13. Panels mount before data arrives (placeholder + connecting status), satisfying L7;
  hydration proceeds asynchronously to L8.
- T14. **Dialog windows are outside all of this** (ADR-0022): a dialog presented as a top-level
  window ([dialogs](../components/frontend/dialogs.md)) boots a dialog-only root over the same
  secondary-window mechanics but is session-transient — never saved into the workspace, never
  in the restore prompt or the "reopen windows" menu, and never published to the window
  registry (so it is not a panel-move target or a drag drop-overlay host). They do not count
  for the T11 last-window check, and they close themselves when the last non-dialog window
  closes (and on the session boundary).

## Non-functional notes

- C2 (windows/panels per heavy user), L7/L8 (restore interactivity/hydration), L3 (drag
  interactions stay responsive while streaming — layout is React/Dockview chrome, data plane is
  unaffected), R1 (memory across all windows), Q5 (keyboard: panel-cycling shortcut, menu-key
  access to panel header menu).

## Metadata/config surface

Per [../system/07-metadata-schema.md](../system/07-metadata-schema.md): `panels[]` supply the views, titles, and catalog presentation (`icon`/`description`) — the panel-catalog dialog is the open-a-panel surface (ADR-0022); `defaultWorkspace` provides the initial
multi-window layout for first-run users. Panel-header settings content comes from each view's
`settings` blocks with `panel` scope.

## Out of scope

- Native OS-level window management (always-on-top, snap groups) — Phase 3 Electron/OpenFin.
- *External* FDC3/OpenFin channel linking to other desktop apps (Phase 3). In-app panel linking
  across this framework's own panels/windows is MVP — see [panel-linking.md](panel-linking.md).
- Cross-origin embedding of panels.
