# Actions Framework

**Package**: `@soliscode/app-shell` (registry + interpreter + global menu), `@soliscode/layout`
(panel/view/row placement + context binding), `@soliscode/components` (rendering surfaces);
reuses `@soliscode/data` (`CommandTracker`).

> **Status: Accepted — [ADR-0019](../../decisions/adr-0019-actions-framework.md)** (see the ADR's
> 2026-07-16 amendment: uniform `{label, icon, description}` presentation, a per-container
> `labelStyle`, an inline-SVG icon registry with no `@ant-design/icons` dependency, and a
> two-phase delivery — **Phase A** = global scope + chrome + presentation + label-style, no expressions;
> **Phase B** = panel/view/row scopes + the net-new client action-expression evaluator — the bespoke
> `@soliscode/expr` subset, not spec-CEL). The schema below folds
> into [07 — Metadata Schema](../../system/07-metadata-schema.md).

## Presentation model (uniform label / icon / description + per-container label-style)

Every affordance renders through one presentational primitive — `LabeledAction` (`@soliscode/components`)
— from a small shape, decoupled from the registry so it is reused by chrome, toolbars, menus, and rows:

```ts
type LabelStyle = 'icon' | 'text' | 'both';
interface LabeledActionModel {          // what a surface hands LabeledAction
  label: string;                        // required — the accessible name; text when shown
  icon?: IconRef;                       // named icon token (built-in inline-SVG registry) or { asset }
  description?: string;                  // hover tooltip; icon-only falls back to label, text/both show none
  disabled?: boolean;
  onInvoke: () => void;
}
```

- **`label`** is always present (accessible name + text form). **`icon`** resolves through the
  **icon registry** (named token → inline SVG) or a *safe*
  `{ "asset": "icons/x.svg" }` ref (rendered as an image, **never** raw-HTML-injected); a **named-but-
  unknown** token falls back to a default glyph (a metadata-typo signal), while an **absent** icon
  resolves to nothing — `LabeledAction` then shows the label text, so an icon-less action is never a
  blank/placeholder button. `labelStyle` is a *preference*: icon iff requested **and** available, text
  if requested **or** there's no icon. **`description`** is the tooltip — it falls back to `label`
  **only when the label text is hidden** (an icon-only affordance, so it stays discoverable); under
  `text`/`both` an absent `description` shows no tooltip.

  The named set is **open** ([ADR-0030](../../decisions/adr-0030-open-icon-set.md), #162): every icon
  in Phosphor's regular weight (1,512) can be named in metadata with **no pre-registration and no
  client release**, because the registry is generated whole from `@phosphor-icons/core` at build
  time rather than hand-drawn. The framework's own twenty names survive as permanent aliases onto
  their Phosphor equivalents, so no published document changed. There is deliberately no publish-time
  check that a name *exists*: that would put the name list in the server too, and a bad name is
  already reported where it can be seen — as the fallback glyph.

  The complete set ships as a **separate chunk**, awaited inside `interpret()`. Nothing renders a
  metadata-named icon before metadata is interpreted, and the pure parser is not exported from
  `@soliscode/app-shell`, so no route into metadata-backed UI can outrun the load. The chrome the
  shell draws *before* it connects uses only the built-in aliases, which stay in the main bundle.
- **Label-style per container.** A **container** is a UI region that hosts affordances. The framework
  owns the canonical set — Phase A: `topbar`, `menubar`; Phase B: `panel-header`, `view-toolbar`,
  `row`. Each has a `LabelStyle` resolved as **user setting → app-metadata default → framework
  default**:
  - `icon` — icon only (tooltip = `description || label`, `aria-label = label`);
  - `text` — text only (tooltip = `description`);
  - `both` — icon + text.
- **Metadata default** — a top-level `chrome` block: `{ "chrome": { "topbar": { "labelStyle": "icon" },
  "menubar": { "labelStyle": "text" } } }`.
- **User override** — the interpreter **emits a `chrome.<container>.labelStyle` setting declaration**
  per known container (enum `[icon|text|both]`, scopes `[global, app]`, default = the `chrome` value or
  the framework default) through `SettingsService.setMetadataDeclarations`, so the value tracks
  `METADATA_UPDATE` and the user override rides the settings cascade (read via a `{ appId }`-bound
  accessor + `useSetting`). `chrome.*` setting ids are **reserved** — app `settings[]` may not declare
  them (publish-time validation). The dialog framework reuses this exact pattern for its emitted
  `dialog.<id>.presentation` declarations, and `dialog.*` joins the reserved namespaces
  (ADR-0022, [dialogs](dialogs.md)).

## Responsibility

A single, scoped model for **user-invocable actions** declared in the Application Definition and
surfaced consistently across the UI. An **action** is the *affordance* (label, icon, placement,
enablement) that, when invoked, *does something*; the "something" is usually a **command** (a
server operation, doc 07) but may also be a framework built-in, a panel navigation, or — later — an
FDC3 intent. Actions therefore sit one layer **above** commands and never re-declare a command's
`source`/`params`/`timeout`.

This unifies five affordance mechanisms that exist piecemeal today:

| Today | Becomes |
|------|---------|
| `menus[]` items (`builtin`, `separator`; `open-panel` removed at metadataVersion 1.1, ADR-0022) | **global** actions with a `menuLocation` |
| panel header built-ins (close/float/move, settings) | **panel** actions (+ framework built-ins) |
| `editable[]` cell→command bindings; grid context menu (tables.md T21) | **row** actions (edit bindings stay for inline cell edit) |
| `NotificationAction.actions[]` (`open-panel`, `command`, `ack`) | actions reusing the same `target` union |
| Phase-2 **intents** (`raiseIntent`/ViewChart, [ADR-0016](../../decisions/adr-0016-panel-linking-fdc3-channels.md)) | actions with an `intent` target |

It realizes the "intent resolver / action API" that ADR-0016 reserved for Phase 2, generalized
from intents-only to global/panel/view/row scopes.

## Levels (scope)

An action's **scope is positional** — set by *where it is declared*, not by a field:

| Scope | Declared in | Context it receives | Default surface |
|------|-------------|---------------------|-----------------|
| **Global** | top-level `actions[]` | app only | menu bar |
| **Panel** | a panel's `actions[]` | the panel | panel header (toolbar + overflow) |
| **View** | a view's `actions[]` | the view + its **current selection** (0..N rows) | view toolbar / context menu |
| **Row** | a table view's `config.rowActions[]` | the **one row** (`key` + `fields`) | row context menu / inline buttons |

> **The view toolbar renders one thing that is not an action.** A `record` view's parameter control
> (ADR-0033 §2, metadataVersion 1.12) mounts into that strip, before the actions, so a one-view panel
> folds it into the panel header exactly as #158 folds the toolbar rather than growing a second bar
> under it. It is not an `actions[]` entry, has no scope in the cascade below, and is not pinnable —
> it belongs to its view's `params`, which is where its state lives.

This is **analogous to** (not identical to) the settings scope cascade
(`panel → view-type → app → global`, [settings-framework.md](settings-framework.md)): an
`ActionRegistry` merges scoped declarations the way a `SettingsRegistry` merges scoped settings. The
scope *sets* differ — actions add a **row** scope and key the view scope per **view instance**
(`panelId/viewId`), whereas settings use a per **view-type** scope.

## Metadata schema (folds into doc 07)

```jsonc
// Common action shape
{
  "name": "amend-order",            // identity (unique within its scope)
  "label": "Amend…",                // menu/button text (+ accessible name)
  "icon": "edit",                   // named icon token (built-in inline-SVG registry) or { "asset": "icons/amend.svg" }
  "description": "Amend the order", // hover tooltip (optional)
  "menuLocation": "Order/Amend",    // hierarchical menu path (menu surfaces)
  "placement": "context",           // context | row-inline (optional). `menu` was retired at 1.9:
                                    // every member of a surface is in that surface's menu already,
                                    // so `placement` now names only ADDITIONAL surfaces.
                                    // `toolbar` / `overflow` were RETIRED at metadataVersion 1.9
  "toolbars": {                     // 1.9+ (ADR-0029 §6): per-container toolbar membership.
    "view-toolbar": "pinned"        //   "pinned" = pinnable AND in that container's default pin
  },                                //   list; "available" = pinnable, off by default; absent =
                                    //   not pinnable there. Replaces `primary`.
  "requiredRoles": ["trader"],      // optional client-side HIDE hint (server authz authoritative); client hiding DEFERRED (see the ADR amendment)
  "enabledWhen": "status == 'OPEN'",// optional action-expression over the context (see Resolution)
  "visibleWhen": "true",            // optional action-expression; default visible
  "selection": { "mode": "multi", "min": 1 }, // view-scope only: single|multi + optional min/max
  "target": { /* discriminated union — what it does */ }
}
```

**`target` — what the action does.** A target is **presence-discriminated**: it carries exactly one
of `command` / `builtin` / `openPanel` / `intent` (no separate `kind` tag in metadata — the
interpreter normalizes it to the tagged `ActionTarget` in the interface below).

```jsonc
{ "command": "cmd.amend", "mode": "submit",          // form | submit; omitted = form
  "confirm": "Cancel {selection.count} order(s)?",   // submit ONLY; {selection.count}|{row.key}|{row.<col>}
  "bulk": "per-row",                                 // multi-select: array | per-row (see below)
  "bind": { "orderId": "row.key", "qty": "row.qty" } } // context → command params (see binding)
{ "builtin": "saveWorkspace" }                       // settings | openNotifications | saveWorkspace | …
{ "openPanel": "panel.blotter", "position": {…} }    // navigation (subsumes menu open-panel)
{ "intent": "ViewChart", "context": {…} }            // FDC3 raiseIntent — in-app resolver, Phase 2
```

**Context binding (`bind`)** maps an action's runtime context to command params (`{ param: source }`,
the same direction as forms-engine prefill). It uses the **unprefixed `row.<col>` spelling already
specified for embedded-form prefill** (forms.md T13, `{"symbol": "row.symbol"}`) — extended, not
forked. Sources:

- `row.<col>` — a field of the row (row scope) or the single selected row;
- `row.key` — the row's key;
- `selection.keys` / `selection.rows` / `selection.count` — the selection (view scope);
- a literal (`{ "lit": "BUY" }`).

This generalizes today's `editable` binding (`{ valueParam, params: { orderId: 'id' } }`) and shares
forms-engine's prefill mapping rather than introducing a second spelling (CLAUDE.md drift rule).

**Per-level placement examples:**

```jsonc
// Global
"actions": [
  { "name": "save-ws", "label": "Save Workspace", "icon": "save",
    "menuLocation": "File/Save Workspace", "target": { "builtin": "saveWorkspace" } },
  { "name": "open-blotter", "label": "Blotter", "icon": "table",
    "menuLocation": "Market/Blotter", "target": { "openPanel": "panel.blotter" } }
]

// View (operates on the current selection)
"view": { "type": "table", "table": "table.orders",
  "actions": [
    { "name": "cancel-selected", "label": "Cancel", "icon": "close", "placement": "toolbar",
      "selection": { "mode": "multi", "min": 1 }, "enabledWhen": "selection.count > 0",
      "target": { "command": "cmd.cancel", "mode": "form", "bulk": "array",
                  "bind": { "orderIds": "selection.keys" } } }
      // `bulk:"array"` (#67 slice 3) collects the selection into `cmd.cancel`'s `orderIds` list param and
      // opens the command form prefilled for review. `orderIds` here is a `list` param; a `row.<col>` bind
      // would instead collect one element per selected row. `mode:"submit"` (+ optional `confirm`) lands
      // in ADR-0029 slice 4; `bulk: "array"` no longer requires form mode.
  ] }

// Row (operates on the one row)
"config": { "rowActions": [
  { "name": "amend", "label": "Amend…", "icon": "edit", "menuLocation": "amend",
    "enabledWhen": "status == 'OPEN'",   // bare identifiers = the row's fields (row scope)
    "target": { "command": "cmd.amend", "mode": "form",
                "bind": { "orderId": "row.key", "qty": "row.qty" } } }
] }
```

## Public interface

```ts
type ActionScope = 'global' | 'panel' | 'view' | 'row';
// `toolbar` and `overflow` are =<1.8 only — the pin model replaced them at 1.9 (ADR-0029 §6).
type Placement = 'menu' | 'toolbar' | 'context' | 'row-inline' | 'overflow';
type IconRef = string | { asset: string };

// Metadata declares a target presence-discriminated (one of command/builtin/openPanel/intent, no
// `kind`); the interpreter normalizes it to this tagged union:
type ActionTarget =
  | { kind: 'command'; command: string; mode: 'form' | 'submit'; confirm?: string;
      bulk?: 'array' | 'per-row'; bind?: Record<string, BindSource> }
  | { kind: 'builtin'; builtin: string }
  | { kind: 'openPanel'; panel: string; position?: OpenPanelPosition }
  | { kind: 'intent'; intent: string; context?: Record<string, unknown> }; // Phase 2

interface ActionModel {                 // resolved from metadata
  name: string; label: string; icon?: IconRef; scope: ActionScope;
  menuLocation?: string; // REQUIRED from 1.9. Position + leaf key, never the rendered text: `label`
                         // is what a user reads, on every surface (ADR-0029 §5 as gated).
  menuGroup?: string; menuOrder?: number; // 1.9+; groups sort lexicographically, then order, then
                         // nearest scope, then declaration order.
  placement: Placement; primary: boolean; // `primary` =<1.8 only
  toolbars?: Record<'topbar' | 'panel-header' | 'view-toolbar', 'pinned' | 'available'>; // 1.9+
  selection?: { mode: 'single' | 'multi'; min?: number; max?: number };
  enabledWhen?: string; visibleWhen?: string; requiredRoles: string[];
  target: ActionTarget;
}

interface ActionContext {               // assembled by the host at invocation
  panelId?: string; viewId?: string;
  selection?: { keys: RowKey[]; rows: Record<string, unknown>[] };  // view scope
  row?: { key: RowKey; fields: Record<string, unknown> };           // row scope
}

interface ActionRegistry {
  // visible + authorized actions for a surface, with enablement resolved against ctx
  list(scope: ActionScope, ctx: Partial<ActionContext>): Array<ActionModel & { enabled: boolean }>;
  invoke(name: string, ctx: ActionContext): void;          // binds + dispatches by target
  onChange(cb: () => void): Unsubscribe;                    // METADATA_UPDATE re-registration
}
```

## Internal design

**Registry.** Built by the app-shell interpreter alongside the panel catalog: global actions from
the top-level `actions[]`, and panel/view/row actions resolved while walking each panel's layout
(keyed by `panelId` / `panelId/viewId`). `METADATA_UPDATE` re-registers additively, like the
settings registry. Duplicate `name` within a scope is a publish-time validation error (server) and
a logged drop (client).

**Resolution at a surface.** `list(scope, ctx)` returns the actions for that surface, after:
(1) **authorization** — `requiredRoles` is a client-side **hide hint** only (effective = own ∪ the
target command's); the server's per-table/command authorization (doc 09) stays authoritative, so
this does **not** re-open ADR-0018's panel-level role-gating decision; (2) **visibility** — drop if
`visibleWhen` is false; (3) **enablement** — evaluate `enabledWhen` against `ctx` to set `enabled`.

This is a **new, client-side evaluation site with a new context**, distinct from doc 07's server-side,
column-typed virtual-table expressions. It runs the **action expression subset** — a bespoke, safe,
documented grammar in [`@soliscode/expr`](../../../../client/packages/expr) (NOT spec-CEL and NOT the
virtual-table language; no `eval`, no host access): literals, member/index access, `!`/`-`, the binary
operators `== != < <= > >= && || + - * / % in`, list literals, and the built-ins `size(x)` + `has(...)`.
`compile(src)` throws at parse time (a malformed guard **drops** the action, fail-closed); a runtime
type error makes the guard `false` (`enabledWhen`→disabled, `visibleWhen`→hidden). The **context** binds
by scope: at **row** scope `row.<col>` resolves the row's fields via a defined backing shape (`row.key`
is resolver-defined so a real `key` column can't collide); `selection.count` / `selection.keys` /
`selection.rows` are available at **view** scope, and `panel.id` (extensible) at **panel** scope. The
context shape and the `bind` grammar are a doc 07 fold-in obligation, alongside the `MetadataValidator`
checks.

The server-side **parse-check** is **implemented** (B5b-2): `webui-expr` is a Java port of this parser
(**parse-only** for action guards and binds — their evaluation stays client-side; from 1.34 the server
also evaluates command-param rules with a Java evaluator twin, ADR-0055 D3), and `MetadataValidator` parse-checks `enabledWhen` /
`visibleWhen` at every scope plus every `bind` source, so server-valid metadata can no longer silently
drop an action client-side. Parity is pinned by the shared fixture at `metadata/vectors/expr/`, run by
both languages; for action guards the contract is **accept/reject parity**, and since ADR-0055 D3 the
`value`/`bool` expectations run on both sides too (bar a record indexed by a number, client-only); error
wording is deliberately not pinned. Two client semantics the server mirrors
exactly: a guard is **trimmed** and a blank one means *absent* (not an error), while a `bind` source
gets no such path — a blank bind **is** a parse error on both sides.

**Invocation (`invoke`).** Re-checks authz + enablement, binds `ctx` → params, then dispatches by
`target.kind`:

- **command / `mode: "form"`** → open a forms-engine form for the command, **prefilled** with the
  bound params (forms-engine.md already supports prefill from a selected row); submission rides the
  normal `CommandTracker` lifecycle.
- **command / `mode: "submit"`** → optional `confirm` dialog, then submit through `CommandTracker`
  with the bound params. **Implemented in ADR-0029 slice 4**; `mode` is normalised on the model and is
  never absent (an omitted one is `form`).

  `confirm` interpolates a **restricted placeholder set** — `{selection.count}`, `{row.key}` and
  `{row.<column-id>}` — resolved by lookup, never evaluated: a confirm is UI copy in front of an
  irreversible action, and an expression evaluator inside it would make `{a + b}` legal in a sentence.
  Publish rejects an unknown placeholder; one that is permitted but has no value at runtime **aborts
  the invocation** rather than showing a sentence the author did not write. `row.*` resolves only
  where the action has a row context, so a view-scope multi-select confirm asks about
  `{selection.count}`.

  The confirm is presented through the ADR-0029 §9 invocation host but is **not** an ADR-0022
  framework dialog: no presentation setting, no "present as" switcher — a blocking gate on a command
  is not a surface the user chooses a shape for. Cancel is the outside-click and Escape outcome.

  A rejected submit surfaces **one notification carrying every field error**, since there is no form
  for `field_errors` to land on; it deliberately does not auto-open the form, which would change the
  action's contract after the fact.

  `confirm` requires an **explicit** `mode: "submit"` (under `form` it would gate opening the form),
  and is rejected on a toggle, whose pending token is claimed at click and would have to survive a
  window in which the data can change.
  **Multi-select** is governed by the target's `bulk`: `"array"` binds the selection to one
  **array/list-typed** param (e.g. `selection.keys`) and submits a single command; `"per-row"`
  submits one command per selected row, surfaced as a grouped progress toast. `MetadataValidator`
  checks `bind` against the target command's param types. *(doc 07 today has only scalar param types
  — `string|enum|int64|decimal|timestamp`; `bulk: "array"` requires adding a list param type — a
  fold-in obligation.)*
- **builtin** → the shell's built-in function map (settings dialog, save/load workspace, open
  notifications, etc.).
- **openPanel** → `layout.openPanel(panel, position)`.
- **intent** → the **in-app intent resolver** (ADR-0016 Phase 2, **implemented #69**; the *external*
  FDC3/OpenFin bridge is Phase 3). `{ intent, context? }` — the app-shell resolves the panels that
  declare they handle the intent (`panels[].intents`, FDC3 `listensFor`) and opens the sole handler,
  disambiguates several via a themed picker, or warns on none (never silent). Matching is by intent
  name only for now (context-type filtering + delivering `context` into the view are tracked follow-ups;
  the context is parsed/validated/audited, not dropped). The server rejects an intent no panel handles.

**Rendering surfaces** (`@soliscode/components` + chrome):

- **Menu bar** (global) — **=<1.8**: a flat strip. This bullet used to claim it was "built from global
  actions' `menuLocation`"; it was not — every global action rendered into one trailing group and the
  field was never read. **From 1.9** it is a real menu bar: segment 1 of a `menuLocation` names a
  top-level menu **by title**, a one-segment path renders inline in the bar (what globals did before),
  and longer paths nest. `menus[]` still *lowers* each item into a generated `legacy-menu:*` action, and
  a menu that both `menus[]` declares and a `menuLocation` names **merges**: lowered items first in
  their declared order, a separator, then authored actions by group and order. Demoting `menus[]` was
  the later target and is now done — see §5b of ADR-0029, which also records that the item allow-list
  had already bound it since 1.1.
> **From metadataVersion 1.9** the inline/overflow split below is the USER's pin list, not a declared
> flag: `toolbars` says which container an action may be pinned to (and which pins it by default). The
> overflow is no longer a fallback but the surface's **menu** — nested by `menuLocation`, grouped by
> `menuGroup`, holding every MEMBER of the surface (own-scope plus inherited actions that opted in
> through `toolbars`), with `role="menu"` and roving-arrow keyboard. A pinned action appears inline AND
> in the menu; the menu is the complete list, the pins are shortcuts. The `primary` wording in this
> section describes =<1.8.

- **Panel header** (panel) — `primary` actions as toolbar buttons, the rest in the header overflow
  menu, beside the framework built-ins (close/float/pop-out — #118, #119) the layout manager already
  renders. **As built (B3c, see the ADR's 2026-07-20 amendment)** this is a panel-level *content*
  toolbar — a `.sc-panel-header` strip at the top of the panel body, above its view layout — **not**
  chrome inside the Dockview tab. The **overflow menu is now implemented (#70)**: a shared
  `toolbarSlot` predicate splits members into inline buttons (`primary` / `placement: "toolbar"`) and a
  kebab overflow menu (the rest, and `placement: "overflow"`); true Dockview-tab-header integration
  stays deferred (#70 part 2).
- **View toolbar / context menu** (view) — selection-aware; an action with `selection.min` is
  disabled until the selection satisfies it. The toolbar shares the panel header's inline/overflow
  split (same `toolbarSlot` predicate + overflow menu), so the two surfaces can't drift.
- **Row** (row) — `rowActions[]` as the right-click context menu and, for `placement: "row-inline"`
  ones, inline (this line previously said `primary`, which was never what the code did — the inline
  row affordance has always been the explicit `row-inline` placement, and row scope is not pinnable)
  hover buttons. Inline **cell editing** stays governed by `editable[]` (grid.md); `rowActions` are
  row-level operations.

**Dismissal, and who owns Escape (#152).** A dropdown renders three ways — an AntD `Select`, a
row-inline popup, a value submenu — and any of them can be open *inside* something else that also
dismisses on Escape. The obvious implementation does not work and was tried twice: `stopPropagation`
does not stop other listeners on the **same** target, and `stopImmediatePropagation` stops only those
registered **after** it — but a host registers when its menu opens, necessarily before a submenu
inside it does. The innermost layer cannot win by listening harder.

So it wins by being asked. `escape-layers` (in `@soliscode/components`, low enough for every
dismissable to reach) is a claim stack: a dismissable calls `pushEscapeLayer(close)` while it is open
and disposes on close; a host consults `claimEscape()` **before** acting and does nothing if an inner
layer took the key. Two rules follow, and both fail in ways that look like the bug they prevent:

- **Every dismissable claims.** Not only the ones nested today — reachability is a property of the
  current layout, not of the control. The `Select` in the 1.9 menu bar is the worked example: it
  renders inside the same `<nav>` the bar's outside-mousedown test treats as "inside", so its list is
  open *under* an open bar menu, and before it claimed, one Escape closed both.
- **Every claim is disposed**, including on unmount. A layer left on the stack swallows every later
  Escape — worse than the original defect, and indistinguishable from it on screen.

A layer must also not **re-register while something inside it is open**: dispose-and-push lands last,
i.e. "innermost", so a parent re-pushing on every render would take the key its own child was owed.
That is why the registering effect depends on `open` alone and reads its callback through a ref.

**What a server-backed dropdown must render (§7).** The resolver returns `values`, `busy`,
`truncated` and `disabledReason`, and a surface that consumes only `values` is the failure this issue
exists to remove, one level in: it publishes clean, reaches the resolver, and still shows the user
nothing. Each of the three renderings owes all four — one **non-selectable** busy row (never the
declared values as a placeholder), `aria-busy` on the trigger, a stated truncation, and, on an error
or an empty answer, a control that **disables and closes its list, returning focus to the trigger**.
The close is enforced at the popup rather than in each owner, because the owners are where it gets
forgotten: a control whose model becomes `disabled` closes its own list.

## Interactions

- **app-shell** — interprets `actions[]` into the registry; renders the global menu bar; owns the
  built-in function map and `ACTION_LOG` capture (doc 10).
- **layout-manager** — supplies `ActionContext` from the panel host (`panelId`, `viewId`,
  `SelectionApi` snapshot, the hovered/target row). It does **not** render the action surfaces: as
  built, the panel-header strip and the row menu are mounted by app-shell (`PanelHeaderBar`,
  `RowActionMenu`), keeping `@soliscode/layout` free of the action registry.
- **forms-engine** — renders prefilled command forms for `mode: "form"`.
- **data-layer** — `CommandTracker` executes command targets and reports lifecycle.
- **notification-center** — the server-originated `NOTIFICATION` wire payload (doc 08) is
  **unchanged**; the client renders each `NotificationAction` through the same action dispatcher
  (`command` / `openPanel` / `ack` built-in) — a client-side convergence, not a payload change.
- **panel-linking** — the `intent` target dispatches through the Phase-2 in-app intent resolver.

**Protocol:** **no new SWP frames.** Command actions reuse `COMMAND` (doc 08) and the
`CommandTracker` lifecycle (`ack`/`result`/`reject`/`timeout`, `unknownOutcomeGuidance`); built-in
and navigation actions are client-only. Action invocations are `ACTION_LOG` capture points
(doc 10 already logs "command submitted" and "panel open").

## Migration

- **`menus[]`** → global `actions[]` with `menuLocation`. The interpreter accepts both; **Phase A lowers**
  each `menus[]` item into a generated global action and renders one action-derived tree. Amended by
  ADR-0022: `open-panel` items are removed at metadataVersion 1.1 and dropped at runtime in any
  document (a menu left without an actionable item is omitted); `builtin`/`separator` items remain
  fully functional. Only the later target — once the action schema carries explicit
  ordering/grouping — demotes `menus[]` to hints.
- **`editable[]`** → unchanged for inline cell editing; row *operations* move to `rowActions[]`.
- **`NotificationAction`** → its `NOTIFICATION` wire shape (doc 08) is unchanged; only the *client*
  rendering routes it through the shared action dispatcher (no protocol change).

## Failure modes

- **Unknown target** (command/panel id) — publish-time validation rejects it; at runtime a
  defensive guard disables the action and logs.
- **`enabledWhen` expression error** — a parse error drops the action at interpret time; a runtime
  evaluation error treats the guard as *disabled* / *hidden* (fail safe).
- **Command reject/timeout** — handled by `CommandTracker` UX (forms.md), incl.
  `unknownOutcomeGuidance`; bulk per-row failures report per-row in the grouped toast.
- **Unauthorized at the server** despite a client-shown action — server `SUBSCRIBE`/command reject
  is authoritative; the action result surfaces the rejection.

## Performance notes

Actions are **user-initiated and low-rate**, so they ride the normal React path and never touch the
data-plane hot path (L3 unaffected). `enabledWhen` is evaluated lazily per surface open (e.g. on
context-menu/toolbar render), not per frame; results may be memoized per `(action, rowKey)` and
invalidated on the row's delta.

## Testing notes

- Unit: interpreter (metadata → registry across the four scopes), binding resolution
  (`row.*`/`selection.*`/literal), authz + `enabledWhen`/`visibleWhen` filtering, target
  dispatch (mocked CommandTracker/layout/shell).
- Cross-language: per-level action declaration is validated by the server (`MetadataValidator`) and
  interpreted by the client — pin shared valid/invalid fixtures (CLAUDE.md cross-language drift
  rule), e.g. duplicate `name`, unknown command/panel target, bad `menuLocation`.
- E2E: a row action opening a prefilled form and submitting; a view action over a multi-row
  selection; a global action opening a panel; authz hiding an action.
