# ADR-0028: Panel-scope settings ride the workspace's per-window panel state, reached from a panel-header gear

- **Status**: Accepted (Codex design gate 2026-08-22, four rounds. Draft 1's persistence decision
  was wrong for a reason the spec had already encoded. Draft 2 put it in the right document and then
  claimed four things about that document's lifecycle that are not true — all corrected below)
- **Issue**: #146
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
  `SwpEndpoint.isAddressableSettingsScope` admits only `global` and `app:<trustedAppId>`, because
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
