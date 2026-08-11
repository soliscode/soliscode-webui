# App Shell

**Package**: `@soliscode/app-shell`.

## Responsibility

The composition root: boots a window from auth to restored workspace, interprets the Application
Definition into menus, the panel catalog, and panel instantiation, adopts `METADATA_UPDATE`s,
owns error boundaries, and captures client telemetry and user-action audit events. Applications
are thin entries over this package (`examples/market-app/web`).

## Regions

The canonical names for the shell's screen regions. Requirements, issues, and specs refer to
regions by these names; the DOM hooks in the table are the test/selector anchors for each.

```
┌─ top-level window ───────────────────────────────────────────────────────────┐
│ HOST STRIP — the embedding page's own chrome (demo app: the connection/auth  │
│ strip). Outside the shell; not a shell region.                               │
╞═ SHELL ══════════════════════════════════════════════════════════════════════╡
│ TOPBAR                                                                       │
│ ┌─ MENU BAR ──────────────────┐        ┌─ TOPBAR CONTROLS ─────────────────┐ │
│ │ menus · global actions      │        │ pins │ Add Panel │ Settings       │ │
│ └─────────────────────────────┘        └───────────────────────────────────┘ │
├──────────────────────────────────────────────────────────────────────────────┤
│ RESTORE PROMPT — transient band: reopen/dismiss secondary windows            │
├─ DOCK ───────────────────────────────────────────────────────────────────────┤
│ ┌─ GROUP ──────────────────────┐ ║ ┌─ GROUP ───────────────────────────────┐ │
│ │ TAB STRIP [Tab*][Tab]        │ ║ │ TAB STRIP [Tab*]                      │ │
│ │ ┌─ PANEL ──────────────────┐ │ ║ │ ┌─ PANEL ───────────────────────────┐ │ │
│ │ │ PANEL CHROME             │ │ ║ │ │ ┌─ VIEW ─────────┬─ VIEW ───────┐ │ │ │
│ │ │ ┌─ VIEW ───────────────┐ │ │ ║ │ │ │ (grid)         │ (chart)      │ │ │ │
│ │ │ │ (grid/chart/form/…)  │ │ │ ║ │ │ │                │              │ │ │ │
│ │ │ └──────────────────────┘ │ │ ║ │ │ └────────────────┴──────────────┘ │ │ │
│ │ └──────────────────────────┘ │ ║ │ └───────────────────────────────────┘ │ │
│ └──────────────────────────────┘ ║ └───────────────────────────────────────┘ │
│                               SPLITTER                                       │
└──────────────────────────────────────────────────────────────────────────────┘
  Overlay layers (above the bands, window-scoped, bottom → top):
  DIALOG LAYER (modal / drawer-left / drawer-right; detached `#swpDialog` windows
  render the dialog as a full page) · CONTEXT MENUS (row action menu) ·
  DRAG OVERLAY (cross-window tab drag) · TOAST STACK (corner notifications)
```

| Region | What it is | DOM hook | Drawn by |
|---|---|---|---|
| **Shell** | Everything the framework renders in a window; three stacked bands + overlays. | `.sc-app-shell` | `app-shell.tsx` |
| **Topbar** | Top band: menu bar left, topbar controls right. | `.sc-app-topbar` | `app-shell.tsx` |
| **Menu bar** | Metadata `menus[]` + global actions, under `chrome.menubar.labelStyle`. | `nav.sc-menubar` | `chrome.tsx` |
| **Topbar controls** | Right cluster, fixed order: pinned settings (`chrome.topbar.pins`, ADR-0023) → **Add Panel** → **Settings**. | `TopbarPins` + `LabeledAction`s | `app-shell.tsx` |
| **Restore prompt** | Transient band under the topbar offering secondary-window restore. | `.sc-restore-prompt` | `app-shell.tsx` |
| **Dock** | The main region — all remaining height; one Dockview dock tree per window. | `main.sc-app-main` | `layout/layout-host.tsx` |
| **Group** | A Dockview tab group: tab strip + the active panel. Splitters divide sibling groups; groups may float. | Dockview group | `layout` |
| **Tab strip** | The group's tab row (one tab per docked panel). | `panel-tab.tsx` | `layout` |
| **Panel** | The dockable/user-arrangeable unit; hosts one fixed split tree of views. | `mounted-panel.tsx` | `layout` |
| **Panel chrome** | Host-rendered frame shared by all panel types: title, status strip, link-group control. | panel host frame | `layout` |
| **View** | A leaf of the panel's layout tree (`table`/`chart`/`form`/`custom`); its title is the view's region label when a panel shows more than one. | view container | interpreter + component map |
| **Dialog layer** | Modal / drawer presentations over the shell (ADR-0022); `window` presentation escapes to a detached `#swpDialog` page. | `DialogHost` | `dialog-host.tsx` |
| **Toast stack** | Corner notification toasts (notification-center policy). | AntD notification root | notification backends |
| **Host strip** | Whatever the embedding page draws outside the shell (the demo's connection/auth strip). Not a shell region. | e.g. demo `.sc-statusbar` | embedding app |

## Public interface

```ts
function createApp(opts: {
  serverUrl: string;
  appId: string;
  customPanels?: Record<string, React.ComponentType<PanelHostProps>>; // 'custom' view types
  customFields?: FieldRegistration[];                                  // forms-engine
}): { mount(el: HTMLElement): void };

interface PanelCatalog {                      // built from metadata "panels"
  get(panelId: string): PanelModel | undefined;
  list(): PanelModel[];                       // document order
  onChange(cb: (diff: CatalogDiff) => void): Unsubscribe;   // METADATA_UPDATE adoption
}
interface AppShellContext {                  // provided to all components via React context
  catalog: PanelCatalog; layout: LayoutManager; settings: SettingsRegistry;
  themes: ThemeEngine; notifications: NotificationCenter; connection: ConnectionClient;
}
```

## Internal design

**Boot sequence (per window).**

1. **Window identity** — read `windowId` from the URL (assigned by `window.open` for secondary
   windows; generated for the first) and register with the connection host.
2. **Auth** — ask the worker for auth state; if unauthenticated, the *first* window runs OIDC
   Authorization Code + PKCE (doc 09); tokens land in worker custody; other windows just wait on
   the worker's auth state.
3. **Connect** — worker `HELLO`/`WELCOME` (already done if another window connected first);
   shell renders the chrome skeleton immediately, not gated on connect.
4. **Metadata** — `METADATA_GET {appId}` (ETag-cached); validate `metadataVersion`
   compatibility; build menus, register panels in the catalog (incl. each view's `linking`
   emit/consume bindings, panel-linking.md), register themes — built-in + app + the user's saved
   themes loaded via the Theme service ([theme-engine](theme-engine.md)) — settings declarations,
   sound map.
5. **Workspace restore** — `WS_GET` last workspace (else `defaultWorkspace` from metadata);
   [layout-manager](layout-manager.md) restores the dock tree and prompts for secondary windows;
   panels mount without awaiting data (L7), subscriptions hydrate async (L8).

**Metadata interpreter.** Menus: `menus[]` entries map to the menu bar — `builtin` actions map
to shell functions (settings dialog, notification panel, add-panel, workspace save/load),
unauthorized items are hidden (server remains authoritative, doc 09). `open-panel` items are
**removed from the contract at metadataVersion 1.1** (ADR-0022): a 1.1 document declaring one
fails publish validation; in any document the interpreter **drops** the item — whole item,
console error naming the type — so stored 1.0 documents degrade to thinner menus (the hard
error screen stays reserved for `metadataVersion` incompatibility). Panels open through the
**panel-catalog dialog** (`dialog.sc-panel-catalog`, [dialogs](dialogs.md)) — reached from the
topbar's **Add Panel** affordance (the `add-panel` builtin: label "Add Panel", icon token
`plus`, description "Add a panel to the layout", a `LabeledAction` under
`chrome.topbar.labelStyle`, fixed immediately left of Settings) — or through contextual action
targets (`target.openPanel`, ADR-0019, unchanged). The catalog dialog lists `panels[]` (plus
the synthetic notifications entry) with click-to-add into the active group and **net-new**
drag-out into a dock position (Dockview external DnD, dialogs.md); the fixed catalog
**sidebar is removed** and the dock absorbs its width. Panel catalog *model*: `panels[]` keyed
by id, each with its `layout` (a split
tree of typed views) resolved to table/command references. **Panel mounting**: a panel mounts its
layout tree — split nodes become nested flex rows/columns at their declared `size`; each leaf
**view** instantiates by its `type` from a component map
`{table: SolisGrid, chart: SolisChart, form: CommandForm, editor: CodeEditorPanel /* Phase 2 */,
custom: customPanels[name]}`. A single-view panel is the degenerate one-leaf tree; the user docks
and resizes panels but cannot rearrange views within one. `custom` resolves from the **runtime
view-type registry** — compiled-in registration today, plus metadata-referenced content-hashed
ES-module bundles loaded by direct dynamic `import()` (self-hosted by default; Phase 3, ADR-0021,
doc 05). The `editor` slot is
reserved in MVP: until
Phase 2 (doc 02, features/editors.md) metadata referencing it fails publish validation.

**METADATA_UPDATE adoption.** On push, the shell fetches the new version and diffs the catalog:

- **Additive** (minor — new panels/tables/commands, new optional config): adopted live; menus and
  catalog update in place, and **open panels on an affected view re-adopt the additive delta of
  their own definition** (a new column/action/config) without a reload (O8, ADR-0021). Additive
  re-adoption is a **client-side model diff** (`CatalogDiff.added`) — it needs no server-side
  dual-version serving; panels with no change to their definition are untouched.
- **Breaking** (major — removed/retyped columns, removed panels): affected open panels get a
  **"reload panel" badge** on the panel chrome and keep running against the old version (server
  serves it through the grace period, doc 07); reload re-instantiates the panel on the new
  definition. Unaffected panels adopt live. The app-level version banner appears when the grace
  period nears expiry.

**Error boundaries.** Three layers: (1) per-panel boundary inside the panel host frame — a
crashed panel renders an error card with reload, the dock tree survives; (2) per-window boundary
around the shell — renders a recovery screen with workspace-safe reload; (3) global handlers
(`window.onerror`, `unhandledrejection`) feed telemetry. All boundary hits `raise()` a
notification and ship an error report.

**Client telemetry and ACTION_LOG capture.** The shell owns both batching pipelines (lowest
priority lane, ≤ 1 batch/s, bounded local ring with loss-on-crash accepted — doc 10):

- **ACTION_LOG capture points** (semantic, per doc 10): panel open/close/move (layout hooks +
  catalog/menu), sort/filter/expand changes (`SUBSCRIBE_UPDATE` interception),
  command submitted (CommandTracker, params minus `sensitive` fields), settings changed
  (settings bus), workspace saved/loaded, notification interactions, panel
  link/unlink (panel-linking.md), theme create/copy/save/select (theme-engine.md). Events are
  `{ts, windowId, panelId, action, detail}`. **Login/logout are NOT captured here** — session
  lifecycle is server-originated (`session.start`/`session.end`, doc 10): a client-reported login has
  no session to attribute it to and rides a lane the login redirect tears down. Those ids are reserved
  and dropped at ingest.
- **CLIENT_METRICS**: frame drops and Long Animation Frames (scheduler), apply-latency
  histograms (data layer), input latency (PerformanceEventTiming), freshness probes, memory
  estimate, panel/row counts, reconnect/resume durations, restore timings (L7/L8) — the doc 10
  client metric catalog.

## Interactions

- Everything: the shell wires [connection](connection.md), [data-layer](data-layer.md),
  [layout-manager](layout-manager.md), [theme-engine](theme-engine.md),
  [settings-framework](settings-framework.md), [notification-center](notification-center.md),
  [forms-engine](forms-engine.md) into `AppShellContext`.
- Protocol: `METADATA_GET`/`METADATA`/`METADATA_UPDATE`, `WS_*`, `ACTION_LOG`,
  `CLIENT_METRICS`; auth flow per doc 09.

## Failure modes

- Metadata fetch fails at boot: retry with backoff over a blocking splash (nothing renders
  meaningfully without a definition); cached ETag copy used if the server allows.
- Invalid/incompatible `metadataVersion`: hard error screen with version detail (publish-time
  validation makes this an ops error, not a user state).
- Workspace restore failure: fall back to `defaultWorkspace`, notify, keep the broken workspace
  saved under a recovery name.
- Auth expiry mid-session: worker drives silent refresh; on failure the shell swaps to the login
  UI without tearing down the workspace (panels stale-overlay, resume after re-auth, L9).
- Telemetry/audit backpressure: ring buffer bounds memory; drops are counted and reported
  (Q4 — bounded, observable, never silent).

## Performance notes

L7 (< 3 s interactive: chrome renders pre-connect; restore never awaits data), L8 (async
hydration), L3 (shell work is boot-time and low-rate thereafter; telemetry batching off the
input path), Q4 (audit capture completeness), R1 (single metadata copy shared across windows
via the worker cache).

## Testing notes

Unit: interpreter (metadata fixture → menus/catalog/component map), CatalogDiff classification
(additive vs breaking tables driven by doc 07 rules), capture-point coverage checklist against
the doc 10 action list. Integration: boot sequence against monolith server (Playwright) —
login → restore → hydrate with L7/L8 timing assertions; METADATA_UPDATE additive and breaking
flows; panel-crash boundary containment. Cross-version metadata tests per Q3/ADR-0015.
