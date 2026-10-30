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
- T3. Tab affordances: reorder within group, tear off to float, pop-out button, close button,
  overflow dropdown when tabs exceed group width. Double-click a group header maximizes/restores
  the group within the window. A tab also carries the **link indicator** — a read-out, not a
  control, naming the panels this one follows ([panel-linking.md](panel-linking.md)); it is absent
  on a panel that follows nothing, and the controls that draw and cut links live in the panel
  header (T5).
- T4. Layout changes (any dock-tree mutation, move, resize) mark the workspace dirty and trigger
  debounced autosave.

### Panel header anatomy

- T5. Every panel header contains, in order: panel **title** (the panel's own declared title,
  user-renamable — not a view title; a multi-view panel's regions are captioned separately, T15),
  **status indicator** (live / stale-with-age / gap-recovering / error — the compact form of the
  status strip), the framework's **`Link to`** button (pinned by default — press it, then click the
  panel this one should follow, [panel-linking.md](panel-linking.md); **`Link to panel by name`**
  and **`Unlink`** are its unpinned siblings in the overflow), **settings menu** (gear: panel-scope
  settings per
  [settings.md](settings.md), view-specific actions, "reset view state"), and **close**. Both link
  controls appear on EVERY panel header — they are declared once at global scope and gate only on
  there being a panel in context, not on the view declaring a `linking` block. What a panel
  currently follows is read off its **tab**, not its header (T3).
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

### View captions (multi-view panels)

- T15. A panel whose `layout` holds **more than one leaf view** captions each leaf with that
  view's **declared** `title` (#131). The panel tab names the *panel*; inside the panel nothing
  else identifies which region is which — two gauge dials, or two tables of the same shape, are
  otherwise indistinguishable. A **single-view** panel is never captioned: the tab already names
  it, and a caption would only duplicate that. (A single-view panel that declares a *different*
  view title drops it — deliberately: one panel, one name.)
- T16. The caption renders **only when the view declares a title**. `view.id` is an addressing
  handle, never UI text — a panel whose views declare no title (the demo app's shipped
  `panel.trade`, which declares none) stays uncaptioned rather than showing `view0` / `quotes` at
  the user. An app opts a region in by
  naming it. A blank or non-string title counts as **undeclared** on the client (the server
  rejects it at publish, doc 07) — a caption is either a real name or absent, never an empty band.
- T17. Captioning is **per leaf, not per panel**: in a panel where only some leaves are named, the
  named ones get a band and the others do not, so their content tops sit at different heights.
  Accepted deliberately — reserving an empty band on every sibling spends vertical space to
  align regions the app chose not to name, and forcing all-or-nothing would make one caption
  compel names for the rest. Apps wanting an even top simply title every leaf.
- T18. The caption **names the region for assistive tech** (Q5): a captioned leaf is a labelled
  region, so a screen reader announces "CPU" / "Memory" instead of meeting two unlabelled charts.
  This is the accessibility half of the same gap and ships with it, not after.
- T19. A live `METADATA_UPDATE` that renames a view title is **not a content change at all** — a
  title is chrome, so the view-content comparison ignores it and the leaf is never re-adopted or
  badged for reload (O8, [dynamic-loading.md](dynamic-loading.md)). The caption itself re-renders
  in place: text, tooltip, and its presence when a title is added or removed. Panel
  chrome tracks the **live** definition unconditionally, as the view toolbar in the same leaf
  already does, including while the panel is badged for reload and its *content* still runs on the
  older definition; the badge is the existing signal for that lag, and splitting the two strips in
  one leaf across two definitions would buy nothing. One exception: when a breaking update drops
  the panel or leaf from the model entirely, a still-rendered region **holds its last caption**
  rather than going anonymous — stripping the name (and its ARIA label) off a running region is
  the very state T15 exists to prevent, and it would hit exactly when the user most needs it.
- T20. A view may **own its visible label** (#132; the charts area has its own T20 — this is the
  layout one): where the content renders the region's name better than a band above it can — a
  gauge draws it on the dial face, centered and tight — the framework caption becomes
  **accessible-name-only** (visually hidden, zero height) instead of disappearing, for exactly as
  long as that view is actually drawing it. A view that falls back to an error or placeholder is
  drawing nothing, so its region gets its visible caption back rather than going anonymous. The region keeps its `role="group"` + `aria-labelledby` naming from T18 (canvas
  text has no accessible name), the name still comes from one place (the declared `title`), and
  the panel spends no height on a band the content already draws (hidden by the clip pattern, not
  `display:none` — that would drop the node from the accessibility tree and undo T18). Everything
  else in T15–T19 is unchanged: the same declared-title rule, the same multi-view-only rule, and
  the same live repaint — a rename updates the hidden node and the view's own drawn label on the
  same tick, from the same accessor, so the two can never disagree.

## Non-functional notes

- C2 (windows/panels per heavy user), L7/L8 (restore interactivity/hydration), L3 (drag
  interactions stay responsive while streaming — layout is React/Dockview chrome, data plane is
  unaffected), R1 (memory across all windows), Q5 (keyboard: panel-cycling shortcut, menu-key
  access to panel header menu).

## Metadata/config surface

Per [../system/07-metadata-schema.md](../system/07-metadata-schema.md): `panels[]` supply the
views, titles, and catalog presentation (`icon`/`description`) — the panel-catalog dialog is the
open-a-panel surface (ADR-0022); a leaf `view.title` inside a multi-view `layout` is that region's
caption (T15–T20) — optional, and when present a non-blank string (publish-rejected otherwise),
with no `metadataVersion` gate; `defaultWorkspace` (1.24, ADR-0049) provides the first-run
panels and links, in one window with a fixed placement (a multi-window first-run layout is future
work). Panel-header settings content comes from each view's
`settings` blocks with `panel` scope.

## Out of scope

- Native OS-level window management (always-on-top, snap groups) — Phase 3 Electron/OpenFin.
- *External* FDC3/OpenFin channel linking to other desktop apps (Phase 3). In-app panel linking
  across this framework's own panels/windows is MVP — see [panel-linking.md](panel-linking.md).
- Cross-origin embedding of panels.
