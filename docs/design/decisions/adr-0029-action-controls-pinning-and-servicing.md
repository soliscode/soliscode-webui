# ADR-0029 — Action controls, user-pinned toolbars, menu completeness, and server-serviced parameter collection

- **Status**: Accepted (Codex design gate 2026-08-24, four rounds: reject → approve-with-changes; all
  22 findings folded in below). **Amended 2026-08-24** during slice 1b-1 — a data-backed `state.when`
  toggle renders inline in the grid row and is row-scope only, because §2's pending rule needs an
  observer and no action surface is one (see the amendment under §2); the amendment passed its own
  gate 2026-08-24, two rounds: approve-with-changes → approve.
  **Amended 2026-11-17** (#355): `Plugin` and `ActionPlugin` move into `…datasource.spi`, ending a
  package cycle soliscode-parent 0.1.9's architecture gate refuses (see the last amendment).
- **Issue**: #148
- **Date**: 2026-08-24
- **Amends**: **ADR-0019** — reverses its "user-rearrangeable action placement" rejection, and retires
  `primary` / `placement: "toolbar"` in favour of a pin model; makes `menuLocation` required.
  **ADR-0023** — generalises the single `chrome.topbar.pins` list to one per toolbar container, and
  widens what a pin may reference from settings items to actions.
- **Extends**: **ADR-0022** (the four-presentation dialog framework now serves action parameter forms),
  **ADR-0015** (`metadataVersion` 1.8 → **1.9**), **ADR-0016**/#69 (unchanged; the `intent` target is
  untouched).

## Context

ADR-0019 built the scoped affordance layer: four positional scopes (global / panel / view / row), a
discriminated `target` union, `@soliscode/expr` guards, `bind`, bulk per-row and array, and the
inline/overflow toolbar split. What it did **not** build, and what #148 asks for:

| Requirement | Today |
|---|---|
| Control type — button, **toggle**, **dropdown** | Everything is a button or menu item. `ActionModel` has no control type and one `icon`. |
| **Every** action reachable from a menu | `menuLocation` and toolbar placement are **mutually exclusive** — `toolbarSlot()` returns `hidden` the moment an action has a `menuLocation`. Placement picks one surface. |
| **User** pinning of toolbar actions, over an app default | ADR-0019 explicitly *rejected* this: "the application curates placement; the user does not re-author it." ADR-0023's pinning covers **settings items on the topbar**, not actions. |
| Parameter collection in four presentations | ADR-0022's framework exists but serves only the three framework dialogs. The action command form is a **hard-wired AntD `Modal`** in `app-shell.tsx`. |
| **Server-provided** dynamic defaults, from the selection | Nothing. Param defaults are static; `bind` prefills from client-side context. No wire shape exists. |
| Actions serviced by plugins, one plugin many actions | Works — but rides `DataSourcePlugin.execute` + `Capability.COMMAND`, conflating "serves data" with "services actions". |

Two of these reverse recorded decisions, so this ADR is a gate, not a plan.

## Comparison with comparable frameworks

The action/command/menu problem is thoroughly solved elsewhere. Seven frameworks were examined for
what they settled on and where they disagree with the design below.

| | Control types | Identity vs placement | Guards | Toggle state | End-user customisation | Server-supplied fields |
|---|---|---|---|---|---|---|
| **VS Code** | command + `contributes.submenus` | command declared **once**, contributed to **N** menus by menu id, each with `group` + `@order` and `when` | `enablement` (a when-clause on the command) + `when` per contribution | not in the public manifest schema | keybindings; menu placement is not user-editable | no |
| **Eclipse RCP** | `<command style="push \| toggle \| radio \| pulldown">` with a `state` attribute | contributions to `locationURI`s | `visibleWhen` / `enabledWhen` core expressions | `style="toggle"` + `state` | perspective customise dialog | no |
| **Office ribbon + QAT** | buttons, toggles, split buttons, galleries | app-authored ribbon | — | toggle buttons | **Quick Access Toolbar: user adds, removes, reorders, and resets to default** | no |
| **Salesforce Lightning** | quick actions | global vs object-specific, assigned per page layout | — | — | admin-curated, not end-user | default field values |
| **ServiceNow UI actions** | form button / list choice / context menu | per-table, placement flags | condition script | — | — | client-script vs server-script split |
| **Kibana UI actions** | triggers → actions | actions attach to triggers | **async `isCompatible()`** | — | — | — |
| **Siren / Hydra** (hypermedia) | server-described `actions[]` | server-described | — | — | — | **`fields[].value`** — the server supplies each field's value |

### What this design adopts

- **Eclipse's `style` is our `control`.** `push / toggle / pulldown` maps almost exactly onto
  `button / toggle / dropdown`, and Eclipse pairs `style="toggle"` with a `state` attribute — the same
  shape as our `state` block. The closest analogue in the survey independently reached the same
  decomposition, which is the strongest available evidence that a control type belongs on the action
  declaration rather than on the surface that renders it.
- **Eclipse's `visibleWhen`/`enabledWhen`** — already ours since ADR-0019, same names.
- **Office's Quick Access Toolbar is our pin model**, including the two parts easy to omit: the user
  **reorders**, and there is a **reset**. Both are in scope below. (The parenthetical here first said
  the reset "comes free — the settings row's existing reset-to-inherited clears the user's list".
  **Superseded** by *§6 as gated*: the pin setting is `ui.hidden`, so no settings row is ever rendered
  for it and the generic reset is unreachable. The pin editor owns an explicit reset-to-**inherited**.)
- **Siren's `fields[].value` is precedent for server-described field defaults** — not for a round-trip
  (Siren describes an action inline in a representation; we fetch on open). Its example is worth
  reading directly:
  `{"name": "orderNumber", "type": "hidden", "value": "42"}` alongside `{"name": "productCode",
  "type": "text"}` — a bound param carrying a server value, beside one the user supplies. That is
  precisely the `bind` / server-defaults split, arrived at independently.
- **ServiceNow's client-vs-server split** is our `builtin` vs `command` target, already built.

### Where this design deliberately diverges

1. **One menu path per action, not N contributions.** VS Code's central move is separating *identity*
   (a command, declared once) from *placement* (menu contributions, N per command, each with its own
   `group`/`when`). Ours couples them: one action, one `menuLocation`. This is deliberate — our
   positional scopes already partition the surfaces that VS Code's menu ids partition, so the
   multi-contribution case is narrower. **The cost is real and recorded**: an app wanting the same
   operation in two menus must declare two actions with the same target, and the two can drift.
2. **Guards are synchronous.** Kibana's `isCompatible()` is async, so an action can ask the server
   whether it applies before rendering. Ours is a sync `@soliscode/expr` evaluation, with the defaults
   round-trip as the only async step — and it fires at *invoke/open*, not at render. Availability that
   only the server can determine is expressed by server-side entitlement filtering of delivered
   metadata (#68), not by a per-render round-trip. Consistent with actions never touching the hot path.

### Three things the comparison surfaced that the requirement did not name

**A. Menu ordering and grouping stops being a follow-up and becomes a prerequisite.** ADR-0019 kept
`menus[]` as layout data explicitly "until the action schema grows explicit ordering/grouping". Making
`menuLocation` required means *every* action lands in a menu, so a panel with twenty actions gets a
twenty-item flat menu in declaration order. The three framework-authoring platforms in the table each
solve it explicitly — VS Code's `group` + `@order`, Eclipse's `locationURI` with `after=`/`before=`,
the Office ribbon's groups. This
ADR therefore folds ordering/grouping into slice 3 rather than deferring it; the requirement is
otherwise not deliverable in a usable form.

**B. Keyboard bindings are absent from the requirement, and present in every desktop-shell framework
surveyed.** VS Code (`contributes.keybindings` with `when`), Eclipse (bindings + schemes) and Office
(accelerators) all bind invocable operations to keys. Once actions are the single invocable layer, this is the next thing
users ask for. Named here as an **explicit non-goal** with the note that an action's `name` plus its
scope is already the stable identifier a binding would reference, so nothing here forecloses it.

**C. A command palette is the alternative to a required `menuLocation`, and it is what VS Code chose.**
VS Code's answer to "every command must be reachable" is not "every command must declare a menu path"
— it is the Command Palette, where commands appear **by default** and opt *out* via
`"when": "false"`. That inverts the authoring burden: reachability costs nothing, and `menuLocation`
becomes purely curation rather than a mandatory field. Recorded under Alternatives; the decision below
follows #148's answer (required `menuLocation`), but a palette is the single change that would let
that breaking requirement be relaxed later, and it is proposed as a follow-up.

## Decision

### 1. `control` — button, toggle, dropdown

A new optional `control` field on every action, default `"button"`. Valid at **every** scope; an
unknown value fails closed (the action is dropped client-side, rejected at publish).

```jsonc
{ "name": "cancel-order", "label": "Cancel", "control": "button", "icon": "close", … }
```

**Only a button collects parameters.** A toggle carries its state; a dropdown carries its selected
value. Neither ever opens a form. This is the rule that keeps the control types from each needing
their own invocation model, and it produces publish-time checks rather than runtime surprises:

- a **toggle** or **dropdown** whose target command has an unbound required param is **invalid**;
- a **dropdown** must leave exactly **one** param unbound, and that param must be **enum**-typed.
  "Unbound" is computed against the target's `bind` map: params the bind resolves are bound, the rest
  are not. Enum-*typed* is the param's declared type and is required whether or not options come from
  the server (§3) — the declared value set is what publish-time `bind` validation and the server check
  against; `optionsFromServer` replaces the value set shown to the user at open time, not the type.

### 2. Toggle state — three declarable sources, one of which has no target

```jsonc
// settings-backed — flipping the setting IS the action; no target
{ "control": "toggle", "icons": { "on": "eye", "off": "eye-off" },
  "state": { "setting": "grid.quickSearch" } }

// data-backed, expression form — no new subscription
{ "control": "toggle", "icons": { "on": "play", "off": "pause" },
  "state": { "when": "row.status == 'ACTIVE'" },
  "target": { "command": "cmd.setActive", "bind": { "orderId": "row.key" } } }

// data-backed, bound form — works at any scope, costs a subscription
{ "control": "toggle", "icons": { "on": "play", "off": "pause" },
  "state": { "table": "orders", "key": "row.key", "column": "active" },
  "target": { "command": "cmd.setActive", "bind": { "orderId": "row.key" } } }
```

- The `grid.quickSearch` above is now an **author-declared** boolean, not a framework one:
  [ADR-0040](adr-0040-search-action-replaces-loaded-rows-find.md) removed the framework setting of
  that name with the loaded-rows find. `grid.` is not a reserved prefix, so the example is still
  valid metadata — it simply no longer names anything the framework emits.
- **Exactly one** of `state.setting` / `state.when` / `state.table` — publish error otherwise.
- `state.setting` requires **no** `target`; declaring one is a publish error. The reverse holds for the
  data-backed forms.
- `state.when` compiles through `@soliscode/expr` like the existing guards, re-evaluating on delta for
  free. It resolves only where the context carries the data — and, per the amendment below, only at
  **row** scope, because view scope has no observer. **At any other scope it is a publish error**, not
  a runtime fallback: a draft had it fail closed to *unchecked*, and
  the design gate was right that unchecked means "known false", not "state unavailable" — the control
  would lie about server state and invite a click based on data it never had. The server already
  parse-checks guards at every scope (ADR-0019 B5b-2) and knows the declaring scope, so this is
  catchable at publish. The runtime keeps a defensive **hidden** (never unchecked) for a document that
  predates the check.
- **A toggle is disabled while a multi-selection disagrees.** Determinate-only: no tri-state rendering
  and no "turn all on" convention, so a click can never mean something the control did not show.
- **Pending, never optimistic.** Between the click and the authoritative state, a data-backed toggle
  shows a **pending** state and is **unavailable** — it does not flip early. An optimistic flip that
  silently reverts is exactly the wrong failure for an operations UI, and it is indistinguishable from
  a successful change until the revert. **Pending ends when the bound state is *observed to equal*
  the requested value — not when it changes, and not on command success.** A first draft cleared on either, and the design gate found the race: a
  command can reach terminal success *before* its delta arrives, which would re-enable a control still
  showing the old value and admit a duplicate set. Success is an acknowledgement, not the state.

  Equality rather than *change*, because a change-triggered rule deadlocks on a **no-op set**: if the
  authoritative state already holds the requested value — a stale local render, or another user got
  there first — no delta ever arrives and the control stays pending forever. The predicate is evaluated
  on every authoritative update **and once on entering pending**, so a no-op set clears immediately. A
  **failure** clears pending with the error, and a `COMMAND_TIMEOUT` lands in the existing
  **unknown-outcome** treatment (doc 07 `unknownOutcomeGuidance`) rather than guessing.

  **Unavailable, not natively disabled** (amended during slice 1b-1b). Disabling the *focused* element
  blurs it, and the inline surface reads that blur as "focus left the action cell" — so a keyboard user
  who activated a toggle would be ejected from the grid by their own click. Pending is therefore
  `aria-disabled` + `aria-busy`, keeping the control focusable, and **refusal moves into the affordance
  primitive**, which a natively disabled button had been getting from the browser for free. A control
  that is unavailable for any *other* reason — a failing guard, an indeterminate state — has no focus
  to protect and stays natively disabled. See `components/frontend/grid.md`.

  **And pending is bounded** (same amendment). "Only the data clears it" is right and incomplete: if the
  row is deleted, or the server acknowledges and never publishes, nothing is coming and the control
  stays visibly pending with no recovery but a reload. On terminal **success** the framework arms a
  *confirmation deadline* of the command's own `timeoutMs` (floored, so a fast command cannot warn
  before the data can arrive). If the data still has not confirmed, that attempt clears and the user is
  told the command completed but its state was not confirmed — a doubt, deliberately not a failure. The
  deadline is scoped to the **attempt**, not the toggle, so it says nothing once the data has agreed,
  the view has been torn down, or a later set has taken its place.
- **The target carries the desired state, not "flip".** The framework binds the *next* value, so the
  command is a set, and a duplicate or double click is idempotent rather than a second inversion.
  A settings-backed toggle has no such window — the write is local and immediate.

#### Amendment (2026-08-24) — a data-backed toggle must be able to OBSERVE, so it renders in the row

Found implementing slice 1b-1, and it re-opens where these toggles live rather than how they behave.

§2's pending rule — *pending ends when the observed state equals the requested value* — has a
precondition nobody wrote down: **the control must be able to observe the authoritative value.** No
action surface can.

- The **view toolbar** reads `state.when` against `selection.rows`, and `selection-store.ts` says in
  its own header that "the grid only pushes on a genuine selection-set change (**not on a data
  rebind**), so this stays low-rate". That is deliberate — ADR-0019 B0 keeps action surfaces off the
  data plane, per L3's requirement that actions never ride the hot path. So the toolbar never sees a
  row's value change: the toggle shows stale data and pends forever.
- The **row menu** is worse: it is transient and closes on invoke, so there is no surface left to
  render a pending state at all.

So §2 and ADR-0019 B0 want opposite things, and the gate did not catch it because the rounds asked
about the pending *race* and never about whether anything could observe. The rule was right; it had
nowhere to hold.

**Decision: a `state.when` toggle renders INLINE IN THE GRID ROW, and is row-scope only.** The grid is
the one surface that already holds live data and re-renders on delta, so observation is free there and
the pending rule holds as written. A `state.when` toggle declared at **view** scope, or placed on a
**toolbar**, is a publish error — the same both-sides treatment as every other rule here.

**It still appears in the row context menu, and §5 is unaffected.** A first draft of this amendment
made a menu placement a publish error too, which contradicted §5's "every action is reachable from a
menu" outright. The contradiction was the draft's, not §5's: a transient menu cannot *observe*, but
observation is only needed to render **pending** — and a menu that closes on invoke has nothing to
render it on anyway. Everything else works there:

- the item shows the state read **when the menu opened**, which is accurate at the moment the user is
  looking at it and is exactly what today's row menu context already carries;
- clicking submits the same SET, against the row the menu was opened over.

So a row toggle has two homes with honestly different capabilities — the inline control is live, the
menu item is a point-in-time invocation — and menu reachability keeps its invariant. What a surface
*cannot* do is silently render a pending state it will never resolve.

**This makes the two state sources genuinely different things, which is why both exist.** The
distinction was implicit before and is now the point:

| Source | Observes via | Valid where |
|---|---|---|
| `state.when` | the **row the grid is rendering** — no subscription, no cost, but only where a row is being drawn | row-inline only |
| `state.table` | **its own subscription** — it brings live data with it, and pays for it | any scope, including toolbars |

`state.table` therefore keeps the reach `state.when` loses. It is slice 1b-2 and its *behaviour* is
unaffected by this amendment — but "any scope" is a claim about reach, not a licence to skip the
question this amendment just proved matters. **A subscription is only an observer if its key resolves
to a stable identity**, so 1b-2's own gate owes: which key expressions are valid per scope; what a
view-toolbar toggle over a multi-row selection subscribes to (one subscription, N, or none); what an
unresolved or non-unique key does; and a bound on selection size. One rule is settled here because it
follows directly from the finding above — **`selection.rows` may not be a subscription identity**: it
is the stale snapshot that caused this amendment, and keying a live subscription off it would rebuild
the same defect one layer down.

#### The bound form, as gated (2026-08-25, slice 1b-2)

The four questions above were answered at a design gate, which returned *proceed with changes*. The
answers are the contract:

- **Which keys are valid.** A subscription identity must be an **identity, not a snapshot**. The key
  expression may read `row.*` (row scope only), `selection.keys`, the `app`/`panel`/`view` ids, and
  literals — and may **not** read `selection.rows`, at any scope. `selection.keys` is admissible
  exactly where `selection.rows` is not: a key is permanent and the subscription re-reads the value,
  so only the *set* changes, and that change legitimately updates the filter. An **unanalysable** use
  of `selection` is rejected too — an expression that cannot be proven not to read `rows` is not
  proven safe. The key may resolve to a scalar (one subject) or a list (N).
- **What a multi-subject toggle subscribes to: ONE subscription**, never one per subject. The key set
  becomes a server-side membership filter (`in`, or `eq` for a single key, matching the gauge), with
  the viewport derived from the **subject set** and never from a grid window. At row scope the owner
  is the action **column**, whose subject set is the keys its pooled cells are bound to.
- **Every observation carries the generation of the subject set it belongs to.** `updateFilter` does
  not empty the store, so rows delivered for the previous filter are still present the instant after
  the set changes; resolving a current subject from them is a stale read wearing a live one's clothes.
- **The bound is 256** — the server's own `RowFilters.MAX_IN_VALUES`, not an independent limit. Above
  it the toggle is **unknown** and opens nothing. Truncating is never an option: it answers a
  determinate-looking question about a set the user did not ask about.
- **Unresolved is unknown, never false**: a key that throws or yields nothing, a key matching no row,
  an absent column, or a set over the cap all read unknown and disable the control.
- **Pending is keyed per SUBJECT**, not per surface and not per subject-set. A subject leaving the set
  stops contributing to what the control shows *without* completing or failing its entry — the command
  is still in flight for that row, and that row is still what it will be confirmed against.
- **Two surfaces showing the same action get two subscriptions.** Sharing is an optimization, not a
  semantic requirement.

**Publish-time**, both sides: the table is declared and has **exactly one** key column (the gauge rule,
which exists because an unfiltered subscribe once sat behind a forever-awaiting dial); the column is a
declared **`bool`** column of it (`Boolean("false")` is `true`, so a string column would render the
opposite of what it says); the key parses and obeys the scope rule; and the action carries a `command`
target. The Java half analyses roots at **token** level rather than porting an AST — a property is
always the IDENT after a DOT and a root is always an IDENT that is not, which is narrower than the AST
question and avoids a second implementation of a subtle rule.

**Prerequisite: inline row affordances do not exist.** `placement: "row-inline"` is declared and never
implemented — `showsInRowMenu` routes it to the row menu, its own comment calling that "a TEMPORARY
fallback here until inline row affordances land", and `SolisGrid` renders no per-row action of any
kind. Building them is therefore the first half of this work, and it is worth more than the toggle: it
discharges ADR-0019's deferred inline `rowActions` and gives every row action a home. The cost
ADR-0029 already named stands — an interactive control inside a **recycling, virtualised row pool** is
where this gets hard, and the pool's reuse is precisely what a stateful control must survive.

**Alternatives rejected.** A **selected-row observer** — the selection store tracking value deltas for
the rows it holds — is the real non-row solution and deserves naming rather than dismissing: it is the
only option that would put a live toggle on a *toolbar*. Rejected here because it puts action surfaces
on the data plane, which is the thing ADR-0019 B0 exists to prevent, and because `state.table` already
reaches toolbars by paying for its own subscription explicitly rather than by widening a store that
documents itself as low-rate. If a toolbar toggle over a selection is ever wanted without a bound
table, this is the design to revisit — with a bound on selection size, since the cost scales with it.
Extending the selection store bought nothing else either: the toggle would still be absent from the
one surface that renders per row. Dropping the pending contract for a fire-and-forget
toggle with a failure toast reverses §2's central decision, which three gate rounds refined; an
optimistic flip that silently reverts is the wrong failure for an operations UI, and that has not
changed. Restricting to row menus leaves the contract formally unmet: the menu closes on invoke, so
"pending" would be a state nothing ever shows.

**The row-inline rendering contract**, because "put a control in the row" is not yet a decision. The
grid is imperative DOM over a pooled, recycled row set, and its cells are rewritten with `textContent`
on every bind and update — so an affordance that is merely *appended* would be erased by the next
delta.

- **A framework-owned synthetic column**, not an overlay and not React portals. The grid already has a
  column model with widths, pinning and visibility, and a cell is the unit it recycles and rewrites;
  an overlay would have to track row geometry independently of the virtualizer, and portals would put
  React inside a per-frame imperative render path the grid is deliberately not. The column is chrome,
  not data: it is not user-hideable, reorderable or resizable, and it pins to the same edge the app's
  row actions are declared on (default: right), at a width derived from the affordance count.
- **Its cells hold persistent elements the grid updates IN PLACE**, never rebuilt from `textContent`.
  The precedent already exists — `setCellState` updates a cell's classes and title without
  reconstructing it — and this is the same move one level up.
- **Pointer gestures are stopped at the action cell.** The grid binds `mousedown` for selection and
  drag-select, `click` for row activation, `dblclick` for the inline editor, and `contextmenu` for the
  row menu. Every one of them would otherwise fire underneath a button press, so the action cell
  suppresses propagation for all four — the same carve-out the editor and the tree expander already
  have in the mousedown guard.
- **Focus is a real requirement, not a detail.** The grid drives a roving virtual focus from its root
  with `aria-activedescendant`, and real focusable buttons inside a virtualised row conflict with that
  directly. **Designed and gated before the slice built on it** — see *Inline row affordances, and how
  focus works* in [grid.md](../components/frontend/grid.md). The shape is the WAI-ARIA grid pattern's
  own answer for a cell holding widgets, which is **not** the one this ADR guessed at: grid navigation
  and cell interaction are two modes, Enter enters the cell and moves real DOM focus to the first
  affordance, Escape exits. The guess — "controls reachable within the focused row" under virtual focus
  — has no basis in the pattern, and the grid already implements the real one once, for its inline
  editor.
- **Recycling is where a stateful control dies.** A pooled row is reused for a different key, so an
  action cell must re-read its state on every bind, and pending must be keyed by **row key** — never
  by row index or DOM identity — so reuse cannot leak one row's in-flight state onto another. This is
  the single most likely defect in the slice and the first thing its tests should attack.
- **A DROPDOWN's value list ships its own rules (#226).** The list is appended to `document.body` — the
  cell is pooled and rewritten per bind, so anything that must survive an open interaction lives
  outside it — and is positioned against the anchor from `getBoundingClientRect()`. That arithmetic is
  inert without a `position`, and for its first year there was none: `@soliscode/components` shipped no
  `sc-choice-*` rules at all, deliberately (#119 made the option separator an inline border, noting
  these were "hooks, not rules"), so the list rendered in normal flow at the end of the body,
  transparent, nowhere near its anchor. The hooks-for-hosts reading cannot hold on the only path that
  exists: a row-inline dropdown is **declared in metadata**, and metadata carries no stylesheet hook —
  there is no host who *can* style it. So the component owns its presentation, modelled on
  `.sc-col-menu`, token for token; the list is **clamped to the viewport and flipped above the anchor**
  when below will not fit, because a row near the bottom of a grid is exactly where a dropdown opens;
  and it injects into the **anchor's** document, not the global one, so a panel moved to another window
  styles and appends in the window it is actually in.

  **Nothing could have caught this.** jsdom computes no layout, so every unit test passed on an
  unpositioned popup, and **no bundled application declared a row-inline dropdown** — demo-system's
  row-inline action is a button, dev-harness's dropdown was view-toolbar pinned (the AntD `Select`, a
  different code path). A surface with full keyboard, focus-restore and escape-claim behaviour that
  nothing ever rendered. The component harness page (`dev-harness/index.html`) now mounts it bare, and
  `choice-popup.spec` asserts where it lands — the assertion only a real layout can make.
- **And the path is now declared (#227), which found the next one down.** `dev-harness.json` gained a
  row-inline dropdown, so the metadata path is exercised end to end: declared in a document, rendered
  by the synthetic column, picked by a user, arriving at the command. That round trip immediately
  showed the **side was being discarded**: `MarketSimulatorPlugin.placeOrder` read `symbol` and `qty`
  from the request and never `side`, writing a hard-coded `"BUY"` into every blotter row — so a
  dropdown could offer four sides, a user could pick SHORT, and the blotter recorded BUY. The whole
  `optionsFromServer` apparatus around that param (§7, #152) had been resolving values for a param the
  server then threw away, invisibly, because the only control that can pick one had never existed in a
  document.

  Two things follow for anything else declared-but-unrendered. The **cost of declaring it was
  measured, not estimated**: the synthetic column appears in a grid that had none, which #226 had put
  at "132 assertions across 24 e2e specs" from a grep — the real figure is **zero**, because the specs
  address cells by `data-col` name and rows by key, never by index or count. And the round trip needs
  somewhere to **observe** the command: a dropdown always submits, and a successful submit is silent,
  so the blotter — command-fed since M7.25 and bound by no panel until now — is what makes the
  submitted value visible at all.

**Re-slicing.** Slice 1b splits again: **1b-1a** builds inline row affordances in the grid (row-scope
actions as inline controls, surviving row recycling); **1b-1b** puts `state.when` toggles on that
surface; **1b-2** is unchanged. The declarative half already merged — parsing, the scope rules, the
validator and the vectors — stays, with `state.when`'s valid scope narrowing from view+row to row.

### 3. Dropdown — one action, one inline enum parameter

Picking a value invokes the action with that value bound to the named param. Options come from the
param's declared `enum`, or — when the action sets `optionsFromServer` — from the round-trip in §7,
fired **when the dropdown is opened**, not when the toolbar renders. (Opening-time, so a panel with
four dropdowns does not fire four requests at mount and serve stale lists.)

**An open dropdown is invalidated when its selection changes underneath it.** Options fetched for
selection A must never be invocable against selection B. The dropdown closes on a selection change, and
a reply whose selection signature no longer matches is **dropped, not painted** — the same
`selectionToken` guard the grid already uses for off-window RANGE replies (#53), reused rather than
reinvented.

```jsonc
{ "control": "dropdown",
  "target": { "command": "cmd.setVenue", "param": "venue", "bind": { "orderId": "row.key" } } }
```

### 4. Icons

`icons: { on, off }` for a toggle; `icon` for a button or dropdown. They are **exclusive by control
type** — declaring the wrong one is a publish error, not a silent fallback, so a toggle with a single
`icon` is caught at publish rather than rendering the same glyph in both states.

### 5. Every action is reachable from a menu; `menuLocation` becomes required

Each action appears in **its own surface's menu** — global in the app menu bar, panel in the panel's
kebab/overflow, view in the view overflow, row in the row context menu. All four surfaces exist today.
`menuLocation` is **required** from `metadataVersion` 1.9; publish fails naming the action.

Every control type renders in a menu: a **toggle** is a checked menu item, a **dropdown** is a submenu
of its values.

**Ordering and grouping ship with this slice** (finding A), as **separate fields** — not as syntax
inside the path. A first draft spelled it `"Order/1_lifecycle@10/Cancel"`; the design gate was right
that this is only conventionally parseable, needs an escaping rule for a literal `/` or `@` in a label,
and would reinterpret `menuLocation` strings existing documents already carry. VS Code keeps `group`
as its own property for the same reason.

```jsonc
"menuLocation": "Order/Cancel",   // unchanged meaning: a pure `/`-separated path
"menuGroup": "1_lifecycle",       // optional; groups sort lexicographically, separator between them
"menuOrder": 10                    // optional; within a group, then declaration order
```

`menuLocation` therefore keeps **exactly** its ADR-0019 semantics and no existing value changes
meaning. Group and order are optional; absent, an item sorts after grouped items in declaration order.

**The tie-break is part of the rule, not a follow-up.** Two actions can declare the same `menuGroup`
and `menuOrder` — most easily an inherited one and an own-scope one. They then sort **nearest scope
first** (row ▷ view ▷ panel ▷ global, the same precedence ADR-0019 already uses for name resolution),
then declaration order. Unstated, two documents differing only in declaration order would render
differently for no visible reason, so it is pinned by a fixture rather than left to the sort's
implementation.

**At row scope `menuLocation` is a label, not a hierarchy.** A row context menu is flat, so a
single-segment path is the norm there; `menuGroup`/`menuOrder` still apply and are how a row menu gets
its separators. Requiring the field at row scope buys the same thing it buys everywhere else — one
spelling for "what is this called in a menu" — without implying a row submenu tree.

### 5b. `menus[]` is demoted to layout data for lowered items only

ADR-0019 kept `menus[]` alive and said explicitly that it is "not demoted to hint-only **until the
action schema grows explicit ordering/grouping**". §5 grows exactly that, so the condition ADR-0019
named is now met and leaving `menus[]` untouched would ship two menu-authoring vocabularies whose
ordering rules disagree.

From 1.9, `menus[]` carries **only** the `builtin` and `separator` items it lowers into
`legacy-menu:*` actions, and those generated actions are exempt from §5's required `menuLocation`
because their position comes from the menu's own item order — they are internal-scope, menu-bar-only,
and never authored.

*(Amended at the slice-3 gate.* **That first sentence describes the status quo, not a change**:
`MENU_ITEM_TYPES_1_1` has restricted `menus[]` to exactly `builtin` and `separator` since
metadataVersion **1.1**, and `menus[]` has no group or order field to remove. The exemption is likewise
a no-op on both sides as the code stands — the server validates `actions[]` and never sees a generated
action, and the client builds lowered actions without routing them through `interpretAction` — so
implementing either as a new 1.9 guard would add a check that cannot fail.

§5b's one piece of real content is what neither sentence says: **a lowered item's position in the
merged menu.** Within a menu that both `menus[]` declares and a `menuLocation` names, lowered items
come **first, in the menu's own item order**, then authored actions by group then order, with a
separator between the two populations. That is an exception and is stated rather than derived: lowered
items carry no `menuGroup`, so §5's own default would sort them *after* every grouped action — putting
a document's declared menu behind the actions that merged into it — and the tie-break cannot separate
the two at all, because `menu` scope is not in `global`'s inheritance chain.*) An app is expected to move to `actions[]` + `menuLocation`; `menus[]` is not
removed here (that is a later major), but it gains no new capability and cannot express grouping or
ordering.

#### §5 / §5b as gated (2026-08-27, slice 3)

The last slice, and the second breaking one. Four decisions the sections above leave open would each
have shipped a rule that reads as a guarantee and cannot fire; they are settled here first.

**A surface's menu holds its MEMBERS, not only its own-scope actions.** §5's "each action appears in
its own surface's menu" names the *default home*, not the membership rule. Membership is
`toolbarSlot(scoped, ownScope) !== 'hidden'` — own-scope actions plus inherited ones that opted in
through `toolbars`. Reading it the other way would delete §6's inherited opt-in from the other
direction: a panel-scope action declaring `toolbars: {"view-toolbar": "available"}` and not yet pinned
renders today in every view toolbar's overflow, and under "own surface only" it would render on that
surface nowhere while still publishing and still being offered by the pin editor.

**`menuLocation` gets a grammar, because this slice makes it required.** It has none today: the server
never looks at it, and the client's whole treatment is a truthiness check, so `"   "` is a path and
`""` silently means absent. Required from 1.9: at least one segment; `/`-separated; every segment
non-blank; no leading or trailing separator and no empty interior segment; depth capped at 4.

**Blank is spelled in codepoints, because the two languages do not agree** — a first draft of this
paragraph said they did, delegating to `String.isBlank()` and `trim()` as "the same Unicode-whitespace
rule". Measured, they diverge in **both** directions: `U+00A0` (also `U+2007`, `U+202F`, `U+FEFF`) is
blank to JavaScript and **not** to Java, so a path with an `U+00A0`-only segment would have published
and then been dropped by the client, taking the action's menu entry with it and reporting nothing;
`U+001C` (also `U+001D`-`U+001F`) is blank to Java and **not** to JavaScript, which fails the other
way. The rule is the **union** of both notions plus `U+0085` (which neither calls blank and which
renders as nothing), written out on each side and pinned by a fixture in each direction — which is what
#141 meant, and what the first draft of this very sentence got wrong. The "plus" is stated because the
first correction claimed a plain union and a review checked it codepoint by codepoint. A segment cannot contain `/` and there is deliberately no escape — §5 rejected escaping, and the
cap is what keeps that honest. Enforced on both sides and pinned by accept/reject vectors, because
"whitespace" is a different rule per language unless the codepoints are written down (#141).

**`label` is what renders; `menuLocation` is position, not text.** ADR-0019 already defines `label` as
"menu/button text (+ accessible name)", the shipped renderer uses it, and ADR-0019's own row example
disagrees with itself (`"label": "Amend…"` beside `"menuLocation": "Amend"`). Making the leaf segment
the menu text would give every action two names, one of which the renderer ignores. So: the leaf is an
identity/position key, `label` is the string a user reads, everywhere.

That removes §5's stated reason for requiring the field at row scope ("one spelling for what this is
called in a menu"), and the honest replacement is narrower: requiring it at row scope buys a *position
and grouping key* in a flat menu, and one uniform rule instead of a scope-shaped exception. A row menu
gets its separators from `menuGroup`, and its single segment is what sorts within one.

**The ordering vector needs a shape the corpus does not have.** §10 asks for a fixture pinning the
`menuGroup`+`menuOrder` tie-break, but every client expectation the corpus can express resolves through
`atScope`, which returns document order and is untouched by either field — so the fixture would pass
identically whether the rule exists, is inverted, or is deleted. The corpus gains a **resolved-menu**
expectation (per surface: ordered nodes, items and separators), and the tie-break is mutation-verified
before the slice ships. That expectation is legitimately client-only — the server parse-checks and
never renders — the same narrower-contract pattern `metadata/vectors/expr/` already uses.

**Menu membership becomes unconditional, and that is what replaces the reachability rule.** Slice 2
recorded that a reachability rule "lands in slice 3"; it does not, and the promise is withdrawn rather
than deferred again. Required `menuLocation` places nothing by itself — that was slice 2's own finding.
What makes reachability structural is that every member of a surface appears in that surface's menu
whatever its `placement`. `placement` therefore selects only *additional* surfaces from 1.9:
`row-inline` adds the inline cell, `context` adds an inherited action to the row menu, and
**`placement: "menu"` is rejected at 1.9** — it now describes the default rather than a choice, and a
field that means nothing is the kind this ADR keeps deleting.

This closes a hole that exists right now: `{ "placement": "row-inline", "selection": … }` at row scope
publishes clean at 1.9 and renders on **zero** surfaces, because `showsInline` drops it (a selection
requirement cannot be met in a row context) and `showsInRowMenu` excludes `row-inline`. Under
unconditional membership it appears in the row menu.

**What slice 3 ships are the checks that CAN fail**: `menuLocation` present and syntactically valid;
exactly one segment at row scope; and no path that is both a leaf and a branch within one surface
(`"Order"` beside `"Order/Cancel"`) — a publish error, checkable per surface on both sides. Two actions
with the *identical* full path are legal and order by the tie-break; their labels differ, which is what
a user sees.

**Merging `menus[]` with `menuLocation`.** Segment 1 addresses a top-level menu **by title**, because
§5 promises no existing `menuLocation` value changes meaning and matching by id would break that. The
bar renders declared `menus[]` in document order, then menus brought into existence by a `menuLocation`
in first-referencing-action order. Within one menu, **lowered `legacy-menu:*` items come first, in the
menu's own item order, then authored actions by group then order** — stated as an exception rather than
derived, because lowered items carry no `menuGroup` and §5's default sorts ungrouped items *after*
grouped ones, and because the tie-break's first clause cannot separate the two populations at all
(`menu` scope is not in `global`'s inheritance chain, and registration order puts globals first).

**The path nests inside the one menu** on the panel header and the view toolbar, which have no bar
above them. The panel settings gear stays a sibling of that menu, not an item in it: it is ADR-0028
chrome for the panel, not an action.

**These are real menus, and that reverses a recorded decision.** `LabeledAction` says today that the
overflow "is deliberately a plain button list rather than `role="menu"` … so `menuitemcheckbox`
semantics would be a lie about the surrounding structure". From 1.9 the structure changes, so the
semantics follow: the three surfaces get `role="menu"`/`menuitem`/`menuitemcheckbox` with roving-arrow
keyboard navigation, `pressed` maps to `aria-checked` inside a menu and stays `aria-pressed` on a
toolbar, and that rationale is rewritten rather than left contradicting the code. The narrower reading
— keep flat popups, use the two new fields for headings only — is **rejected**: it would leave
`menuLocation` a path in the schema and not in practice, remove capability from `menus[]` that actions
could not then express, and force every already-published path to be reinterpreted when real menus
arrive.

**A 1.9 document that omits or malforms `menuLocation` keeps its action.** §10's "mirrored by an
interpreter drop" is right for a field the client would otherwise act on wrongly; here dropping the
action would also remove it from its toolbar and from any pin list naming it, so an authoring slip
would amputate a working affordance. Publish is the enforcement point; the runtime logs and renders the
action without a menu home. This matches how 1.9 already treats `primary` — the field is dropped, the
action is not — and is pinned by a vector carrying **both** halves.

**`labelStyle` governs the bar and the strips, never menu items.** A menu of unlabelled glyphs is what
`"icon"` would otherwise produce; menu items always show their text.

**`bulk: "per-row"` requires `mode: "submit"`** at 1.9, as §9b deferred. The client mirrors the
rejection: per-row routes before any mode branch, so a `form`-mode per-row action changes nothing at
runtime today and would otherwise keep spreading through unvalidated local metadata.

**`optionsFromServer` is inert, and that is not this slice's to fix.** It is parsed, validated on both
sides, gated in `WELCOME`, and decoded by the worker — and **nothing in the window ever reads
`result.options`**, so a dropdown declaring it renders its declared enum forever. That is #143's shape
("an optional wiring is forgotten wherever nobody looks") in §3/§7's own feature. It is filed as its
own issue, and **#148 does not close until it lands** — recording it here rather than discovering it
after the umbrella is closed is the whole point.

**Kept cheap for the command palette**, which stays out of scope (the ADR's recommended follow-up).
Two constraints preserve that: nothing but menu placement may depend on `menuLocation`'s *presence* —
not ids, not pins (which key on the §7 wire id), not audit — and the own-scope-default-home behaviour
this slice retires is exactly what a later relaxation would restore. Relaxing a required field later is
additive; it is *adding* one that forces a breaking bump, so slice 3 forecloses nothing.

**Spec propagation and capacity.** Doc 07's action field list and its 1.9 line, and
`actions-framework.md`'s `ActionModel`, its menu-bar section (which already claims the bar is built
from `menuLocation` — it is not) and its Migration note all move with this slice. `MetadataValidator`
is 1931/2000 lines against the Checkstyle cap, so the menu rules land in a new class, as the pin rules
did.

### 6. Pins replace toolbar placement entirely

`placement` keeps only `menu | context | row-inline`. **Toolbar presence is purely the pin model.**

**Toolbar membership is declared per container, not as a boolean.** A first draft used
`pinnable` + `pinnedByDefault`, and the design review found the same defect twice: with no container
dimension, (a) there is no way to say *which* toolbar an action defaults into, and (b) the capability
`toolbarSlot()` has today — an **inherited** broader-scope action opting into a subordinate surface via
`placement: "toolbar"` — is silently lost. Concretely: a panel-scope "Export selected" that should
appear in every view toolbar beneath it would have had to be duplicated at view scope. So:

```jsonc
"toolbars": { "view-toolbar": "pinned", "panel-header": "available" }
```

- keys are toolbar containers — `topbar`, `panel-header`, `view-toolbar`;
- `"pinned"` = the user may pin it **and** it is pinned by default; `"available"` = the user may pin it,
  off by default; **absent = not pinnable in that container**, which is the default for every action;
- naming a container **at or below** the action's own scope is how an inherited action reaches a
  subordinate toolbar — the replacement for the inherited `placement: "toolbar"` opt-in;
- naming a container **above** the action's scope (a row action asking for the topbar) is a publish
  error: an action cannot surface where its context does not exist.
- `primary` and `placement: "toolbar"` / `"overflow"` are **publish errors** at 1.9, with the error
  naming `toolbars`.

**Storage generalises ADR-0023.** `chrome.topbar.pins` becomes `chrome.<container>.pins` for those
three containers. Row scope has no toolbar and is not pinnable. Each is a hidden `string` setting
holding a JSON array, `[global, app]` scoped, normalised by the existing `pin-policy.ts` (first-wins
dedupe, 32-entry cap), with the emitted declaration's default = the actions marked `"pinned"` for that
container.

**One list per container, holding two kinds of entry.** `chrome.topbar.pins` already pins *settings
items* (ADR-0023). Rather than a second parallel list — which would leave the ordering between a pinned
setting and a pinned action undefined — actions join the same ordered list under an `action:` prefix:

```jsonc
["theme.color", "action:save-ws", "action:panel.blotter/cancel-order"]
```

Bare ids stay settings ids, so **every list stored by ADR-0023 keeps its meaning unchanged** and the
two namespaces cannot collide. Settings items remain pinnable **only in `topbar`** — that is the
surface ADR-0023 built them for and the only one with a compact rendition — so a bare settings id in a
`panel-header` or `view-toolbar` list is pruned as non-renderable, by the same prune-don't-invalidate
rule below. An action entry is **scope-qualified** (`panel.blotter/cancel-order`),
because a panel action's identity is `(panelId, name)` and the list is app-scoped. Consequence, stated
plainly: pinning in one Blotter instance pins in **every** Blotter instance — that is what "per user,
per app" means, and it is the Office QAT model.

**Stale entries prune; they never invalidate the list.** A `METADATA_UPDATE` can delete, rename or
re-scope a pinned action, and a rename is indistinguishable from a delete plus a new action, so pins do
**not** migrate. `pin-policy.ts` already separates the two failure modes and this ADR keeps them
separate: a **structurally** invalid stored value (not a JSON array of strings) falls back to the
emitted default, while an entry that no longer resolves is **dropped on read, preserving the order of
the rest**. A user who has arranged nine actions and loses one to a republish must not lose the other
eight. Correspondingly, §10's "pin names an unknown or non-pinnable action" is a **publish-time** check
on the app's declared defaults only — never a runtime invalidation of a user's stored list.

The list is **ordered and user-reorderable**, with a reset. (This paragraph first spelled that
"reset-to-app-default is the settings row's existing reset-to-inherited". **Superseded** by *§6 as
gated*: a hidden setting has no row, and clearing an App-scope override falls back to the user's
GLOBAL list before it reaches the app default — so the control is reset-to-inherited, and says so.)

#### §6 as gated (2026-08-26, slice 2)

The decisions §6 leaves open, the defects in shipped code it would otherwise inherit, and three of this
slice's own first answers that the gate rejected. Two gates ran: the external review ruled on the model,
and the stand-in review that followed found that two of those rulings, implemented literally, would
certify reachability the runtime cannot deliver. Both rejections are recorded.

**`available` is not a default pin, and `pinned` differs from it only in the emitted default.**
`"pinned"` seeds the container's default pin list; `"available"` does not. **Both** make an action
*pinnable in that container*, which is what the pin editor offers; absent means not pinnable there.

**Both also grant an INHERITED action membership of that surface**, and that is not the rejected
reading returning by the back door — it is forced by §6. `toolbars` is what replaces the inherited
`placement: "toolbar"` opt-in, so a broader-scope action reaches a subordinate toolbar by naming it and
by nothing else; if only `pinned` granted membership, an inherited `"available"` action would be
pinnable and invisible until pinned, and the capability §6 exists to preserve would work for exactly
one of the two states. For an OWN-scope action the question does not arise: it is a member already, and
`toolbars` only decides whether it can be pinned. So the state answers "is it in the default pin list",
and the KEY's presence answers "does this surface show it at all" — one field, two questions, which is
the shape a reader is most likely to get wrong. A
first draft had `available` mean "in that container's overflow menu, promotable inline by pinning" —
the Office QAT reading — and the gate was right to reject it: it would make `toolbars` a second
menu-placement vocabulary one slice before §5 makes `menuLocation` the menu vocabulary. A second draft
then made the two states disjoint, so that a `"pinned"` action the user *unpinned* appeared in neither
the list nor the offer and could never be recovered except by discarding the whole override. Pinnability
and default membership are one field but two questions, and only the second is what `pinned` answers.

**Slice 2 deletes the two `menuLocation` hide-rules and NOTHING ELSE about toolbar membership.**
This is the correction that matters most, and it reverses this slice's first answer.

`toolbarSlot` (`action-placement.ts`) and `showsInRowMenu` (`row-action-menu.tsx`) each return "not
here" for any action declaring `menuLocation`. Once §5 requires the field on every action, the first
makes every action unpinnable and the second empties every row menu. Each is defensible alone and they
are jointly fatal; the second was missed in this slice's proposal and found at the gate. Both deletions
are **version-gated to 1.9** — a ≤1.8 document keeps the old behaviour.

What slice 2 must **not** do is delete `toolbarSlot`'s other rule, the one sending every non-`primary`
own-scope action to its surface's overflow menu. That fallback is the framework's actual reachability
guarantee today, and **`menuLocation` cannot replace it, because `menuLocation` places nothing
anywhere**: it is parsed, consulted twice to *hide*, and never read to build a menu. Global actions
render in a flat strip regardless of it; panel and view menus do not exist until slice 3. So a
panel- or view-scope action carrying only `menuLocation` publishes clean at 1.9 and renders on zero
surfaces — the "publishes clean, does nothing" failure this ADR exists to remove, which this slice's
first answer would have introduced while adding a publish rule that certified the opposite.

The overflow fallback therefore **stays until slice 3**, which builds the per-surface menus that
replace it. §6's "toolbar presence is purely the pin model" becomes true then, not here. Concretely, at
1.9 in slice 2: `toolbars` decides the **inline strip**, the overflow keeps its own-scope default home,
and nothing that renders today stops rendering.

**Consequently there is no reachability publish rule in this slice.** One was specified and is
withdrawn: with the fallback retained, slice 2 opens no reachability hole, so the rule could only ever
have fired on configurations that were already unreachable before it (`placement: "menu"` at panel or
view scope). A publish rule that cannot fail for the reason it was written is worse than no rule — it
reads, to the next author, as a guarantee. It lands in **slice 3**, where the overflow fallback retires,
`menuLocation` starts placing things, and "reachable" finally means something checkable.

**1.9 therefore means one thing here and a stricter thing in slice 3**, and that is accepted rather
than designed around. §5 requires `menuLocation` on every action, so no rule slice 2 writes is
forward-compatible with slice 3 short of requiring the field — which, per the paragraph above, would
demand a field that does nothing. Withholding `1.9` from the known-version set until slice 3 was also
weighed and rejected: nothing could then declare it, so the pin model would ship with no document
exercising it, which is the failure #145, #143 and #147 all were. The residue is bounded and named:
a 1.9 document valid under slice 2 may be rejected by slice 3, and `dev-harness.json` — the only
bundled document moving here — will need a second, small edit in slice 3 for `menuLocation` and for
`bulk: "per-row"`'s honest `mode`.

**Pin entries use §7's wire grammar, not §6's example.** The stored form is `action:` +
`formatActionId(scope, name)` — e.g. `action:view:panel.blotter/grid#cancel-order`, from
`@soliscode/protocol`'s `action-id.ts`, the helper the §7 frames and the Java `ActionId` already share.
§6's `panel.blotter/cancel-order` predates that grammar and is superseded. Two consequences follow from
reusing the helper rather than restating it: an action whose name is not an identifier cannot be
spelled, so the identifier rule of *Action names must be namespaced identifiers* (§7) **lands in this
slice**; and a view-scope action under a view that declares no `id` is **not pinnable**, enforced at
publish, because `interpreter.ts` already withholds `scopedId` in exactly that case (slice 5's lesson:
a defaulted view id is a client invention, and a pin list keyed on one would re-key itself on the next
republish).

That identifier rule's two narrow predecessors — the `optionsFromServer` check and
`checkDefaultsAddressable` — are **gated off at 1.9, not deleted**. Deleting them, as §7 first said,
would leave a ≤1.8 document with a non-identifier name publishing clean and failing at runtime, which
is the protection they exist for; and running them alongside the general rule would report one name
twice.

**A settings id may not begin with `action:`.** The claim that "the two namespaces cannot collide" is
not self-evidently true: a settings `id` has no charset rule beyond non-blank and the reserved
`chrome.`/`theme.`/`dialog.`/`sound.` prefixes, so an app could declare a setting named exactly like a
pin entry. `action:` joins that reserved list at 1.9.

**One list per container, N surfaces — and TWO predicates, named separately.** Conflating them is a
data-loss bug, not a tidiness question:

- **Render**, instance-aware: an entry renders where the surface is **at or below the action's declared
  scope** — how §6's inherited opt-in survives, a panel-scope action naming `view-toolbar` appearing in
  every view toolbar under that panel. An entry that does not resolve *on this surface* is **skipped**.
- **Prune** (write-time), instance-**agnostic** and container-**aware**: an entry survives if it names a
  declared action whose `toolbars[container]` is `pinned` or `available` — or, for `topbar` only, a
  pinnable settings id — regardless of which panel or view instance it belongs to.

Reusing the render predicate for the prune is the concrete failure: `togglePin` rewrites the whole
list, so a single pin, unpin or reorder performed on `panel.prices`'s toolbar would silently delete
every `panel.blotter` entry from the app-scoped list. Conversely, dropping the container dimension from
the prune keeps a view-only action in the `topbar` list forever. This also settles §6's earlier
sentence about a bare settings id in a `panel-header` or `view-toolbar` list: it is **pruned** at write
time (it is not pinnable in that container), which is what §6 said, and skipped at render meanwhile.

**A pin resolves by exact scope-qualified id.** `ActionRegistry.resolveWithScope` dedupes by *bare*
name with nearest-scope winning, so resolving a pin through a surface's resolved map would let
`action:panel:panel.blotter#cancel` silently bind to a *different* `cancel` declared nearer — a pinned
button that invokes another command. An entry matches one action identity; where a nearer same-name
action has shadowed it, the entry is **skipped, never re-bound**. Note that neither lookup exists yet:
`ActionRegistry.byId` indexes only menu- and global-scope actions, and both the editor and the prune
need an all-scopes `scopedId → action` index this slice must add.

**A DOCUMENT declares only settings ids in `chrome.topbar.pins`.** An `action:` entry there is a
publish error at 1.9 — which reverses this slice's own first answer, where such an entry was merely
checked against the actions declaring `toolbars.topbar`. The reason it cannot be allowed at all is that
`chromeTopbarPinsSetting` filters the declared list to settings ids, so the entry was **dropped and
took the framework default with it** (a present `pins` array means "deliberately bare"): an empty top
bar, published clean, with no diagnostic anywhere. The fixture that was supposed to cover it asserted
`valid: true` and carried no client expectation, which is why the corpus stayed green — a fixture
pinning one side of a cross-language rule. An action reaches the default list by declaring
`toolbars.topbar: "pinned"` on the action, and only that way. A USER's stored list is a different
thing and does carry `action:` entries: that is what the pin editor writes.

**Default order.** `topbar` = the ADR-0023 metadata/framework settings pins first in declared order,
then `toolbars.topbar: "pinned"` actions in declaration order — every existing document's topbar is
visually unchanged and action pins append. `panel-header` and `view-toolbar` take no metadata pin list
and default **specificity-first**: view ▷ panel ▷ global for a view toolbar, panel ▷ global for a panel
header. A `pins` key on any container but `topbar` is a **publish error** at 1.9 naming `toolbars`;
unknown chrome subfields are otherwise tolerated, so without this it would publish clean and be
silently ignored.

**The 32-entry cap is per RENDERED SURFACE, not per stored list.** ADR-0023's cap normalised a list
whose entries all rendered in one place. A `view-toolbar` list is now the union of every pinned action
across every view in the app, so an app with more than 32 publishes clean — each action is individually
valid — and the client silently drops the tail. Worse, under specificity-first the entries cut first
would be the *global* ones, which appear on every toolbar. Capping what a surface renders keeps the
number's original meaning (how many affordances fit in one strip) and makes the aggregate list's length
a non-event.

**`panel-header` and `view-toolbar` are APP-SCOPE ONLY.** `topbar` keeps ADR-0023's `[global, app]`.
This is the one place "scopes are unchanged" does not survive the change in what the entries are: a
global-scope list is shared by every app, and ADR-0023 could store one safely only because its entries
were the three app-invariant framework ids. These two lists contain nothing app-invariant, and the
cascade finds a global value before a declaration default — so pinning in app A would shadow app B's
emitted default with ids that do not resolve in B, rendering B's toolbars empty. A `view-toolbar` list
is app-wide by construction anyway (pinning in one Blotter pins in every Blotter, which §6 already
states), so app scope loses nothing.

**The pin editor is its own component, not a settings row**, and owes five behaviours the generic row
would have given it. ADR-0023 fences `SettingDeclaration` `type: "action"` to framework-emitted items,
so app actions must not be modelled as settings. The editor resolves each entry through its own
namespace — bare id → settings declaration, `action:` → the new action index — and renders label +
reorder + unpin over one ordered list, with the container's pinnable-but-unlisted actions offered
beneath. There is no cascade behaviour only `SettingRow` gets right (it delegates all of that to
`SettingsService`, and the pin list already bypasses the generic widget path), but these do not come
free: the **source badge**; **reset disabled unless overridden at this scope**; **surfacing a rejected
persist** — today's `togglePin` call site discards the promise, which the editor must not inherit; the
parent's **`service.onChange` subscription**, which `SettingRow` documents as a host contract; and the
**`setting.change`/`setting.reset` audit hook**, which today's pin toggle does not emit — this slice
decides that rather than inheriting it by accident.

Reordering is **keyboard-operable** (up/down controls, not drag alone): the "drag-only is not operable"
note under *Follow-ups and explicit non-goals* applies here, and a drag-only reorder is the "it renders"
bar this ADR declines.

**Reset is reset-to-INHERITED, and the earlier text saying it comes free is superseded.** Because
`chrome.<container>.pins` is `ui.hidden`, the Settings dialog never renders a row for it, so the
generic reset is unreachable — §6's "the settings row's existing reset-to-inherited" and the
Consequences line calling it reset-to-app-default are both wrong on this point. The editor owns an
explicit per-scope reset that clears the override at the active tab; on the App tab with a global
override present it falls back to *the user's global list*, not the app default, so it is labelled
**reset to inherited**, shows provenance, and is disabled when there is no override at that scope.

**`toolbars` keys validate against the three TOOLBAR containers**, not `CHROME_CONTAINERS`: that set
also holds `menubar` and `row`, neither of which is a toolbar and neither of which is pinnable. Row
scope needs no special case — ROW is deeper than every container, so the at-or-below comparison already
denies it every one.

**Nits settled.** `primary` is rejected by *presence*, so `"primary": false` also fails: a retired field
should fail loudly rather than be silently tolerated when inert. `placement: "menu"` stays legal and is
orthogonal to `toolbars` — both apply.

**This slice also carries its spec propagation**, which the slice table does not itemise: doc 07's
action field list and its stale §Versioning minor, and `actions-framework.md`'s `Placement`/`primary`
type and its description of the `primary`/overflow split. `MetadataValidator.java` is 11 lines from its
2000-line Checkstyle cap, so the pin-list rules land in a new class rather than in it.

### 7. Server-supplied defaults and options — one new SWP frame pair

A new request/response pair, additive minor protocol bump, registered in `SwpCodec` (Java) and
`codec.ts` (TS), with shared vectors under `protocol/swp/vectors/codec/`.

- **Request identity is the scope-qualified action, not a bare name.** A first draft said "action id +
  selection keys"; the design gate was right that action names are unique only *within* a scope, so a
  bare name cannot identify a panel/view/row action server-side. The request carries the same
  **scope-qualified id the pin lists use** — `panel.blotter/view0/cancel-order` — plus the `tableRef`
  the selection belongs to and the **selection keys**. Keys, not rows: the server already holds the
  rows, and the client's copy can be a tick stale.
- **Response** carries param values (defaults) and/or option lists (for a dropdown).
- **Correlated, with the command lifecycle's existing rules.** Each request carries a correlation id,
  bounded by the target command's `timeoutMs`. A **newer request for the same surface supersedes an
  older one**, and a reply whose correlation is no longer current is dropped rather than applied — the
  same discipline as the dropdown's selection-signature guard (§3). Closing the form or dropdown
  cancels: the client stops waiting and drops any late reply.
- **Gated in `WELCOME`**, like every other protocol capability (the LOCATE/RANGE precedent, #53). A
  server that does not advertise it makes `defaultsFromServer` / `optionsFromServer` inert rather than
  hanging: the form opens on its static defaults and a dropdown shows its declared enum. This is the
  one place the fail-closed rule below does **not** apply — a capability the peer never claimed is a
  deployment fact, not a failure, and must not brick every action that declares it.
- **One-shot.** Fired when the parameter form opens, or when a dropdown opens. No re-firing on edit, no
  server-authored form schema — defaults and options only.
- **Fail-closed, per surface.** A form whose defaults request *fails or times out* **does not open**;
  the error surfaces. This matches the existing `bind` rule, which aborts rather than opening a
  partially-prefilled form. A dropdown has no form to withhold, so it renders **disabled with the error
  in its tooltip**.

#### §7 as gated (2026-08-25, slice 6)

The design gate settled the parts §7 left as prose. These are the contract.

**The frame pair is `ACTION_PARAMS_GET` / `ACTION_PARAMS`, 55/56, in `command.proto`** — the commands
band, not the queries band, because the queries (40–49) are "correlated request/response addressed to a
live `sub_id`" and this one is not: it names a table and selection keys and rides control sub 0, as
metadata does. Minor **1.16**. `defaults` is `map<string, FieldValue>` (exactly as `Command.params`
already is) and `options` is `map<string, ListValue>` — both carriers already exist, so the pair adds
none.

**The reply's failure is a typed code plus a message**, not a bare string: `CommandReject` already
spells failure that way, and support cannot act on "the dropdown is broken".

**The scope-qualified id becomes protocol syntax**, and the ADR's earlier sample
(`panel.blotter/view0/cancel-order`) is superseded: it is under-specified and cannot distinguish a
**view** action from a **row** action, which are different scopes over the same pair of ids. The
canonical form extends the client registry's existing scope-kind model, which is the one that already
encodes the real identity:

```
global:#<actionName>
panel:<panelId>#<actionName>
view:<panelId>/<viewId>#<actionName>
row:<panelId>/<viewId>#<actionName>
```

Parse/format helpers live in the **TS protocol package and the Java SWP protocol module**, mirrored and
pinned by shared vectors — not hand-rolled in `pin-policy.ts` or `interpreter.ts`, which is how one
identity becomes two spellings. Slice 2's pin lists use the same helper.

**Action names must be namespaced identifiers.** Panel and view ids already are; an action `name` is
only checked non-empty and unique within its scope, so it may legally contain `/`, `:` or `#` today.
Escaping was rejected as a permanent cross-language canonicalisation burden for a problem the schema
can simply not have — `name` is identity, `label` is the human-facing string. The rule is **breaking
and rides `metadataVersion` 1.9** with slices 2 and 3. Until then it is enforced narrowly, for actions
that declare `optionsFromServer`, and that narrow rule is deleted when the general one lands.

**The request carries the client's metadata version and etag.** A mismatch is a typed
`STALE_METADATA` reply, which the client treats as **inert** — the control falls back to its declared
values — rather than as a user-visible failure: metadata moved under a request in flight, which is a
race, not an error the user can act on.

**Supersession is the caller's, in ONE shared loader.** The transport correlates and times out; it
does not know what "current" means, which depends on the surface, the table and the selection
signature. But the guard belongs in a single action-params loader rather than in the dropdown, or every
future invocation surface reimplements it.

**While in flight the popup opens immediately** and shows one non-selectable busy row; the trigger is
`aria-busy`. It does not show the declared values as a placeholder — a list that changes under the
user's cursor is worse than one that is briefly empty. Escape or an outside click cancels, and a late
reply is dropped. On error or timeout the popup closes, focus returns to the trigger, and the control
is disabled with the error in its tooltip until the selection, the action or the metadata changes.

**An empty `options` list is a valid answer** meaning "no choices in this context": the control renders
disabled, not errored. Errors are for timeout, a failed request, a malformed reply, or missing data the
request required.

**Bounds, because a click-driven request still fans out across clients**: a session rate limit, a cap on
selection keys, and a cap on option count — beside the existing `MAX_LOCATE_PREFIX` / `MAX_RANGE_KEYS`
constants. The deadline is the target command's `timeoutMs`, capped, and it now rides on the request
(SWP 1.17) so the server can stop before a servicer runs.

*Amended during implementation (slice 7).* This paragraph first asked for **one in-flight request per
session** as well. Slice 6 added the field for it, and slice 7 found that nothing read it — a bound
that had a comment and no effect, which is worse than none, because the next reader takes it for a
guarantee. It is removed rather than completed, because it could not do the job it was named for: the
cost is a metadata filter, a second parse and a SHA-256, all spent *before* a servicer is reached, so
the only place a bound bites is before the filter — and an in-flight slot cannot refuse the request a
user actually wants (the newest) without inverting the client's own supersession rule. **A per-session
token bucket on `ACTION_PARAMS_GET`, checked before the filter, is what that bound should have been**,
and it is what exists. A byte cap on options remains outstanding; the count cap bounds the reply in
practice.

**Server-side rules.** Defaults and options are **entitlement-filtered server-side** and not trusted
from metadata; the returned values are re-validated against the current command param schema; and
defaults never overwrite a resolved `bind` value or a user edit — `bind` is the document's instruction
and the user's typing is the user's.

#### §7's option round-trip as gated (2026-08-27, #152)

§7's runtime contract was written in slice 6 for one surface — a toolbar `Select` — and slice 7 shipped
everything under it. Nothing ever read `result.options`, so a dropdown declaring `optionsFromServer`
rendered its declared enum forever: the feature validated, gated, round-tripped and changed nothing a
user saw. What follows is the contract restated for the surfaces that actually exist.

**There are THREE dropdown surfaces, not one, and a fourth reading of the same static list.** The
toolbar `Select` (`LabeledAction`), the row-inline popup (`inline-affordance.ts`), and — since slice 3 —
the value **submenu** inside a menu. The first two reach their values through `presentAction`; the third
reads `choiceValues` off the action directly. Wiring options into one or two of them would produce
another instance of exactly this issue, so there is **one resolver** and the renderers adapt to it,
the way `resolveParamsDefaults` is one thing the form and nothing else re-derives.

**In a menu, "the popup" is the value SUBMENU and "the trigger" is its parent item** — not the kebab,
not the menu bar. So: the busy row is a non-selectable `menuitem`; `aria-busy` goes on the parent
submenu item; an error closes the submenu and returns focus to that item, leaving the surrounding menu
open. Escape closing **only the submenu** has to be implemented deliberately, because both menu hosts
catch Escape at the document level today and would close the whole menu. And when the parent menu
dismisses for any reason, the request **cancels** — a reply delivered to a menu that is gone is a busy
state that never clears when it re-opens.

**The surface key identifies the live control COPY**, not the action: since slice 3 the same action can
be on screen twice at once — inline in a strip and as an item in that surface's menu, which is the
complete list. Keying on the action alone would make opening the menu copy cancel the strip copy's
request, which looks exactly like a dropdown that intermittently fails to populate. The key is the
surface instance plus the presentation branch plus the scope-qualified action id. **The selection stays
out of the key and in the request signature**, where the loader already puts it: a changed selection is
the same control asking a new question, and it should supersede itself.

**The "disabled until the selection, the action or the metadata changes" latch is keyed by the
SIGNATURE, and queried against the current one** — not stored as "the last error for this surface". A
disabled control cannot be opened, so it cannot issue the new request that would clear a
last-error-wins latch; it would stay disabled until something else happened to move. The signature is
the loader's, and computing it a second time elsewhere is the drift this ADR keeps removing, so the
latch lives with it.

**An empty `options` list gets the same latch.** §7 already says an empty list is a valid answer meaning
"no choices in this context" and disables the control rather than erroring. That state persists on the
same terms as an error — until the signature changes — or the control re-asks on every open and
re-renders an empty list each time.

**The resolver addresses the target param exactly.** `options` is a map; the dropdown reads the key its
`target.param` names. A reply that omits that key is **fail-closed**, not "fall back to declared" —
`unsupported` and `STALE_METADATA` are the two answers that mean "use what the document says", and they
are deployment facts rather than failures. `defaults` in the same reply is ignored here; it belongs to
the form.

**The client caps what it renders** at the server's own `MAX_OPTIONS_PER_PARAM`, and shows the
truncation as a non-selectable row. Silently rendering the first N of a longer list is a guard that
cannot fail — the user cannot tell a short list from a truncated one.

**A bundled app declares one.** No bundled document declares any `control` at all today (#150), so this
would otherwise land with nothing above unit level — for the second time on the same feature. The
bundled dropdown's **declared enum differs from the set the server returns**, deliberately: identical
lists make an e2e that cannot tell "the server's options rendered" from "the declared ones did".

**Out of scope, and filed rather than implied fixed:** at ≤1.8 the overflow still renders the toolbar
`Select` portalled to `document.body` inside a popup that dismisses on any outside `mousedown`, so
picking a value closes the host before the pick commits. Slice 3 fixed that only for 1.9 menus. It is a
dropdown defect, not an options defect, and shipping options onto that surface does not make it correct.

### 8. `ActionPlugin` — a new SPI in the same plugin artifact

A plugin jar may implement `ActionPlugin` alongside `DataSourcePlugin`, sharing discovery, shading,
descriptor and packaging (#46) — a new interface, not a new artifact kind. It services command
execution for action targets and the §7 request. One plugin services many actions, as today.

**Discovery and SPI versioning are per interface, not per artifact.** A descriptor advertises each
interface it implements with that interface's own version, so an existing data-source-only plugin stays
valid untouched, and a plugin implementing both negotiates the two independently — a bump to the
action SPI must not invalidate a plugin's data-source half. The API types stay parent-loaded exactly as
`DataSourcePlugin`'s do, so child-first isolation (#46) is unaffected.

#### §8 as gated (2026-08-25, slice 7)

**A neutral package, and `DataSourcePlugin` does not move.** *(This paragraph is superseded 2026-11-17, #355:
both types now live in `…datasource.spi`; see the last amendment. The rest of this section stands.)* `Plugin` and `ActionPlugin` live in
`com.soliscode.webui.plugin.spi`, not in `…datasource.spi` — which would have cost nothing today, since
that prefix is already parent-pinned and shade-excluded. A package name is **ABI**: it is half of the
`META-INF/services/<fqcn>` file name every plugin jar ships, so renaming it once plugins exist is a
breaking migration rather than the mechanical edit it looks like. Moving `DataSourcePlugin` is its own
deliberate change, not a side effect of this one. The new prefix **must** be parent-pinned, or
`instanceof ActionPlugin` fails across the child-first loader.

**One lifecycle, on a shared supertype.** `Plugin` owns `init`/`start`/`stop`/`health`/`reconfigure`;
both SPIs extend it. Two lifecycles over one set of resources is not a contract anyone can implement —
a `stop()` on one would leave the other live — and an action-**only** plugin needs somewhere to open a
connection pool, or the action SPI is useful only to plugins that already had a data-source half.
Extracting the methods is source- and binary-compatible, so the five existing plugins need no edit.

**Per-interface versioning, with a second manifest header.** `SolisCode-SPI-Version` keeps meaning the
data-source SPI; `SolisCode-Action-SPI-Version` is new. **Each is required if and only if the matching
service file is present**, so an action-only jar does not carry a data-source version and a
data-source-only jar is untouched. Two dumb headers rather than one header carrying a map: it keeps the
gate that rejects a jar **before any class is touched** trivial for both, independently. `HostSpi`
gains a version per interface.

**Discovery groups by class before instantiating.** Service files are per interface, so a class listed
in both would be constructed **twice** by `ServiceLoader` — two instances over one pool. Providers are
grouped by `provider.type()`, a class is instantiated once whatever roles it fills, and the same
`pluginId` arriving from two different classes is rejected. Nothing is constructed until after the
grouping and the manifest gates.

**Command ownership is per configured INSTANCE.** A plugin is instantiated per *source*
(`PluginContext.sourceId()` — "one plugin class, many sources"), so that is the only unit ownership can
attach to: the instance serving a command's source services that command. A plugin on the action path
does **not** need `Capability.COMMAND` — implementing the interface is the declaration, which is
precisely the conflation this ADR set out to remove.

**`execute` lives on `Plugin`, not on either subinterface** *(amended during implementation; re-gated
2026-08-25)*. As first gated, both subinterfaces declared `default void execute(…)` and the host chose
between them with an `instanceof`. That does not compile: a class implementing both inherits two
unrelated defaults with one signature — and "implements both" is a first-class case here, not an edge
one. The fix is not to make the plugin author write a disambiguating override; it is to notice what the
clash was pointing at. **Command execution is no longer a data-source operation.** It is one
interaction protocol used by whichever configured instance owns the command's source, so it belongs to
the type that IS that instance. One method, one dispatch, no precedence rule to remember, and no way
for two `execute` contracts to drift apart — which is the failure mode this ADR exists to remove,
arrived at from the other direction.

Declaring `execute` is not the same as being eligible for it, and eligibility stays role-specific: a
`DataSourcePlugin` must still declare `Capability.COMMAND`, while implementing `ActionPlugin` **is** the
declaration. `Capability.COMMAND` therefore narrows in meaning — "supports the data-source command
path", not "can service UI actions" — and every existing plugin keeps working unchanged.

What this deliberately cannot do is route only *action-invoked* commands: nothing server-side
distinguishes a command invoked by an action from one invoked by a form. If two callers need different
behaviour, that is two commands.

**§7 routes action → target command → source → instance.** The action's UI scope is not the routing
scope. `ActionIndex` therefore becomes an entry map — `actionId → {targetKind, targetCommandId?}` —
and command and source are resolved from the **same metadata snapshot** the index was built from, not
from a catalog that can drift underneath it. The action id stays the identity; the command id is
routing metadata.

**An action whose target is not a command gets its own code.** `ACTION_PARAMS_NOT_PARAMETERIZED`, not
`UNKNOWN_ACTION` — the action exists, and reserving `UNKNOWN_ACTION` for absent, malformed and
entitlement-hidden keeps it a single meaning. The client should not ask in the first place: it knows
the target kind at interpret time.

**Returned defaults and options are validated against the target command's param schema** before they
reach the client, and bounded. A servicer is plugin code; a default naming a param the command does not
declare, or an option list far past what a control can show, is not something to pass through.
Prefilling a form with a value the very command it is for will reject is a worse failure than saying
so, and one the user would read as their own mistake — so it is `ACTION_PARAMS_INVALID`, not a
half-filled form.

**Four more codes, because four different operators have four different problems**
*(added during implementation)*. `ACTION_PARAMS_SOURCE_UNAVAILABLE` — the target command's source is
not running. `ACTION_PARAMS_NOT_SERVICED` — the deployment services action parameters; the plugin
serving *this* action's source does not implement the SPI. `ACTION_PARAMS_INVALID` — the plugin
answered something its own command's schema rejects. `ACTION_PARAMS_DEADLINE_EXCEEDED` — see below.

**The request carries the caller's deadline** *(added during implementation; SWP 1.17)*. The answer is
resolved through plugin code of unbounded duration, reached after a full metadata filter, so the server
has to be able to ask "is anyone still waiting?" — a client past its deadline has closed the form it
was opening. Measured from when the *server* started work, which is the only clock either end can read,
and therefore conservative in the safe direction. Absent means the pre-1.17 behaviour.

**`table_ref` must belong to the action's view** *(added during implementation)*. It is
client-supplied and reaches a plugin that reads rows under it, and entitlement proves only that the
caller may see the table — not that the table has anything to do with the action, so a row action on
one grid could be asked about a selection in another. The declaring view's table is recorded in the
index alongside the target, and both failures answer `UNKNOWN_ACTION`, because a distinct code would
prove the table is real. A global or panel action is declared against no view, so entitlement stands
alone; that is the honest limit, not an oversight.

**Admission and reply are pinned to the same session tenure** *(added during implementation)*. All of
the above is computed outside the session's lifecycle lock, deliberately — it is a metadata filter and
then plugin code, and holding the lock across that blocks rebind, detach and teardown behind a
plugin's round trip. The price is that a RESUME can rebind and *reauthorize* the session underneath
it, and `runIfCurrent` cannot see a reauthorize that keeps the same socket. Both ends now fence on the
binding generation, so a servicer is only ever entered on a live tenure and its answer only ever
leaves on that same one.

### 9. Parameter collection moves onto `DialogHost`

The hard-wired `Modal` is replaced by the ADR-0022 presentation framework: metadata declares an allowed
subset and default per action; the interpreter emits the presentation setting; the user overrides
through the settings cascade and the in-chrome "present as" switcher. All four presentations, including
`window`.

The detached `window` case is a slice of its own: a dialog window already carries its own
`ConnectionClient`, but the command definition, `CommandTracker` and prefilled values have to be
carried across, and the §7 fail-closed rule means the defaults round-trip must resolve **before** the
window opens rather than opening a window that then closes.

#### §9 as gated (2026-08-26, slice 5)

**ONE framework dialog, narrowed app-wide.** `dialog.sc-command-params` joins ADR-0022's fixed
`KNOWN_DIALOGS` table (ceiling: all four; framework default `floating`), and narrowing happens where
every other dialog's does — the top-level `dialogs` block, keyed by dialog id.

This **amends the sketch above**, which drew `presentations` and `default` on the *action*:

```jsonc
// WAS, and is not what shipped:
"params": { "presentations": [...], "default": "floating", "defaultsFromServer": true }
```

ADR-0022's setting is addressed **by dialog id, not by invocation site**, so a per-action allowed set
has no setting to live in. Narrowing per action would leave `dialog.sc-command-params.presentation`
resolving successfully and then being silently vetoed for some actions — a settings row that means
something different depending on what you clicked, which is the same shape of defect this ADR keeps
finding. A dialog id per action was rejected too: it grows the settings surface with the document and
orphans a stored preference every time an action is renamed. **"How should command parameter forms
present?" is one preference**; parameter forms are one dialog class with dynamic content.

**`defaultsFromServer` is declared on the COMMAND, not the action.** It is the opt-in to ask the server
what *that command's* parameters should default to, and slice 7 routes the request by the target
command. On the action, two actions targeting one command could disagree about whether server defaults
are part of correctness — which is either two commands, or one servicer varying its answer by the
action context it already receives.

Its sibling `optionsFromServer` **stays on the action**, and the asymmetry is the point: that one is
about a *dropdown control's* value list, which is a property of the affordance, not of the command.

**The seam is body-agnostic.** Slice 4's `confirm` is a different BODY in the same host, sharing the
presentation resolution, the settings cascade and the invocation snapshot — not a second dialog path.
That is the whole content of this slice's dependency on slice 4, which therefore does not have to land
first.

**`window` is deferred** to a follow-up, and not advertised until its host exists. The paragraph above
is the stronger signal than the slice table's "incl. detached `window`": carrying the command
definition, the `CommandTracker` and the resolved values into a shell root that today has none of them
is a different mechanism from rendering a body in a drawer. ADR-0022's host gate is what keeps the
enum honest meanwhile — the declaration still emits and persists, so a stored choice survives, but
nothing offers a presentation with nothing behind it.

**An open form owns an immutable invocation snapshot.** Invoking captures the selection keys, every
resolved `bind` value and the server defaults *once*; the form then operates on that snapshot alone.
The consequences are the point, and they apply identically to all four presentations:

- **A selection change does not touch an open form.** It is not re-prefilled, not closed, not
  re-validated. A form the user has typed into must not silently change its own values because a row
  elsewhere got clicked — and a form that quietly re-targeted a different selection is worse than one
  that is out of date, because the submit button looks the same either way.
- **An owner panel or view closing does not close an open form.** The snapshot already holds
  everything the submission needs, and `CommandTracker` rides the connection rather than the panel, so
  the form stays usable. Discarding a half-typed order ticket because an unrelated panel was closed is
  a worse failure than an orphaned dialog.
- **What the user sees names what it will act on.** Because a form can outlive both the selection and
  the panel, it must state its subject — the row keys or the count it captured — rather than leaving
  the user to assume it follows the grid.

### 9b. `mode: "submit"` and `confirm` — as gated (2026-08-26, slice 4)

ADR-0019 defined both and deferred them; the client has been dropping any non-`form` mode ever since,
so a `submit` action publishes and then does not exist. This is what shipped.

**A confirm is NOT a framework dialog.** It reuses §9's invocation host — the same surface, the same
immutable snapshot, the same subject line, the same focus and stacking — but it gets **no
`KNOWN_DIALOGS` entry, no `dialog.<id>.presentation` setting and no "present as" switcher**. A confirm
is a blocking gate on a command, not a surface the user chooses how to see: "present my confirmations
as a left drawer" is a preference nobody has, and a drawer is a non-modal working surface, which is the
opposite of what a question blocking a command needs. This **narrows §9's "body-agnostic seam"**: a
confirm shares the host and the invocation model, not the ADR-0022 settings cascade.

**`confirm` interpolates a restricted placeholder set, not expressions.** `{selection.count}`,
`{row.key}` and `{row.<column-id>}`, resolved by lookup against the invocation snapshot. Not
`@soliscode/expr`: a confirm message is UI copy, and putting an evaluator inside it makes `{a + b}`
legal in a sentence and adds a runtime-error surface in front of an irreversible action. `row.*` is
only legal where the action actually has a row context — a view-scope multi-select confirm asks about
`{selection.count}`, never about an arbitrary row of the selection. A placeholder that cannot resolve
**statically fails publish**; one that is permitted but missing at runtime **aborts without
submitting**, rather than showing a literal `{selection.cont}` to a user about to confirm something.

**`confirm` requires `mode: "submit"`.** Under `form` it would gate opening the form rather than
submitting the command — a question in front of a question, and dead metadata whose author believes
there is a confirmation.

**A rejected submit gets ONE notification, with every field error flattened into it.** There is no form
for `field_errors` to land on (forms.md T5), and the three form-less paths that already exist
(`invokeBulkPerRow`, `submitChoice`, the toggle) drop them today — so nothing is lost only if the
flattening is explicit. A rejected submit deliberately does **not** auto-open the form: that changes
the action's contract after the fact, and a bound param is not necessarily a value the user should be
editing. An explicit recovery affordance — a notification action, or a sibling `form`-mode action the
author exposes — is the honest version, and is future work.

**Non-button controls are implicitly submit-only.** A toggle sets a value through a command and
collects nothing, so an absent `mode` stays valid, an explicit `mode: "submit"` is accepted as a
redundant restatement, and **`mode: "form"` is a publish error** — a contradiction, not a preference.

**`confirm` is rejected on a toggle in this slice.** §2's pending semantics are tight: a click claims a
concrete requested state and pending clears only when authoritative data matches it. A confirm inserts
a window between the click and the submission, so either pending lies before a command exists, or the
command that eventually goes no longer matches what the user clicked. Adding it later needs a separate
"awaiting confirmation" latch — pending must begin *after* the confirm, after re-reading state, and
abort if the state or the subjects moved.

**`bulk: "per-row"` keeps its shipped spelling here.** It already submits N commands and opens no form,
yet is reachable only under `mode: "form"` — a declaration that does not describe its own behaviour.
Requiring `mode: "submit"` for it is the end state, but it **breaks a published spelling and therefore
rides `metadataVersion` 1.9** with slices 2 and 3. Until then it is a documented legacy alias. What
this slice does refuse is letting the misleading spelling spread: `confirm` requires an **explicit**
`mode: "submit"`, so a legacy `form` + `per-row` action cannot acquire one.

### 10. Validation and fixtures

Every rule above is a `MetadataValidator` check mirrored by an interpreter drop, pinned by shared
fixtures under `metadata/vectors/actions-framework/` — the existing corpus. New vectors cover: unknown
`control`; toggle with zero or multiple `state` sources; settings-backed toggle with a target;
data-backed toggle without one; wrong icon shape for the control type; dropdown with zero or ≥2 unbound
params; dropdown whose unbound param is not enum-typed; missing `menuLocation`; a
`menuOrder` that is not an integer; `state.when` declared at any scope other than row, and placed on a
toolbar; `primary`,
`placement: "toolbar"` or `placement: "overflow"` at 1.9; a `toolbars` key naming an unknown container;
a `toolbars` key naming a container **above** the action's own scope; two actions colliding on
`menuGroup` + `menuOrder` (pinning the tie-break, not rejecting it).

Two rules that are deliberately **not** symmetric between the two sides, because conflating them is
what would destroy a user's toolbar:

- **publish-time** validates the app's *declared* defaults — a `toolbars` entry must name a real
  container at or below the action's scope;
- **runtime** never invalidates a *user's* stored pin list over an unresolvable entry. It prunes that
  entry and keeps the order of the rest (§6). Only a structurally malformed value falls back to the
  default, which is `pin-policy.ts`'s existing behaviour.

## Slicing

Each slice is its own MR and its own review. **Every slice carries its own validator rules and its own
cross-language fixtures** — there is no trailing validation slice. A first draft had one, and the
design gate was right to reject it: it would have let the two *breaking* slices land while the publish
checks that define what "breaking" means were still unwritten, so a 1.9 document could be published
that no validator rejected and the client silently dropped.

| | Slice | Breaking | Depends on |
|---|---|---|---|
| 1 | `control` + `icons` + toggle state sources + dropdown inline enum | | — |
| 1b-1a | Inline row affordances in the grid (prerequisite; discharges ADR-0019's deferred inline `rowActions`) | | 1 |
| 2 | Pin model replacing `primary`/`placement`; per-container ordered lists + reorder UI | **yes** | 1 |
| 3 | `menuLocation` required + `menuGroup`/`menuOrder`; every action in its surface's menu; §5b | **yes** | 1 |
| 4 | `mode: "submit"` + `confirm` (ADR-0019, deferred, currently fails closed) | | — |
| 5 | Parameter form onto `DialogHost` + the ADR-0022 pattern, incl. detached `window` | | 4, 6 |
| 6 | SWP defaults/options frame pair + `WELCOME` capability — protocol minor, both languages, codec vectors | | — |
| 7 | `ActionPlugin` SPI + plugin host wiring | | 6 |

Slices **1, 4 and 6** are independent and can land first; 5 needs 6 because `defaultsFromServer` is
part of what the form host must handle, and 7 needs 6 because it services that frame.

**Migration and rollout order.** Slices 2 and 3 land at `metadataVersion` **1.9** (current known set is
1.0–1.8). A document declaring ≤1.8 keeps validating under its own rules; **1.9 rejects** `primary`,
`placement: "toolbar"`, `placement: "overflow"`, and a missing `menuLocation`.

ADR-0015's "the client tolerates an unknown minor within a known major" prevents a *version wall*; it
does **not** by itself make an older client behave correctly against a 1.9 document, which may carry
`control`, `icons`, `toolbars` and `menuGroup` it has never seen. So the order is fixed and is part of
the design, not an operational detail:

1. **Clients first** — deploy the interpreter that understands the new fields. An older document is
   unaffected, since every new field is optional at ≤1.8.
2. **Server publish gate second** — enable 1.9 validation once clients can read what it permits.
3. **Bundled app definitions last** — `dev-harness.json`, `demo.json` and `demo-system.json` move to
   1.9 only after both. They all use `primary`, and most of their actions carry no `menuLocation`.

Reversed, step 3 before step 1 publishes a document whose toolbar affordances an older client renders
from fields it ignores — which is precisely a silent, partial UI rather than a clean failure.

## Alternatives considered

- **A command palette instead of a required `menuLocation`** (finding C). VS Code's model: actions are
  reachable by default through a searchable palette and opt out, so reachability costs no authoring and
  `menuLocation` stays optional curation. **Rejected for this ADR** because #148 chose the required
  field, and a palette is a new surface with its own search, ranking and recency behaviour. It is the
  recommended follow-up, and the one change that would let slice 3's breaking requirement be relaxed.
- **N menu contributions per action** (the VS Code model). Rejected: our positional scopes already
  partition surfaces, and a contribution list is a second placement vocabulary beside `menuLocation`.
  Cost recorded above.
- **Keep `placement`, add pinning on top of it.** Rejected in requirements gathering: it leaves two
  overlapping vocabularies for toolbar presence, and not every action reaches a menu.
- **Reuse `COMMAND` for the defaults round-trip.** Rejected: a command result is an *outcome*, not a
  typed value map, so it would need a payload shape anyway — and defaults would then be
  indistinguishable from a real operation in the audit log.
- **A virtual table keyed by the selection** for defaults. Rejected: forces every defaults provider to
  be modelled as a table, awkward for computed one-shot values.
- **Extend `DataSourcePlugin` with a defaults method.** Rejected: keeps conflating "serves data" with
  "services actions"; a sibling interface in the same artifact costs no packaging work.
- **Server-authored form schema** (constraints, visibility, allowed values — the Hydra/Siren maximum).
  Rejected as out of scope: it makes the form partly server-authored, which is a much larger commitment
  than prefill. The frame in §7 is shaped so it could carry more later without a second mechanism.
- **Tri-state toggle over a mixed selection.** Rejected: a third visual state plus a documented
  "click means turn all on" convention is a click whose effect the control did not show.

## Consequences

- **Positive.** One declaration model covers buttons, toggles and dropdowns at every scope. Every
  action is reachable without hunting a toolbar. Users curate their own toolbars with an app default and
  a reset, the model the survey shows is standard. Parameter forms gain the same presentation choice the
  framework dialogs already have. Server-computed defaults become possible at all. Action servicing gets
  an SPI that names what it does.
- **Negative / cost.** Seven slices, two breaking, a protocol minor bump, a new SPI, and edits to every
  bundled app definition. `placement` is reinterpreted, which touches every toolbar predicate
  (`toolbarSlot`, `showsInRowMenu`, the panel-header and view-toolbar surfaces). Data-backed toggles at
  global or panel scope each cost a subscription. Dropdown option lists fetched at open are a
  point-in-time snapshot — accepted, and the reason the fetch is at open rather than at mount.
- **Six defects the design gate caught, recorded so they are not re-proposed.** Four are the same
  shape — *a design that reads fine in prose and has no defined behaviour at the moment something
  changes underneath it*: a toggle between click and confirmation, a dropdown whose selection moves
  while it is open, a pinned action a republish deleted, and a defaults reply that arrives late. Each
  now names its rule. The other two are identity and honesty: a bare action name cannot identify a
  scoped action on the wire, and a toggle that renders *unchecked* when it simply has no access to the
  state is lying about server data.
- **Two defects the design gate caught in the pin model, recorded so they are not re-proposed.** A boolean
  `pinnable`/`pinnedByDefault` pair looks sufficient and is not: with no container dimension it cannot
  say which toolbar an action defaults into, and it silently drops `toolbarSlot()`'s inherited-opt-in
  (§6). And treating an unresolvable pin entry as an invalid list would make one republished action
  cost a user their whole arranged toolbar (§6, §10).
- **Reversals recorded.** ADR-0019's "the user does not re-author placement" is reversed for toolbar
  presence only — the user chooses *what is on a toolbar and in what order*, never what is in a menu or
  what an action does. ADR-0023's pin list stops being topbar-and-settings-only.

## Follow-ups and explicit non-goals

Two the design gate named that the requirement did not, added here rather than discovered later. (A
third — the ordering tie-break — is now stated in §5 where the rule lives, rather than deferred.)

- **Accessibility semantics for the new controls and the customisation UI.** A toggle needs
  `aria-pressed`/`aria-checked` and a pending state a screen reader can announce; a dropdown needs
  listbox semantics; the pin-reorder affordance needs a keyboard path, because drag-only reordering is
  not operable. In scope for slices 1 and 2 — named here because "it renders" is not the bar.
- **Server-side authorization at execution time is unchanged and remains authoritative.** A client
  acting on stale state — a pinned action whose entitlement was revoked, a snapshot whose rows moved —
  is rejected by the server exactly as today (ADR-0019: `requiredRoles` is a hide hint; doc 09 is
  authoritative). Nothing in this ADR moves an authorization decision to the client, and the
  invocation-snapshot rule in §9 deliberately does not create a trusted client-side context.



- **Keyboard bindings** (finding B) — not in scope; `name` + scope is already the identifier a binding
  would reference.
- **Command palette** (finding C) — recommended next, and the way to relax slice 3.
- **Split buttons, inline toolbar inputs, radio/segmented groups** — deliberately out of the first
  control set; each is additive.
- **Re-firing/dependent defaults** — the §7 frame is one-shot by decision; cascading pickers would need
  debounce, out-of-order handling and a don't-clobber-user-input rule.
- **Row-scope pinning** — no toolbar exists at row scope.

## Amendment (2026-08-28, #158): the row surface is icon-only, and the panel header is a topbar

Two corrections from running the demo-system app, which is the first bundled app to render these
surfaces at all (#150).

**A `row-inline` action must declare an `icon`, from `metadataVersion` 1.10.** §2 says the row
affordance is icon-only — a row is short, and the control carries its label as its accessible name
and its tooltip. The implementation honoured that in its *sizing* (a synthetic column of one glyph
per affordance) but not in its *rendering*: with no icon declared, `inline-affordance` falls back to
text, and the label was clipped ("Kill" as "Ki…").

The failure is invisible from below. The accessible name and tooltip are correct, so a11y assertions
pass and so does any test that queries by label — which is what the #155 e2e did. Only a screenshot
shows it.

The fix is at the point of authoring rather than at render, because the alternatives are worse: a
column sized to fit its text eats the grid width the row exists to show, and a generic fallback glyph
makes every un-iconed action look identical. It takes a **new minor** because a new requirement is
not additive — "valid at 1.9" must not change meaning for a document already published against it.
The built-in icon set gained the transport glyphs it was missing (`stop`, `trash`, `refresh`, `play`,
`pause`).

**The panel header lays out like the shell topbar, and a one-view panel folds its view toolbar into
it.** §6 gives `panel-header` and `view-toolbar` separate pin containers, and the implementation gave
them separate *strips* — so a single-view panel stacked two bars and the settings gear sat mid-row,
reading as one more action.

The containers are unchanged: `chrome.panel-header.pins` and `chrome.view-toolbar.pins` remain
separate, with separate editors. Only the rendering merges, and only when the panel has one view — a
multi-view panel keeps a per-view strip, because those actions act on a specific view and a
panel-level bar cannot say which. The order within the merged row is fixed rather than emergent
(surface menu, spacer, panel-header pins, folded view-toolbar pins, gear), because each editor can
reorder only within its own container and a user seeing one row would otherwise expect one ordering.

The header lends the toolbar a position and nothing else: the toolbar is still mounted by the shell
with its own selection subscription and its own scope. Re-rendering view actions inside the header
would have been a second copy of the enablement, dropdown-surface and bound-toggle wiring — which is
how the two would drift.

## Amendment (2026-11-17, #355): `Plugin` and `ActionPlugin` move into `…datasource.spi`

§8 as gated put `Plugin` and `ActionPlugin` in a neutral package, `com.soliscode.webui.plugin.spi`. That
package and `…datasource.spi` depend on each other: `DataSourcePlugin` extends `Plugin`, and `Plugin`'s
signatures use six `datasource.spi` types (`PluginDescriptor`, `PluginContext`, `Config`, `HealthStatus`,
`CommandRequest`, `CommandCallback`). soliscode-parent 0.1.9's architecture gate refuses a package cycle in
any module's main classes, with no suppression (its gate guard refuses ArchUnit configuration), so
`webui-datasource-spi` fails `mvn verify` on 0.1.9 until one direction goes (#354).

**`Plugin` and `ActionPlugin` move to `com.soliscode.webui.datasource.spi`.** `com.soliscode.webui.plugin.spi`
is removed, and with it its entry in the child-first loader's parent-pinned prefixes. Of the two ways to
break the cycle, this one changes the smaller ABI:

| | Moves | Breaks |
|---|---|---|
| **Chosen** | `Plugin`, `ActionPlugin` into `…datasource.spi` | the action service file's name, and the imports of `ActionPlugin` implementors: three plugins (this repo's simulator, market's `AdminCommandPlugin`, simulator's `SimulatorCommandPlugin`) and test fakes |
| Rejected | the six shared types into `…plugin.spi` | the imports of every plugin, data-source-only ones included (the two sibling repos' among them), and the plugin template |

§8 said the neutral package "would have cost nothing" in either place; the cost it named, renaming a
package once plugins ship it in a service-file name, falls only on the action SPI, which has three
implementors, against every data-source plugin for the alternative.

**A data-source plugin that does not name `Plugin` needs no change, at source or binary level.** Its
service file (`META-INF/services/com.soliscode.webui.datasource.spi.DataSourcePlugin`) keeps its name, it
implements `DataSourcePlugin` at the same FQCN, and javac qualifies a call to an inherited lifecycle
method by the static type, `DataSourcePlugin`, which resolves through whatever supertype the host's copy
has. A plugin that names `com.soliscode.webui.plugin.spi.Plugin` itself loads on the 0.6.0 gate and then
throws `NoClassDefFoundError` where that reference first links. The evidence below covers the in-repo
plugins, the template and the two sibling repos' data-source plugins (`VenueDataSourcePlugin`,
`SimulatorDataSourcePlugin`), none of which names it; the data-source SPI stays at 0.6.0, because every
plugin built against it is one of those (webui's releases are published locally only, ADR-0047, and its
consumers are the two sibling repos ADR-0043 lists).

**The action SPI is a breaking change, so it takes a new major: `HostSpi.ACTION_VERSION` 0.1.0 → 1.0.0.**
`Version.isLoadableOn` treats major 0 like any other ("same major, host minor ≥ plugin minor"), so only a
major refuses a 0.1.0 declaration. The simulator declares 1.0.0, in its descriptor
(`MarketSimulatorPlugin.ACTION_SPI_VERSION`) and its pom (`solis.action.spi.version`).

**No dual-support release cycle for this break (the owner's decision, 2026-11-17).** plugin-spi.md §SPI
versioning has a breaking change ship with one release in which the host accepts both shapes. This one
does not. The action SPI's three implementors are this repo's simulator and one plugin in each of the two
sibling repos ADR-0043 lists, soliscode-market (`admin-ui`) and soliscode-simulator (`simulator-admin-ui`).
All three have one owner, the siblings pin `webui.version` 0.1.2 (which predates the change), and webui's
releases are published locally only (ADR-0047). A dual-support release is possible without the cycle
(deprecated `plugin.spi` types extending the new ones, which depend only toward `datasource.spi`), but it
costs legacy types and a host adapter for the old nested `ActionParams`, carried for two consumers with
the same owner. Each sibling migrates when it moves past 0.1.2 instead, under an issue of its own:
soliscode-market#408 and soliscode-simulator#135 (imports, the service file's name,
`SolisCode-Action-SPI-Version: 1.0.0`, the TCK import of ADR-0037's amendment). The webui release after
0.1.2 is the first to carry the break. The refusal below stands in for the shim. plugin-spi.md records
the exception beside the policy, so the next major has the policy, not this precedent, to follow.

**A jar carrying the old action service file is refused, with a message that names the rebuild.** The host
refuses every such jar already: the iff-rule means an old action jar also has a
`SolisCode-Action-SPI-Version` header, so an action-only jar fails "no plugin provider found", and a jar
with both roles fails "manifest declares SolisCode-Action-SPI-Version … but the jar ships no matching
META-INF/services file". Both messages send the operator looking for a packaging mistake that is not
there. `readGates` therefore checks for an entry at
`META-INF/services/com.soliscode.webui.plugin.spi.ActionPlugin` **first**, before the
`!servesData && !servesActions` check, and refuses the jar as "built against the action SPI before 1.0.0
(it ships …plugin.spi.ActionPlugin): rebuild it against webui-datasource-spi, with the service file at
…datasource.spi.ActionPlugin, declaring SolisCode-Action-SPI-Version 1.0.0". The service file is named
because the likeliest jar here is one already rebuilt whose resource file was never renamed. Two tests
pin the message, not merely the refusal: an action-only jar and a jar with both roles, each with the old
file. The check can go at the action SPI's next major.

**A jar with both roles is refused whole, which stops the host booting.** §8's "a bump to the action SPI
must not invalidate a plugin's data-source half" holds for what it was written for, a data-only jar,
which nothing here touches. A jar with both roles is accepted or refused as one unit: loading its data
half alone would be the silent loss of a role that the iff-rule exists to prevent. Discovery refuses a bad
jar by aborting, so a host given a pre-#355 jar with both roles in `webui.plugins.dir` (this repo's
simulator, or either sibling's admin plugin) does not boot until the jar is rebuilt.

**What each claim rests on:**
- The cycle, and that `DataSourcePlugin extends Plugin` is its only `datasource.spi → plugin.spi` edge: on
  `a60b52e1` (#354's parent bump), `surefire:test@soliscode-architecture` in `webui-datasource-spi`, whose
  `noPackageCycles` report lists that one dependency in that direction.
- The implementors of `ActionPlugin`: `git grep -l "implements.*ActionPlugin\|extends.*ActionPlugin" -- '*.java'`
  gives `MarketSimulatorPlugin` in main code, and test fakes in the TCK, plugin host and monolith app.
  `find . -path '*/META-INF/services/*' -not -path '*/target/*'` gives one action service file, the simulator's.
- The sibling repos: `git grep -n -e "webui.plugin.spi" -e "datasource.spi.tck"` in `~/dev/soliscode-market`
  and `~/dev/soliscode-simulator` gives `AdminCommandPlugin` and `SimulatorCommandPlugin` (and their tests),
  one TCK subclass each, and, by `find … -path '*/META-INF/services/*'`, one old action service file each,
  beside a `DataSourcePlugin` one. Both pin `<webui.version>0.1.2</webui.version>` in their root pom.
- No data-source plugin's bytecode names `plugin.spi`: `javap -v` over every class in `target/classes` of
  `webui-plugin-sql`, `-rest`, `-kafka`, `webui-datasource-system`, `-filesystem` and `tools/plugin-template`
  finds no `webui/plugin/spi` constant, nor does `LC_ALL=C grep -rla webui/plugin/spi` over the siblings'
  built `VenueDataSourcePlugin` and `SimulatorDataSourcePlugin`. This repo's `webui-datasource-simulator`
  classes, and `DataSourcePlugin.class`, do: the search finds what it looks for.
- The existing refusals of an old action jar: `PluginDiscovery.readGates` and `version`, the "no plugin
  provider found" and "ships no matching META-INF/services file" branches.
