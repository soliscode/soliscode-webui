# ADR-0040: a Search action replaces the loaded-rows find

**Status**: Accepted
**Amends**: [ADR-0028](adr-0028-panel-settings-menu.md) — removes `grid.quickSearch`, the worked
example of a view-consumed panel setting. ADR-0028's decision and its applicability rule stand.
**Issue**: [#223](https://gitlab.com/soliscode/soliscode-webui/-/issues/223)

## Context

Every table panel carried a fixed-height **"find in loaded rows"** bar: a client-only find that
highlighted and stepped between matches within the currently loaded viewport rows, with no server
round trip. Against windowed data that is of little use — the rows a user is looking for are usually
the ones not loaded — and it cost 27px of every table panel to offer.

**The server-side search it was labelled to be distinguished from already existed and worked.**
`table-view` resolves the searchable text columns and ORs a `contains` clause over them into the wire
filter sent by `SUBSCRIBE_UPDATE`, so the server filters the whole table. What it lacked was an
affordance: `Grid.buildSearchRow()` rendered it always-visible above the header, so a searchable table
paid for a permanent row that nothing pointed at, and the only find with a *button* was the lesser one.

Three things shared the word "search", and only one was wrong:

| | what it is | fate |
|---|---|---|
| `quickSearch` (`grid.quickSearch`, default ON) | client-only loaded-rows find, owned Cmd/Ctrl+F | **removed** |
| `searchable` + `onSearchChange` | the server-side full-text box | **kept**, made action-driven |
| LOCATE (#53) | server-side type-ahead jump when a prefix matches no loaded row | untouched |

## Decision

### 1. The loaded-rows find goes, with its setting

The grid option, the toolbar, the match/highlight/navigation state, the Cmd/Ctrl+F chord,
`setQuickSearch`, the `grid.quickSearch` setting and its coercer, and its e2e spec. `grid.` is not a
reserved setting prefix, so a document may still declare that id — removing the framework feature does
not invalidate any document.

### 2. The search box is collapsed by default

`hidden`/`display:none`, not `visibility`: reclaiming the height is the point. Opening and closing
therefore change the body height and re-emit the viewport, exactly as adding or removing a row did.

**Closing CLEARS the query and emits the cleared search.** Leaving the server filtered while the only
control for it is hidden is the "filtering with nothing to clear it" trap the removed bar's own toggle
also had to avoid.

**Escape closes it through the claim stack.** `claimEscape()` pops and *runs* the innermost layer and
returns whether it handled the key, so the grid acts only on `!claimEscape()` and anything opened
inside the box wins.

**A non-empty query must have a visible box, and that invariant gets ONE home.** `table-view`'s restore
block already carried the rule "restore only the part whose control is actually rendered" — written so
a persisted column filter could not apply invisibly where no filter row exists. The collapse stopped
that rule holding by itself: the box exists but is hidden, so a query applied to it filters the server
with nothing on screen to clear it.

There are **two** writers that can do that, and neither is a user gesture:

- the **persisted restore** at mount (T10);
- the **reject rollback**, where `pendingRevertSearch` re-applies a query the box no longer shows —
  open the box, type something the server refuses, press Escape before the reject lands, and the
  rollback filters the server behind a hidden, empty-looking box.

The first was found by the e2e suite and the second by the MR review *after* the first was patched in
place, which is the argument for `setSearchQuery()`: both writers go through it, it reveals for a
non-empty query, and there is one statement of the rule rather than two sites that must agree.
`revealSearch()` is separate from `openSearch()` because neither writer may move the caret — least of
all for a `keepMounted` panel mounting off-screen behind another tab. The user's own `onSearchChange`
deliberately does **not** route through it: that query came *from* the visible box, and writing it back
would fight the typing that produced it.

### 3. A framework Search action, pinned to the view toolbar

`searchAction()` mirrors `refreshAction()`: global registration, `control: 'button'`,
`toolbars: { 'view-toolbar': 'pinned' }`, a `menuLocation` (from 1.9 a header renders its overflow
through `buildMenu`, which omits an action declaring no menu path — an unpinned control without one is
unreachable), and dispatch through a per-view registry so the shell never learns a subscription id.

No `enabledWhen` twin to refresh's `!view.refreshing`: opening a box is local and idempotent, so there
is no in-flight state a second press could collide with.

It is not in `BUILTIN_ACTION_DEFAULTS` or the Java `SUPPORTED_BUILTINS`, so an author cannot target
`builtin: "search"` — like `refresh`, this is framework-synthesized and the metadata contract is
untouched.

### 4. `view.searchable` is model-derived, from the DECLARED column type

One derived boolean with one definition: the view declares `search`, is not hierarchical, and has at
least one `searchable` column whose declared type is text. False means the control is **absent** rather
than rendered-and-inert, the rule `view.refreshable` and #119's guard both follow.

**The declared type, not the runtime schema type**, and that is the whole reason this works. Reading
the schema would mean waiting for `SUBSCRIBED` and repainting the toolbar afterwards, with a window in
which the button exists in state and not on screen — #146's shape, which the design gate flagged as the
risk of exactly that approach. Reading the declaration is exact as of §5, so the control is right from
the first paint and the registry is needed only for dispatch.

Text is `string`/`enum`, which is the pair the runtime filter-kind map calls text (STRING=1, ENUM=7).
**Both sides read the declared vocabulary deliberately**: a rule enforced in two places with two
vocabularies is a rule that will drift.

**The blind spot, stated rather than left to be found: a VIRTUAL table declares no `columns` at all**,
so for one of those the guard can see the `searchable` flag and nothing else — and §5 deliberately does
not refuse the flag there either, because the output schema belongs to pipeline reconcile. So a virtual
table that marks a non-text output column `searchable` gets the control offered while `table-view`
builds no box, which is the one direction in which "absent, not inert" does not hold.

Closing it by reading the derived schema is the repaint this section rejects; closing it by refusing
every virtual table costs the searches that work. So the control is offered, and **the press says why
it cannot run** — set from `table-view`, where the SUBSCRIBED schema has finally made it knowable. An
inert control that explains itself is recoverable by its author; a silent one is the button that lies
about what it can do.

No `metadataVersion` bump for the context key. Nothing validates context identifier *names* — publish
parse-checks guards and the parser is explicitly context-free, so an older server would not refuse
`view.searchable` — and the precedent is explicit: `view.refreshable` needed 1.16 only because it
required the table's `mode`, a new metadata field. Every input here already exists and is already read.

### 5. `searchable` must name a text column (metadataVersion 1.19)

`contains` is a text match, so the flag never meant anything on a numeric, boolean or timestamp column:
the client dropped such a column when building the clause set and the author was told nothing. Since §3
it also decides whether the control is *offered*, so a table whose only `searchable` column is an
`int64` would advertise a search it cannot run.

**Fenced, because it makes a previously-valid document invalid.** Such a document publishes today, and
refusing it unconditionally would break it on upgrade. Below 1.19 §4's guard still declines to offer the
control, so the behaviour is identical at every version and 1.19 adds only the diagnostic.

**A virtual table is left alone.** Its output schema is derived and belongs to pipeline reconcile — the
same split a column `format` already makes — and failing closed would reject a search that works.

### 5a. A press that cannot act says so, and one that is merely early is latched

Visibility is model-derived, so the button is on screen from the first paint — which is *before* the
box exists. A press in that window is **latched** and honoured when the grid is built, rather than
dropped: a press that does nothing at all is the one thing this control must never be. The latch is
consumed once and unconditionally, so it cannot wedge.

**A latched press honoured into a view since HIDDEN reveals the box without taking the caret.** The
press was real, so dropping it loses something the user asked for; but they have since looked
elsewhere, so pulling focus across is worse, and a box waiting unfocused for their return costs
nothing. `openSearchNow` takes `focus` explicitly rather than by default so neither call site can
forget to decide — and without this the latch would steal focus where §6's chord deliberately will
not, which is the kind of inconsistency between two entry points to one box that gets found late.

Where the box turns out never to be built — §4's virtual-table blind spot — the press sets the view's
status instead. Both paths share one body, so the early press gets the same diagnosis rather than a
quieter one.

### 6. Cmd/Ctrl+F is bound on the view's container

There is no accelerator mechanism on actions, so the chord has to be bound somewhere concrete.

**Not the document**: with two table panels open, a document-level chord has no answer to "whose
search?", and scoping it to the focused view answers that by construction. **Not the grid**:
`@soliscode/components` must not reach into the shell to dispatch, and the view owns the search state
anyway.

**It tracks whether the view CAN search, never whether the button happens to be pinned** — a chord that
stops working because someone unpinned a toolbar control would be baffling. Where the view cannot
search the event is left alone, so the browser's own find still happens; swallowing it would be worse
than not binding it.

**And it is ignored while the view is HIDDEN.** A `keepMounted` panel behind another tab keeps its DOM —
dockview hides with `visibility` rather than detaching (#170) — so it can still hold the focus.
Without the guard it would consume Cmd/Ctrl+F and open a box nobody can see, suppressing the find the
user actually wanted. Falling through is also why the chord needs no latch where the button has one:
the browser's own find runs instead of nothing.

### 7. One eager glyph

`search` → Phosphor `magnifying-glass`, in the built-in subset. Framework chrome is drawn before the
shell connects, so a lazy-chunk glyph would paint the unknown placeholder until it landed (ADR-0030).
Phosphor has no `search`, so the alias renames rather than shadows and the generator's shadow guard
stays satisfied.

## Consequences

- **A behaviour change for any document already declaring `search: true`**: its box is no longer
  always-on. That is the reclaimed row, and the control is how it is reached.
- **A second pinned framework action is not inert**: it joins every view toolbar's default pin list,
  which `pin-resolve` and the shared `metadata/vectors/pins/pins.json` both assert. That fixture
  carries separate `client` and `server` expectations, so only the client block moved and the Java
  `PinsVectorTest` is unaffected.
- **Six e2e specs normalised a persisted search by filling the box**, which a collapsed box cannot
  answer. They now assert the box is **hidden** instead, which is the stronger form of the same
  normalisation: given the restore above, a hidden box *is* the statement that no search is narrowing
  the rows. One of the six (`perf.spec.ts`) is skipped by default, so it would have broken later rather
  than in this MR's run.
- **Cmd/Ctrl+F no longer overrides the browser's find on a non-searchable table** — it did before,
  for the removed bar. On a searchable one it still does, which is what the control is for.
- Stale `grid.quickSearch` values stay in per-principal storage, inert, because nothing reads them.
- ADR-0028 §5 and ADR-0029 use `grid.quickSearch` as a worked example of a settings-backed toggle.
  Those decisions stand and their examples now name a setting the framework no longer emits; the id is
  in a non-reserved namespace, so the examples remain *valid*, merely no longer live.

## Alternatives considered

- **Keep the bar and leave the server-side box always-on.** Rejected: that is the status quo, in which
  the only find with a button searches the loaded window.
- **Derive `view.searchable` from the runtime schema.** Exact, but it needs a registration-time toolbar
  repaint and leaves a window where the control is missing from a view that can search. §4's declared
  reading is exact *and* immediate once §5 exists.
- **Refuse `searchable` on a non-text column unconditionally.** Cleaner, and breaks documents that
  publish today. The fence costs no behaviour, so the strictness is worth having only where it can be
  adopted deliberately.
