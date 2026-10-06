# ADR-0042: the column chooser lists declared columns, and a column may be declared off

**Status**: Accepted
**Amends**: [ADR-0028](adr-0028-panel-settings-menu.md) — tables.md T11 said the column chooser lived
in the panel settings menu. It never did, and it must not: the gear renders *setting declarations*
filtered by what the panel consumes, and a column layout is per-view state, not a setting. ADR-0028's
decision and its applicability rule stand.
**Issue**: [#230](https://gitlab.com/soliscode/soliscode-webui/-/issues/230)

## Context

Column layout (T11/T12) was implemented, persisted, and nearly unreachable. Every operation existed —
hide, show, pin, reorder, resize, and a `GridViewState` that persisted all four — but the only way into
the chooser was a **right-click on a column header**, and T12's "Reset columns" had no implementation at
all.

Three things were wrong with that, in rising order of severity:

1. **Right-click is not discoverable.** No affordance pointed at it; nothing in the panel chrome
   suggested columns could be changed.
2. **The one state that most needs the chooser cannot open it.** Hide columns until one is left and the
   header is a single cell; the grid refuses to hide the last visible column precisely because the
   chooser would otherwise be unreachable. The refusal is a workaround for a missing entry point.
3. **A header drag can only reorder what is on screen, within one pin region.** A hidden column could
   not be *placed* at all, and two columns far apart on a wide table could not be brought together
   without scrolling mid-drag.

And there was no way for an author to ship a wide table with a sane default screen: every declared
column was on, or it was not in the view.

## Decision

### 1. The chooser lists the view's DECLARED columns — never the table's schema

The obvious generalisation is a chooser over every column the table has, letting a user add one the
view does not declare. Rejected: **a view's column set is curated metadata.** It is chosen by the
author, validated at publish (refs resolve, `searchable` names text, formats parse), and referenced by
`columnGroups`, `editable`, sorts and filters. A user-added column has no declared title, format,
alignment, width or group — it would arrive as a raw ref with humanised capitalisation, and it would
make the view something the author never published and cannot reason about.

So the chooser is a **layout** control over a fixed set, not a view builder. An author who wants a
column available says so (§2). A view that declares **no** `columns` array still takes the live schema
whole, which is unchanged — and is exactly the case where a chooser earns the most, because the author
curated nothing.

### 2. `hidden` on a view column: available but off (metadataVersion 1.20)

The declarative half. `"hidden": true` means the column is in the view and the chooser lists it, but is
not shown until the user turns it on. Ten columns declared, four on, six one click away.

**A view may not declare every column `hidden`** — the result is a table with no columns, whose chooser
is the only way back, and which looks exactly like a broken panel. Refused at publish from 1.20; a view
declaring no `columns` at all is untouched, being the live-schema case rather than an all-hidden one.

**The refusal counts a survivor the way the CLIENT resolves one**, which is the whole of its
difficulty, and the first version got it wrong (MR review). `resolveColumnModel` drops a configured ref
that is not in the live schema, so counting the raw array let `[{ref: "sym", hidden: true}, {ref:
"columnTheTableDropped"}]` publish and then render nothing: the stale ref looked like the survivor. And
the obvious fix — intersect with the schema, then ask "are they all hidden" — answers *yes* for an
empty intersection and refuses a view that renders perfectly well, because where NO ref resolves the
client falls back to the whole schema. So the rule needs both: at least one ref must resolve, and among
those that do, at least one must be visible. A virtual table is left alone, the same split §5 of
ADR-0040 makes for `searchable`.

Fenced because it is a new field: an older server rejects the document outright, so the client's reader
is gated to match. Honouring it below the fence would mean a document that hides columns on a new
client and shows them on an old one.

### 3. Visibility becomes an override MAP, because a declared default needs an override

`GridViewState.hidden` was `string[]` — the ids the user had hidden. With §2 that shape cannot express
the user's decision: a column the author declared `hidden` and the user turned **on** is absent from
the list, which is indistinguishable from never having been touched.

So `hidden` is `Record<string, boolean>` and `Object.hasOwn` is the question asked — *exactly* the
pattern `effectivePin` already uses for `pinned`, where a `null` entry means "explicitly unpinned,
overriding the declaration". One mechanism, two fields.

**The legacy array still parses**, as "these ids hidden, everything else untouched". View state carries
no version to migrate on, those documents are in persisted workspaces right now, and that reading is
what the array meant when there was no declared default to fall back to.

### 4. One chooser, two ways in

A framework **Columns** control, the same shape as Search (ADR-0040 §3) and Refresh (ADR-0035):
`control: 'button'`, `toolbars: { 'view-toolbar': 'pinned' }`, a `menuLocation` so an unpinned copy is
still reachable through the header overflow, `visibleWhen` a model-derived context key, and dispatch
through a per-view registry so the shell never learns a grid. The header right-click **stays**.

**One chooser with two entry points, not two surfaces.** A second implementation would drift from the
first, and the toolbar control is the only way in from the all-hidden view — which is also why the
grid's "at least one column must remain visible" refusal can now be re-examined independently, though
this change leaves it standing.

**`view.columnsChoosable` is "the view is a table".** That is the whole condition: a chart or a gauge
has no column model, and every table has one — including a view that declares no columns. Unlike
`view.searchable` it needs nothing from the live schema, so it is model-derived and right from the
first paint, with no registration-time toolbar repaint (the #146 shape ADR-0040 §4 warns about).

A press before `SUBSCRIBED` has no column model to list, so it **says so** in the view's status rather
than latching the way Search does: a chooser that pops up unprompted a second later is worse than one
that explains itself, and a control that silently does nothing is a control that looks broken.

No `metadataVersion` bump for the context key, for the reason ADR-0040 §4 gives: nothing validates
context identifier *names*, and every input here already exists.

### 5. Reorder moves into the chooser, and the chooser survives it

The chooser list **is** the logical order — the order `columnOrder` persists and `moveColumn` acts on —
so a move within the list is the move, with none of the header drag's limits: it can place a hidden
column, and it needs no pin-region constraint, because pins re-derive render order from the logical one.

**A grip for the pointer, Alt+↑/Alt+↓ for the keyboard.** Not a second focus stop per row: the chooser
uses a roving tabindex, and another stop per row would double the arrow presses it takes to cross the
list. The grip is `aria-hidden`; the keyboard half is advertised on the row's own control through
`aria-keyshortcuts`, which is what a screen reader announces.

**The grid does not self-reorder** — it emits to the host, the host re-resolves the column model and
calls `setColumns`, and `setColumns` closes the chooser. Left alone, a keyboard user gets exactly one
move per open. So a chooser-initiated reorder **arms a reopen** for the synchronous window of that emit,
focused on the row that moved, so the row walks the list under repeated presses. Armed around the emit
and cleared in a `finally`: a host that does not rebuild synchronously simply leaves the chooser closed,
rather than popping it open at some later unrelated column change.

The reopened chooser must also **carry the original opener across**. It is built while the old menu is
being torn down, so it would otherwise capture `body` as its opener and the next Escape would strand
focus on the grid instead of returning it to the control that opened the chooser. It carries the
**filter text** across for the same kind of reason: the long list is the only list with a filter (§6),
so losing it on each move would make it the only list that cannot be reordered without re-typing.

### 6. A filter above eight columns, and Reset last

The filter is the point of the pattern — a long list is what a header drag cannot handle — but on a
four-column grid it costs a row and saves nothing, which ADR-0027 asks us not to render.

It is the first tab stop when present, so **navigation must still reach the list it filters**: only
single-character keys plus Backspace/Delete are swallowed, and Arrow/Home/End/Enter/Tab fall through to
the menu's own handler. (Found by mutation: making the box unconditional broke four roving-focus tests,
which is what sent me looking at what the box did to the keys it saw.)

**And a filtered-out row is not navigable.** The roving list is built before any filtering, so the
arrows would otherwise walk into rows that are not on screen — and since `focus()` on a `display: none`
element does nothing, ArrowDown out of the box would look *dead* until the user had pressed through
every excluded row, on the one list long enough to have a filter (MR review). For the same reason
**Alt+Arrow moves relative to the row the list SHOWS**, not to the logical neighbour: moving past a
hidden row looks like nothing happened, so the user presses again. With no filter active the shown
neighbour *is* the logical one, so this is one rule, not a special case.

**Reset columns is last**, because it is the destructive row and a roving focus that opened on it would
be a trap. It **removes** the overrides rather than writing the declared values into them: materialising
them would record the defaults as the user's own choice, after which a republish could never move a
column the reset had touched. And it clears the column layout and **nothing else** — a user resetting
their columns has said nothing about their sort, filter or search, and clearing those would be a second
unasked-for action under one label.

### 7. Search is NOT narrowed by the column layout

Full search (T9) matches every column the view declares `searchable`, on screen or not. The searchable
set is a property of the **view**, not of the user's layout, so hiding a column does not silently narrow
a search and showing one does not silently widen it.

A row can therefore match on a column the user cannot see. That is a real cost, and the alternative is
worse: intersecting the two would make the same query return different rows for two users of the same
view, with nothing on screen to explain the difference — and it already happens for a column that is
merely scrolled out of the viewport. **Documented, and nothing changes.**

## Consequences

- **A third pinned framework action** joins every view toolbar's default pin list, which `pin-resolve`
  and the shared `metadata/vectors/pins/pins.json` both assert. That fixture carries separate `client`
  and `server` expectations, so only the `client` block moved and the Java `PinsVectorTest` is
  unaffected.
- **The chooser now appears on every table view's toolbar**, including narrow ones where a user may
  never want it — mitigated by it being a *pin*, which the user can remove (ADR-0023).
- **Rows gain a grip glyph** where reorder is wired, so a chooser row's `textContent` is no longer just
  the checkbox and title. The grip is `aria-hidden`, so no accessible name changes.
- **`hidden` as a declared default makes `GridViewState.hidden` a map**, and the legacy array keeps
  parsing. A workspace written by this version and read by an older client degrades to "no columns
  hidden" rather than crashing, because the old reader drops non-string entries.
- **T11's claim that the chooser lives in the panel settings menu is corrected**, not implemented.

## Alternatives considered

- **A chooser over the whole table schema.** The generalisation §1 rejects: it makes the user an author
  of a view the real author never published, with no title, format or group for what they add.
- **Put the chooser in the panel settings gear.** Where T11 said it was. The gear renders setting
  declarations filtered by what the panel consumes (ADR-0028); a column layout is per-view state and
  would have to be smuggled in as a pseudo-setting, and a panel with two table views has two layouts
  and one gear.
- **A dedicated "Columns" drawer or dialog** (the Excel/Tableau field-list pattern). More room for a
  long list, and it is a second surface to keep in step with the context menu for no gain at the sizes
  a panel actually has.
- **Keep reorder in the header only.** Leaves a declared-`hidden` column with no way to be positioned,
  which §2 would otherwise make a common state.
- **Intersect search with the visible columns.** §7: the same query would return different rows for two
  users of one view, with nothing on screen to say why.
