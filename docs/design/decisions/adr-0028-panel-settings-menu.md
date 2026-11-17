# ADR-0028: Panel-scope settings ride the workspace's per-window panel state, reached from a panel-header gear

- **Status**: Accepted (the framework entry it extends has since changed shape: ADR-0031 replaced
`linkChannel` with `instanceId` + `linkSources`. The rule this ADR establishes — that a write here is
FIELD-level, never a whole-entry delete — is what carried the change.) (Codex design gate 2026-08-22, four rounds. Draft 1's persistence decision
  was wrong for a reason the spec had already encoded. Draft 2 put it in the right document and then
  claimed four things about that document's lifecycle that are not true — all corrected below)
- **Issue**: #146
- **Amended by** [ADR-0040](adr-0040-search-action-replaces-loaded-rows-find.md): `grid.quickSearch`,
  this ADR's second worked example of a view-consumed panel setting, was removed with the loaded-rows
  find (#223). The decision and its applicability rule stand — `grid.flashDurationMs` is the surviving
  example and carries them unchanged. Every claim this document makes about the quick-search bar is
  struck in place rather than deleted, because the §5 reasoning about it is what ADR-0040 §2 follows.
- **Implements**: `settings-framework.md` §Surfaces (2) — "Panel header menu: declarations whose
  `scopes` include `panel`, rendered inline in a popover, bound to that panel's context" — specified
  and never built
- **Relates**: ADR-0019 (the panel header this hangs off), #34 (multi-window workspace v2), #143 (the
  widget `validate` wiring the popover must carry), #99 (cross-window settings sync, deliberately not
  used here)
- **Date**: 2026-08-22

## Context

There is currently **no way to reach a panel-scoped setting at all**. The global dialog excludes them
on purpose — "Panel/view-scope settings are edited from the panel header menu, not here" — and that
menu does not exist. Three gaps, only the first of which is the button:

1. **No affordance.** `panel-header-bar.tsx` renders panel-scoped *actions*; nothing offers settings.
2. **No persistence.** `connection-settings-store.ts` throws for anything but global/app.
3. **No resolution.** `PanelHeaderBar` builds its accessor as `{ appId }` — without the `panelId` it
   already has in props — so a panel override could not take effect even if it persisted. Same defect
   as #145's app-scope bug: **an accessor built without the context a scope needs makes that scope
   dead**, silently.

### The first draft got the persistence backwards, and the spec had the answer

That draft proposed keying panel values `panel:<panelId>` in the **settings resource**, treating
§Interactions' "panel-scope values ride `viewState` in the Workspace" as an unbuilt idea worth
declining. It is not. Two facts kill it:

- **Panel ids are deliberately not unique workspace-wide.** `workspace-document.ts` says so outright:
  *"two windows may open the same catalog panel; the link bus keys members by `(windowId, panelId)`
  for exactly this reason"*. A settings key of `panelId` alone would make changing one
  `panel.processes` header silently change another in a different window — while
  `features/settings.md` T2 defines `panel` as **"one panel instance (stored in panel view state)"**.
- **The settings resource is not addressable at panel scope, by design.**
  `WsResources.isAddressableSettingsScope` (moved from `SwpEndpoint`, #358) admits only `global` and `app:<trustedAppId>`, because
  *"the client does not get to choose which app's state it touches"*. A `panel:` path is rejected at
  the boundary, and loosening that gate to admit it would open the cross-app boundary it exists to
  hold.

So the spec was right, for a reason worth stating: **panel scope is per-instance, and the only
document that knows about instances is the workspace.**

## Decision

### 1. Panel-scope values live in `panelFramework`, the per-window framework-owned panel state

The slot already exists. `WorkspaceWindow` carries
`panelFramework: Record<string, PanelFramework>` — *"Framework-owned state (the link channel), keyed
by panelId — scoped to THIS window"* — currently holding only `linkChannel`. Panel settings join it:

```ts
interface PanelFramework {
  linkChannel?: string;
  /** Panel-scope setting overrides for THIS window's instance of this panel (ADR-0028). */
  settings?: Record<string, unknown>;
}
```

Identity is therefore `(window key, panelId)`, which is exactly the instance identity T2 asks for:
two windows showing `panel.processes` each keep their own header style, and neither disturbs the
other. No new scope-path encoding is invented, so the `app:`/`global` path grammar, its
`encodeURIComponent` convention, and the 191-byte settings-id cap are all untouched — none of them
applies to a structural key inside a document.

**Four things about this slot are narrower than "a per-panel state object", and each is work:**

- **`parseWorkspace` keeps only well-formed `{ linkChannel }` entries** and drops the rest, so a
  `settings` map would be stripped on every reload — the "looks wired, isn't" failure this ADR keeps
  meeting. The reader is widened with the same defensive shape-checking it already applies.
- **The in-memory shape is `Map<string, string>`** — panel id to channel — not a `PanelFramework`
  object. It becomes the richer shape, which is the bulk of the client-side change, and that forces
  **field-level mutation rules** where whole-entry deletion is used today: unlinking a panel currently
  deletes its entire map entry, and must instead clear only `linkChannel`; a settings reset clears
  only `settings[id]`. Deleting the whole entry stays reserved for closed-panel pruning. Without this,
  unlinking a panel would silently discard its settings.
- **A cross-window move does not carry it.** `MoveCapture` is `{ panelId, viewState, linkChannel }`
  and the adopting side restores exactly those. Draft 2 claimed settings would follow a panel "because
  the move already transfers the per-window fragment"; it transfers three named fields. `settings`
  joins them, and the ADR no longer gets that property for free.
- **Closing a panel discards its framework state.** The saver serializes only live panels, and
  `link-membership.reconcile` deletes the entry for any panel no longer live. Draft 2 claimed a panel
  closed and reopened keeps its overrides. It does not, and this ADR **adopts the existing pruning
  rather than changing it**: a reopened panel is a new instance, which is what "one panel instance"
  means. Changing it would make panel state outlive the panel in a document that prunes everything
  else about it.

### 2. A composite store, so `SettingsService` does not learn about windows

`SettingsService` already models panel scope correctly (`ScopedValue.key` is documented as `panelId`
for panel scope, and the cascade walks `{kind:'panel'}`). Only persistence differs by scope. So the
shell composes the store rather than the service growing a special case:

| scope | routed to |
|---|---|
| `global`, `app` | the existing connection settings resource (unchanged) |
| `panel` | the workspace document's `panelFramework[panelId].settings` for the current window |

The composite is a `SettingsStore` by interface, but two of its behaviours differ from the connection
resource's and the ADR states them rather than implying parity:

**Hydration is explicit, not part of `load()`.** `SettingsService.load()` runs from the connection
status effect; the workspace fragment arrives later, through `restoreFragment` after
`workspaces.load()`. `load()` applies its returned values once, so panel values restored afterwards
would never land. The shell therefore **applies them explicitly when the fragment restores**, through
the existing `applyExternal('panel', panelId, entries)` path — the same door cross-window changes use,
which already replaces a scope key's subset and re-notifies watchers.

**Panel writes are best-effort, and that is a real difference.** `SettingsService` treats
`store.save()` as the durability boundary for its optimistic-rollback baseline, and the dialog row
surfaces a rejection from that promise. The workspace saver is `void`, debounced, and swallows
failures. So the panel arm resolves on **enqueue**, not on durable save: a panel override cannot
report a persistence failure the way a global one can. That is consistent with everything else in the
workspace — layout, view state and link channel are all already best-effort — but it means the row's
error surfacing is inert for panel scope, and the ADR would rather say so than let someone discover it.

**Cross-window sync is deliberately absent for panel scope.** `subscribe` (#99) fans global/app
writes between windows; panel state is per-window *by definition*, so fanning it would reintroduce
precisely the collision this design exists to avoid.

### 3. The affordance: a gear in the panel header, using the topbar's icon

The existing `settings` icon-registry token — the same one `BUILTIN_ACTION_DEFAULTS.settings` gives
the topbar — so the two surfaces read as the same control at different scopes.

**It renders the dialog's row component, not bare `SettingsForm`.** The gate caught this: `SettingsForm`
resets only when a widget emits `null`, and swallows persistence errors; the *row* in
`settings-dialog.tsx` is what renders the source badge, the reset-to-inherited button and inline error
surfacing. Since reset-to-inherited is in this ADR's acceptance criteria, and an enum `Select` offers
no way to emit `null`, a popover built on `SettingsForm` would let a user set a panel override and
never clear it. The row component is extracted for reuse by both surfaces.

The extraction carries a contract with it: the row reads `source` and `hasOverride` directly and
relies on its **parent** subscribing to `service.onChange` to rerender on mutations that do not change
an effective value. The popover must provide that subscription, or the source badge and Reset button
go stale the moment they are used.

### 4. Every panel gets the gear, because one framework setting is always panel-scoped

`chrome.panel-header.labelStyle` gains `panel` scope. It is one of the few settings genuinely
*consumed* (`panel-header-bar.tsx:53`), so an override visibly changes that panel's header and
nothing else — demonstrable, and end-to-end testable.

That also settles the empty-state question, which the first draft left contradictory: with a framework
panel-scoped setting present in every app, the popover is never empty, so "every panel has a settings
menu" (the request) and "no control that does nothing" (ADR-0027) stop competing. The predicate is
still evaluated — **visible** panel-scoped declarations after `ui.hidden` filtering — so an app that
somehow has none still hides the gear rather than opening an empty popover.

That predicate has to join an existing one: `PanelHeaderBar` returns `null` when a panel has no
visible *actions*. A panel with settings and no actions must still render a header, or the gear has
nowhere to live.

Deliberately **not** the demo: `grid.flashDurationMs`, which the dev-harness declares and nothing
consumes — `mountTableView` never passes it to the grid. It appears only as a settings-dialog test
fixture. Choosing it would have produced a control that appears to work and changes nothing.

## Scope

**In**: the `panelFramework.settings` slot and its reader, the composite store, the panel-bound
accessor, the gear + popover reusing the dialog row, and `chrome.panel-header.labelStyle` becoming
panel-scopeable.

**Out**: `view` scope — and the two names are **different concepts**, which draft 2 conflated. T2's
cascade names `view-type` ("all panels of a view"); the `Scope` union's `view` is a per-leaf instance
keyed `panelId/viewId`. Neither has a surface or a consumer, so wiring either would be inventing a
feature; and deciding which one the union *ought* to mean is a separate question this ADR does not
settle. Nothing here blocks it — a `viewState`-backed route is the natural counterpart for the
instance flavour.

**In, and easy to miss**: pruning a closed panel's settings from the **in-memory service**, not just
the document. `SettingsService` keeps its own value map and resolves panel values by `panelId`, so
document-side pruning alone would leave a reopened panel in the *same session* still seeing overrides
the workspace has already discarded — persisted and live state disagreeing, which is worse than
either policy. The shell clears the scope explicitly on prune, through the same
`applyExternal('panel', panelId, [])` door hydration uses.

(An earlier revision of this section still claimed a reopened panel *keeps* its overrides, having
corrected that only where §1 states it. Two statements of one rule is how a document disagrees with
itself; the rule is stated in §1 and referred to here.)

### 5. Views read their panel's settings through `PanelHost` (#147, 2026-08-22)

§2–§4 gave a panel's settings a home, a surface and a resolver — for settings the **shell** consumes.
A mounted view could not read one at all: `PanelHost` carries `initialViewState`, `setViewState`,
`selection`, `link` and `requestReload`, and nothing else. So the only consumed panel setting was
`chrome.panel-header.labelStyle`, which the shell resolves for its own chrome.

That is why the popover in a real app showed exactly one row, and why adding more is not a metadata
edit. **A declaration nothing consumes is a control that appears to work and changes nothing** —
`grid.flashDurationMs` has been exactly that since it was declared: `SolisGrid` supports the option
and `mountTableView` never passes it.

**`PanelHost` gains `settings`**: a `SettingsAccessor` bound to the full leaf context
`{ appId, panelId, viewId }`, plus the accessor's existing `watch` for live changes. The full context,
not `{ appId, panelId }`: a `PanelHost` is built per VIEW (`createPanelHost(viewKey)`, where the key is
`panelId/viewId`), so binding only the panel would make `view` scope permanently unreachable from the
one place that could ever consume it. Panel-scope resolution is unaffected either way.

Every `watch` a view installs must be released in `MountedView.dispose`, or a panel reopened enough
times accumulates live subscriptions against a service that outlives all of them.

### An applicability rule, or this recreates the bug it is fixing

A panel-scoped declaration is **app-wide**: declare `grid.flashDurationMs` in `demo-system.json` and
every panel's popover offers it — including the CPU chart, the gauges and the pie, none of which
consume it. That is the same "control that appears to work and changes nothing" this section opens by
condemning, reintroduced four panels wide. The naive version of this change is worse than not making
it.

So the popover shows a panel-scoped declaration only where the panel can actually **consume** it:

- a view type declares the setting ids it reads (the table view: `grid.flashDurationMs`; it also read
  ~~`grid.quickSearch`~~ until [ADR-0040](adr-0040-search-action-replaces-loaded-rows-find.md) removed
  the loaded-rows find it toggled);
- the shell intersects that with the view types **the panel is currently mounted from** — a panel with
  a split showing a table and a chart offers the table's settings, because one of its views does
  consume them;
- framework panel-chrome settings (`chrome.panel-header.*`) always apply to any panel that renders a
  header, since the shell consumes them there.

Two edges the obvious reading gets wrong:

- **The MOUNTED definition, not the latest model.** A breaking metadata update badges a panel while it
  keeps running its existing view tree, so filtering from the new model would hide the grid settings
  from a table that is still on screen — or offer settings for a view that has not been mounted yet.
  The hosted types come from the `PanelModel` the panel was mounted from, and move on a successful
  remount.
- **Framework panels are not metadata panels.** `panel.sc-notifications` is special-cased and never
  goes through `mountPanel`/`PanelHeaderBar`, so it has no panel settings at all; and its synthetic
  catalog entry carries `type: 'table'`, which must not be read as "this panel hosts a grid".
  > **Amended by [ADR-0032](adr-0032-panel-events.md).** True of the notifications panel, and no
  > longer true of framework panels as a class. The event-log panel goes through `mountPanel` with a
  > builtin VIEW TYPE, precisely so it inherits the header — and with it the link controls and the
  > instance-id mint, without which it could not be linked at all and a pick could not even start.
  > It therefore does have panel settings, like any hosted panel. The special-casing above is the
  > shape being moved away from, not a rule to extend to the next framework panel.

The predicate stays where §3's already is — the trigger is hidden when a panel has no applicable
declaration — so a chart panel keeps its gear for the chrome setting and simply does not offer the
grid ones.

**Live, not on remount.** A setting whose effect appears only after a reload reads as broken, so the
two settings wired here update in place (one of the two since removed — see the amendment above):

- `SolisGrid.setFlashDurationMs` — and its mid-flash semantics are stated rather than left to be
  discovered: the flash timer captures the duration when it is scheduled, so a live change applies to
  the next batch, not the one already in flight. Re-arming a running timer would make a slider drag
  fight the animation it is adjusting; the next batch is a tick away.
- ~~`SolisGrid.setQuickSearch`~~ — **removed** by
  [ADR-0040](adr-0040-search-action-replaces-loaded-rows-find.md), and the two paragraphs below are
  struck rather than deleted because `openSearch`/`closeSearch` inherited both of their conclusions:
  the box is collapsed by default, so opening and closing it re-emit the viewport, and closing clears
  the query. Genuinely structural, and worth stating rather than discovering. The
  quick-search bar is built once into the root's child stack, and its own comment explains why it is
  *always present at a fixed height*: "toggling it never changes the body height (and so never churns
  the server viewport window)". Adding or removing it therefore **does** change the body height. So
  the setter re-emits the viewport after the toggle — `emitViewport` reads `clientHeight` live, so the
  server window follows — and disabling first **clears** the query and highlights, because leaving an
  active find filtering rows with no visible way to clear it is a worse outcome than not offering the
  toggle.

  It must not reuse `closeQuickSearch()` verbatim, which focuses the grid root: this toggle is driven
  from a control in the popover, and yanking focus out of the switch the user just flipped is its own
  small bug. The `Cmd/Ctrl+F` handler needs no change — it already re-reads the flag at event time.

**Declared panel-scoped in `demo-system.json`**, where the processes table updates constantly and the
effect of both is immediate.

**The grid is built lazily**, after the first `SUBSCRIBED` — so a watcher installed at mount cannot
simply call `grid?.setX()` and be done. A change arriving before the grid exists would be dropped and
the grid then built from stale values, which is the same lost-write shape as #146's suppressed save.
The watcher updates the captured values the constructor reads AND calls the setter when a grid is
already there.

Deliberately not extended to chart panels: the chart's live-updatable surface is windowing and
clipping, already driven by the range control, so a user-meaningful chart setting would be a new
feature rather than a new declaration.

#### As built

Four things the implementation settled that the design above left open, recorded so they are not
rediscovered:

- **The applicability rule is one module, `app-shell/view-settings.ts`** — `hostedViewTypes(panel)`
  (leaf `ViewModel.type`s, from the mounted definition) and `panelSettingApplies(id, types)`. It lives
  beside the shell rather than in the view modules so `PanelHeaderBar` can ask the question without
  importing `table-view` — and with it the whole grid — into the React chrome.
- **The framework rule matches `chrome.panel-header.` specifically, not a bare `chrome.` prefix.**
  `chrome.topbar.pins` (ADR-0023) is a global/app setting, and a bare prefix would have made every
  future topbar setting appear in every panel's popover.
- **The gear predicate and the popover list come from one call.** `visiblePanelSettings` gained an
  injected `applies` predicate (injected, because which ids a panel consumes is app-shell knowledge,
  not the settings package's), and the header passes the same predicate to both. Worth stating because
  the shell-level test could not catch a half-filtered header: `chrome.panel-header.labelStyle` always
  applies, so the gear renders either way. That case is pinned at the `PanelHeaderBar` unit level with
  a service registering *only* a grid setting — the one configuration where an unfiltered gear opens
  an empty popover.
- **An app that declares neither id keeps the grid's own defaults.** `SettingsAccessor.get` on an
  unregistered id resolves `undefined`, which the view passes through: `flashDurationMs` stays the
  grid's 400 ms ~~and the quick-search bar stays on (tables.md T9 makes it available on every table
  grid)~~ — since [ADR-0040](adr-0040-search-action-replaces-loaded-rows-find.md) there is no
  quick-search bar and no setting for one. So the wiring is invisible until a declaration exists.

One consequence beyond the demo: the dev-harness has declared `grid.flashDurationMs` at
`['global', 'app']` all along, and it was inert for the same reason. It starts working here too — the
plumbing is the fix, not the panel scope.

## Consequences

- A panel-scoped declaration becomes reachable, editable, and workspace-persisted (best effort, per
  §2) for the first time.
- Panel settings follow a panel across a **cross-window move** (#102–#104) only because this ADR adds
  them to `MoveCapture`; the move transfers three named fields, not the fragment. A property the
  settings-resource design would have lost outright, but not a free one here either — and it carries
  the adopter's existing exception: when the target window already has that panel open, adoption keeps
  the target's state rather than the arriving one, so the arriving overrides are dropped by design.
- A closed panel's overrides are discarded with its framework state, per the existing pruning.
- Resetting a workspace discards panel overrides with it. That is the cost of instance identity, and
  it is the trade the spec chose.
- `settings-framework.md` §Interactions is confirmed rather than amended; the first draft's proposed
  amendment is withdrawn.
