# Dialog Framework

**Package**: `@soliscode/app-shell` (host + fixed dialog table; presentation primitives from
AntD in `@soliscode/components` where reusable). Decided by
[ADR-0022](../../decisions/adr-0022-dialog-presentation-framework.md).

## Responsibility

One mechanism for the framework's dialogs: a fixed, both-languages dialog table, four
user-selectable presentations (floating, drawer-right, drawer-left, detached window),
per-dialog metadata narrowing, and persistence of the user's choice through the settings
cascade. Owns dialog chrome (title, close, the "present as" switcher), focus handling, and
stacking; content stays presentation-agnostic.

## Public interface

```ts
type DialogPresentation = 'floating' | 'drawer-right' | 'drawer-left' | 'window';

// The FRAMEWORK-FIXED dialog table (ADR-0022 §1): mirrored verbatim in the server
// MetadataValidator (KNOWN_DIALOGS) and pinned by metadata/vectors/dialogs/ — the
// CHROME_CONTAINERS discipline. dialog.sc-* ids are framework-reserved (doc 07).
const KNOWN_DIALOGS: Record<string, { ceiling: DialogPresentation[]; default: DialogPresentation }>;

interface DialogService {
  open(id: string): void;                        // resolves presentation, mounts/focuses
  close(id: string): void;
  isOpen(id: string): boolean;
}

interface DialogContentHost {                    // what content receives
  presentation: DialogPresentation;              // render hints (e.g. drawer width vs modal)
  close(): void;
  settings: SettingsAccessor;                    // app-scoped accessor (settings-framework.md)
}
```

Content for each known dialog is provided by the shell (catalog list, `SettingsDialog`,
`ThemeEditor`); there is no open registration surface this phase — apps reach dialogs only
through builtins (`add-panel`, `settings`, …), and unknown ids in `open()` are a no-op with a
dev-mode console warning.

## Internal design

**Declarations are interpreter-emitted.** The interpreter — not a runtime registry — emits one
`dialog.<id>.presentation` declaration per `KNOWN_DIALOGS` entry into the same metadata
declaration set as `chrome.<container>.labelStyle` (actions-framework.md): enum of the
**effective allowed set**, scopes `[global, app]`, default = the resolved default (below),
`ui: { group: 'Dialogs' }`. This inherits the whole existing lifecycle: one
`setMetadataDeclarations` call per model, natural re-emission on `METADATA_UPDATE` adoption,
and stored-value revalidation that discards an out-of-range choice (settings-service.ts) — no
new settings-service seam. `dialog.*` joins `chrome.*`/`theme.*` as a reserved namespace: the
client filter drops app-declared ids, and slice 1 adds the server-side publish rejection
(net-new — reservation is client-only today).

**Resolution.** Effective allowed set = metadata `dialogs["<id>"].presentations` ∩ ceiling
(validated non-empty with ≥1 non-`window` entry, doc 07), else the ceiling. Effective default =
metadata `default` if valid, else the framework default if still allowed, else the first of the
effective set in **canonical order** (`floating`, `drawer-right`, `drawer-left`, `window`).
Presentation used at `open()` = user setting if in the effective set, else effective default.
A `METADATA_UPDATE` that narrows the set re-emits the declaration and revalidates the stored
choice; an already-open dialog keeps its current surface until closed — the new resolution
applies from the next `open()`.

**Host + presentations.** A single `DialogHost` inside the app-shell's `ConfigProvider` (theme
constraint, app-shell.tsx) renders open dialogs:

- `floating` — AntD `Modal` (the current Themes/Settings pattern), Esc/mask dismissal per
  content flags, focus-trapped.
- `drawer-right` / `drawer-left` — AntD `Drawer` (`placement`, `mask={false}` by default),
  full window height, above all content below toasts; Esc closes; no focus trap — a drawer is a
  persistent working surface, and the dock stays interactable. Reduced-motion users get an
  instant swap (`prefers-reduced-motion`).
- `window` — a **dialog-only boot mode** (ADR-0022 §8): the opener calls `window.open` (inside
  the user's gesture) with the `#swpDialog=<id>` directive and the **stable window name**
  `sc-dialog-<id>` (scoped by the workspace fence); the shell's existing directive path — not
  the app entries, which stay thin — mounts a dialog-only root: connection + auth + theme
  bridge, no LayoutHost, no window-registry publication, no identity lock, no workspace
  participation. One detached instance per dialog id session-wide: a re-`open()` from ANY
  window targets the same window name and reuses/raises the existing instance (named-target
  semantics are the reliable focus path — scoped to the app's browsing-context group, so a tab
  the user opened independently may spawn its own instance; benign, since dialog windows hold
  no workspace state — the reuse call passes `''` as the URL so it never re-navigates; a
  broadcast focus-request is best-effort assist, and all presence payloads carry the
  `appId:workspaceId` scope fence like every window-broadcast message). The dialog window self-closes on the session boundary (its connection client
  observes logout/expiry) and when the last non-dialog window closes — it does not count for
  the T11 last-window prompt and never outlives its app; it survives its opener closing — that
  is platform behavior, stated, not fought. If `window.open` returns null (popup blocked): fall
  back to the first non-`window` entry of the effective set in canonical order and raise a
  client notification.

**Dialog chrome.** Title, close, and the **"present as" switcher** — an icon cluster of the
effective allowed set (new icon tokens: `dialog-floating`, `dialog-drawer-left`,
`dialog-drawer-right`, `dialog-window`, added with `plus` in slice 2/3) with the active one
marked. Choosing writes `dialog.<id>.presentation` at **`app` scope** (deliberate: the switcher
is an in-app affordance; the settings surface sets or resets the `global` value) and
re-presents in place. State preservation: the content subtree renders into a **stable host
element that is reparented** between floating/drawer surfaces (a naive portal-container swap
would remount); entering/leaving `window` necessarily remounts through the secondary-window
boot.

**Focus + stacking.** Focus moves into the dialog on open and restores on close. `floating`
traps focus; drawers do not. Among **known dialogs** one `floating` is open at a time
(opening a second closes the first) and drawers on opposite sides may coexist; the command-form
host, intent-disambiguation picker, `mode:"submit"` confirms, and the restore prompt are NOT
known dialogs — they are unaffected by this rule (an open command form is never closed by
opening Settings). Stacking: dialogs above dock/panels, toasts above dialogs.

**Catalog specifics** ([app-shell](app-shell.md)): `dialog.sc-panel-catalog` lists
`panels[]` — plus the shell's synthetic notifications entry, which moves here from the sidebar
call site — showing `icon`/`description` when declared (new optional additive `panels[]`
fields, doc 07) and title-only otherwise. Click-to-add opens in the active group (audit-logged
`panel.open`, unchanged). **Drag-out is net-new** (ADR-0022 §6): items are HTML5 drag sources
carrying the panel id; the layout host wires Dockview's external-drag surface
(`onUnhandledDragOverEvent`/`onDidDrop`) to open the panel at the indicated position (group
edge splits + tab-strip insertion), same-window only. Drag-out is a **drawer** affordance: a
floating catalog is a masked modal above the dock — no drop target is reachable mid-drag — so
its entries are click-only (`draggable` off). The drawer stays open across adds; `floating`
closes on add.

## Interactions

- [settings-framework](settings-framework.md): emitted `dialog.*` declarations; the accessor
  drives the switcher; the settings form renders declaration `ui.group`s ("Dialogs", "Chrome")
  — grouping becomes real in slice 2.
- [app-shell](app-shell.md): the topbar's Add Panel (`add-panel` builtin) and Settings call
  `open()`; Themes/Settings modal state migrates onto the host in slice 2.
- [layout-manager](layout-manager.md): Dockview external-DnD wiring for catalog drag-out.
- [layout-and-windowing](../../features/layout-and-windowing.md): T14 — dialog windows are
  outside workspace persistence, the restore prompt, and the window registry.
- Metadata (doc 07): the `dialogs` block, `panels[].icon/description`, reserved namespaces;
  validated in both languages, pinned by `metadata/vectors/dialogs/`.

## Failure modes

- `open()` on an unknown id: no-op + dev-mode console warning (metadata typos surface in
  publish validation, not here).
- Stored presentation no longer allowed (metadata narrowed): discarded by stored-value
  revalidation; next open uses the effective default.
- `window.open` blocked: first non-`window` entry in canonical order + client-raised
  notification.
- Dialog window orphaned by a crashed session: its own connection client hits the auth
  boundary and self-closes; a stale instance that missed the signal is inert (no workspace or
  registry participation to corrupt).

## Performance notes

Dialog content mounts lazily on first open and unmounts on close (the catalog re-derives from
the interpreter's panel model; no standing subscriptions). Re-presentation reparents the stable
host rather than remounting (except through `window`). No data-plane impact.

## Testing notes

Unit: effective-set/default resolution incl. canonical-order fallback and the ≥1-non-window
rule; declaration emission + re-emission on METADATA_UPDATE + out-of-range discard (against the
real settings service); reserved-namespace filters. Cross-language: `metadata/vectors/dialogs/`
pins table membership, narrowing acceptance/rejection, and default resolution in both
validators; the actions fixture's menus case flips to the 1.1 rejection AND gains the
`client.menuItems` arm — a 1.0 case that is server-valid while the client arm shows the
`open-panel` item dropped (ADR-0022 slice 1). Component: each
presentation renders content + chrome; focus trap (floating) vs non-trap (drawers); stacking vs
toasts; switcher write + reparent state preservation. E2E: Add Panel → drawer-right catalog →
click-add and drag-add land in the dock; present-as switch persists across reload; window
presentation opens/focuses/self-closes on logout (skipped where the harness blocks
`window.open`); reduced-motion drawer swap.
