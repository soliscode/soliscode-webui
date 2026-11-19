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
│ ┌─ MENU BAR (omitted if empty)┐        ┌─ TOPBAR CONTROLS ─────────────────┐ │
│ │ menus · global actions      │        │ pins │ Add Panel │ Settings       │ │
│ └─────────────────────────────┘        └───────────────────────────────────┘ │
├──────────────────────────────────────────────────────────────────────────────┤
│ RESTORE PROMPT — conditional band: reopen/dismiss secondary windows          │
├─ DOCK ───────────────────────────────────────────────────────────────────────┤
│ ┌─ GROUP ──────────────────────┐ ║ ┌─ GROUP ───────────────────────────────┐ │
│ │ TAB STRIP [Tab*][Tab]        │ ║ │ TAB STRIP [Tab*]                      │ │
│ │ ┌─ PANEL ──────────────────┐ │ ║ │ ┌─ PANEL ───────────────────────────┐ │ │
│ │ │ PANEL HEADER (actions)   │ │ ║ │ │ PANEL HEADER (actions)            │ │ │
│ │ │ ┌─ VIEW ───────────────┐ │ │ ║ │ │ ┌─ VIEW ─────────┬─ VIEW ───────┐ │ │ │
│ │ │ │ (grid/chart/form/…)  │ │ │ ║ │ │ │ (grid)         │ (chart)      │ │ │ │
│ │ │ └──────────────────────┘ │ │ ║ │ │ └────────────────┴──────────────┘ │ │ │
│ │ └──────────────────────────┘ │ ║ │ └───────────────────────────────────┘ │ │
│ └──────────────────────────────┘ ║ └───────────────────────────────────────┘ │
│   ║ = SPLITTER between sibling groups (groups may also float)                │
└──────────────────────────────────────────────────────────────────────────────┘
  Overlay surfaces (window-scoped, rendered outside the bands): DIALOG LAYER
  (`floating` / `drawer-left` / `drawer-right`; the `window` presentation escapes
  to a detached `#swpDialog` page) · COMMAND MODAL · INTENT PICKER ·
  CONTEXT MENUS (row action menu, action overflow menu) · DRAG OVERLAY ·
  TOAST STACK. Pinned stacking rule ([dialogs](dialogs.md)): dialogs above
  dock/panels, toasts above dialogs; the remaining overlays share z-index 1000
  and paint in DOM order — no further total order is specified.
```

| Region | What it is | DOM hook | Drawn by |
|---|---|---|---|
| **Shell** | The banded region the framework's window UI lives in (topbar → restore prompt → dock). Overlay surfaces render *outside* it (siblings and `document.body` portals). | `.sc-app-shell` | `app-shell.tsx` |
| **Topbar** | Top band: menu bar left, topbar controls right. | `.sc-app-topbar` | `app-shell.tsx` |
| **Menu bar** | Metadata `menus[]` + global actions, under `chrome.menubar.labelStyle`; omitted when both are empty. | `nav.sc-menubar` | `chrome.tsx` |
| **Topbar controls** | Right cluster, fixed order: pinned settings (`chrome.topbar.pins`, ADR-0023) → **Add Panel** → **Settings**. | `.sc-topbar-pins` + `LabeledAction`s | `app-shell.tsx` |
| **Restore prompt** | Conditional band under the topbar offering secondary-window restore. | `.sc-restore-prompt` | `app-shell.tsx` |
| **Dock** | The main region — all remaining height; one Dockview dock tree per window. | `main.sc-app-main` | `app-shell.tsx` (dock tree: `layout/layout-host.tsx`) |
| **Group** | A Dockview tab group: tab strip + the active panel. Splitters divide sibling groups; groups may float. | `.dv-groupview` | `layout` (Dockview) |
| **Tab strip** | The group's tab row, one tab per docked panel. | `.dv-tabs-container` | `layout` (Dockview) |
| **Tab** | A panel's tab: link indicator (a read-out of what the panel follows — the controls live in the panel header, ADR-0031), title, icon-only pop-out button, close (pop-out sits immediately left of close, #118). | `.sc-panel-tab` | `layout/panel-tab.tsx` |
| **Panel** | The dockable/user-arrangeable unit; hosts one fixed split tree of views. | `.sc-panel-content`, `[data-sc-panel="<panelId>"]` | `layout/mounted-panel.tsx` |
| **Panel header** | In-panel strip above the views: the panel-scope action toolbar (ADR-0019 Phase B), under `chrome.panel-header.labelStyle`. Distinct from the tab. | `.sc-panel-header` | `panel-header-bar.tsx` |
| **Reload badge** | Hidden banner atop the panel content, shown when a breaking metadata change leaves the panel on its prior definition (O8). | `.sc-panel-reload` | `app-shell.tsx` |
| **View** | A leaf of the panel's layout tree (`table`/`chart`/`form`/`custom`). | `.sc-panel-view[data-view="<viewId>"]` | interpreter + component map |
| **View caption** | The region name atop a leaf view in a MULTI-view panel (#131): rendered only when that view declares a `title`, above the view toolbar; labels the leaf as an ARIA region. Goes **visually hidden** (accessible name only, zero height) when the view type draws its own label — a gauge dial does (#132). | `.sc-view-caption` | `app-shell.tsx` |
| **View toolbar** | Per-view action strip above a leaf view's content (ADR-0019 B3b); absent until it has visible actions. | `.sc-view-toolbar` | `action-toolbar.tsx` |
| **Dialog layer** | `floating` / `drawer-left` / `drawer-right` presentations over the shell (ADR-0022); `window` escapes to a detached `#swpDialog` page. | `DialogHost` slots | `dialog-host.tsx` |
| **Command modal** | The command-target action form (ADR-0019 B5a). Deliberately **not** a dialog ([dialogs](dialogs.md) excludes it from the known-dialogs set). | AntD modal | `app-shell.tsx` |
| **Intent picker** | The intent-disambiguation chooser (#69); also excluded from the dialogs set. | `intent-disambiguation.tsx` | `app-shell.tsx` |
| **Context menus** | The row action menu (grid right-click, ADR-0019 B4b) and the action overflow menu. | `.sc-row-menu`, `.sc-action-overflow` | `app-shell` |
| **Drag overlay** | Cross-window tab-drag overlay (#102). | `[data-testid="drag-overlay"]` | `app-shell.tsx` |
| **Toast stack** | Corner notification toasts (notification-center policy). | `.sc-toast`, `.sc-toast-<severity>` | `components/antd-toast-notifier.tsx` |
| **Host strip** | Whatever the embedding page draws outside the shell (the demo's connection/auth strip). Not a shell region. | e.g. demo `.sc-statusbar` | embedding app |

Planned, name reserved, **not yet implemented** (do not cite their hooks in tests): the panel
**status strip** (`PanelStatusApi`, [layout-manager](layout-manager.md)), the per-panel **error
card** and per-window **recovery screen** (§ Error boundaries below).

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
5. **Workspace restore** — `WS_GET` last workspace (else, on a first run, `defaultWorkspace` from
   metadata, ADR-0049);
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
the synthetic notifications entry, and the panel-event log when it is enabled) with click-to-add into the active group and **net-new**
drag-out into a dock position (Dockview external DnD, dialogs.md); the fixed catalog
**sidebar is removed** and the dock absorbs its width. Panel catalog *model*: `panels[]` keyed
by id, each with its `layout` (a split
tree of typed views) resolved to table/command references. **Panel mounting**: a panel mounts its
layout tree — split nodes become nested flex rows/columns at their declared `size`; each leaf
**view** instantiates by its `type` from a component map
`{table: SolisGrid, chart: SolisChart, form: CommandForm, record: RecordView (ADR-0033),
editor: CodeEditorPanel /* Phase 2 */, custom: customPanels[name]}`, plus the framework's own
**builtin view types** — today `sc-event-log` (ADR-0032 §5), which an application cannot declare and
the shell never parses.

A `record` view renders its fields through the **same** `resolveFormatter` the grid uses (ADR-0034),
resolved per column from the SUBSCRIBED schema it keeps **and the view's declared `format`s** — folded
in when the schema arrives, not read off the column model at paint time, because that model is
re-resolved on every render and a formatter must outlive it. A field and its grid column therefore
show the identical string; they are the same formatter built from the same two inputs. It had its own stringifier first, which is
how it repeated the grid's un-formatted-value defect independently three weeks later — the argument
for one implementation rather than a convention.

**Framework panels: two shapes, and the difference matters.** The notifications panel is
*intercepted* — `openWith`/`resolveMount` recognise its id and mount the view directly, which returns
before `mountPanel` and therefore before the panel header, the link controls, and the instance-id
mint. The **panel-event log** is the other shape: an ordinary `PanelModel` injected into
`model.panels` whose leaf declares a builtin view TYPE. It takes the normal path and gets the header,
the link controls, an instance id, keep-alive and panel settings for free. A framework panel that
must be *linkable* has to be the second shape — the first cannot be linked at all, and a pick cannot
even start without an identity (ADR-0032 §5, partially reversing ADR-0028). A single-view panel is the degenerate one-leaf tree; the user docks
and resizes panels but cannot rearrange views within one. `custom` resolves from the **runtime
view-type registry** *(superseded: ADR-0045 replaced `custom` with pack view types, and ADR-0046 compiles
no pack in; every pack loads from `/packs`)* — compiled-in registration today, plus metadata-referenced content-hashed
ES-module bundles loaded by direct dynamic `import()` (self-hosted by default; Phase 3, ADR-0021,
doc 05). The `editor` slot is
reserved in MVP: until
Phase 2 (doc 02, features/editors.md) metadata referencing it fails publish validation.

**METADATA_UPDATE adoption.** On push, and on every reconnect, the shell fetches the new version and
diffs the catalog. Adoption posts `modelAdopted` to the worker, which lifts its command hold; a failed
fetch (or a reply with no definition) retries with backoff while the hold stays (ADR-0055 D11):

- **Additive** (minor — new panels/tables/commands, new optional config): adopted live; menus and
  catalog update in place, and **open panels on an affected view re-adopt the additive delta of
  their own definition** (a new column/action/config) without a reload (O8, ADR-0021). Additive
  re-adoption is a **client-side model diff** (`CatalogDiff.added`) — it needs no server-side
  dual-version serving; panels with no change to their definition are untouched.
- **Breaking** (major — removed/retyped columns, removed panels): affected open panels get a
  **"reload panel" badge** (the reload-badge region, § Regions) and keep running against the
  old version (server serves it through the grace period, doc 07); reload re-instantiates the
  panel on the new definition. Unaffected panels adopt live. The app-level version banner
  appears when the grace period nears expiry.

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
  lifecycle is server-originated (`session.start`/`session.resume`/`session.end`, doc 10): a
  client-reported login has no session to attribute it to and rides a lane the login redirect tears
  down. A client that sends one of those ids is recorded under `action.unknown` (#85).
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
- Workspace restore failure: *future work* is to fall back to `defaultWorkspace`, notify, and keep the
  broken workspace saved under a recovery name. Today (and in 1.24, ADR-0049 D5) a document that does
  not parse opens nothing and seeds nothing.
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
