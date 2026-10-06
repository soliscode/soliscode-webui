# Grid

**Package**: `@soliscode/components` (export `SolisGrid`).

## Responsibility

The framework's table panel type: a custom high-rate grid that renders server-sorted viewports
from a `PanelStore`, updating cells imperatively outside React. React (with TanStack Table's
headless model) owns structure — columns, header, grouping, editing chrome; the data plane owns
cell text, flashes, and row recycling. Implements the `table` view type from view metadata.

## Public interface

```ts
interface SolisGridProps extends PanelHostProps {        // see layout-manager.md
  store: PanelStore;
  config: TableViewConfig;                               // doc 07 view config block
}
// View-state schema (persisted in Workspace):
interface GridViewState { columnOrder: string[]; columnWidths: Record<string, number>;
  // pinned/hidden are OVERRIDE maps, not lists: a declared default needs an explicit counter-value
  // (`null` = explicitly unpinned, `false` = explicitly shown), and absent means untouched (ADR-0042).
  pinned: Record<string, 'left'|'right'|null>; hidden: Record<string, boolean>;
  sort: SortSpec[]; userFilter?: FilterSpec; expandedKeys: RowKey[]; }
// Extension points:
registerCellRenderer(type: string, r: CellRendererFactory): void;   // returns CellUpdater
registerCellEditor(type: string, e: CellEditorFactory): void;
type CellUpdater = (el: HTMLElement, row: Row, changed: ReadonlySet<string>) => void;
```

## Internal design

**TanStack Table (headless).** Column defs are built from view config (`columns`,
`columnGroups`, formats, `editable`). The table instance runs with `manualSorting`,
`manualFiltering`, `manualPagination` — sort/filter are *server* concerns: header interactions
mutate `GridViewState` and emit `SUBSCRIBE_UPDATE`; TanStack supplies only the column model
(order, sizing, visibility, pinning, header groups) and header rendering state. No row models
are materialized in TanStack — rows never enter React.

**TanStack Virtual.** The row virtualizer runs over `store.totalRows` with fixed row height from
the density token (`--sc-row-height`). Scroll → virtualizer range → `store` viewport request →
`VIEWPORT {first,last}` (coalesced in the connection layer). Overscan matches the subscription's
`overscan` so scrolling within it renders instantly from local rows; beyond it, pooled rows show
a skeleton state until the next `SNAPSHOT`/`DELTA` fills them.

**DOM structure and row pooling.**

```
div.sc-grid (role=grid, aria-rowcount, aria-colcount)
├─ div.sc-grid-header (React: header groups, sort indicators, resize/drag handles)
└─ div.sc-grid-body (overflow scroll; height = totalRows × rowHeight)
   └─ div.sc-row × poolSize (position:absolute; translateY; role=row)
      └─ div.sc-cell × visibleColumns (role=gridcell)
```

Row elements are **pooled**: `poolSize = visibleRows + 2×overscanRows`. Scroll/add/remove/move
never creates or destroys row DOM — a row element is re-bound to a new `(viewIndex, rowKey)` by
rewriting its transform and cell contents. Cells write via `textContent` only (XSS posture,
doc 09). Pinned columns stay fixed during horizontal scroll via `position:sticky` on the pinned
cells (cumulative left/right offsets), keeping a single pooled row rather than separate strips
(M6.21 amendment, Codex-reviewed): the proven pooling/flash/changed-cell hot path is preserved
unchanged, and `role=row` stays one element. In pinned mode the grid lays columns out at fixed
widths (content-width rows) so the body scrolls horizontally and the header `scrollLeft` mirrors it;
columns render left-pinned → centre → right-pinned (the column model's render order), while the
persisted column order and the chooser/reorder operate on the logical order.

**Imperative cell updater registry.** On row bind, each cell registers its `CellUpdater` in a
registry keyed by `(rowKey, columnId)` (a `Map<RowKey, Map<columnId, CellUpdater>>`), and
deregisters on re-bind. The grid's `ViewportBinding.onCells(key, changedFields)` callback looks
up only the changed cells and invokes their updaters — per-delta cost is proportional to changed
cells, independent of grid size.

**Change flash.** Updaters that detect a value change (and `flashOnChange` in config) push the
cell element into a per-frame flash batch; after DOM writes, the batch applies `.sc-flash-up` /
`.sc-flash-down` classes in one pass, and a single shared timer (per grid, `flashDurationMs`
setting) removes expired classes in batches — no per-cell timers, no style thrash.

**Column features.** Resize (header drag, double-click autofit), reorder (header drag with drop
indicator, or the chooser list), pin left/right, header groups from `columnGroups`, show/hide via the
chooser. All mutate `GridViewState` (persisted via the workspace) and re-render the header through
React; body cells re-bind on the next frame. **Pin/unpin** is a per-column toggle in the column
chooser: each row carries left/right pin buttons (the active side pressed); clicking the active side
unpins, the other side switches it. It writes a `GridViewState.pinned` override (`'left'`/`'right'`, or
`null` to explicitly unpin a metadata-pinned column) and resolveColumnModel re-derives the left →
centre → right render order — a client-only layout op.

**The column chooser** (ADR-0042) lists **every declared column** in logical order, hidden ones
included: a `role=menu` of `menuitemcheckbox` rows with pin toggles, a filter box above
`SEARCHABLE_COLUMN_COUNT` (8) columns, and a **Reset columns** row last where `onColumnsReset` is wired.
Two entry points, one implementation: `openColumnChooser(x?, y?)` — called with no anchor by the
framework's **Columns** control, which dispatches through the view (the action layer carries an
invocation context, not a DOM event, so there is nothing to measure) and then opens at the grid's own
top-left, where the Shift+F10 path also opens — and the header right-click, which opens at the pointer.

**Reorder from the chooser** is a grip drag within the list, or Alt+↑/Alt+↓ on the focused row — which
moves it past the next row the list SHOWS (the filter hides rows, and moving past a hidden one looks
like a no-op; with no filter active that is the logical neighbour anyway), and the roving focus skips
hidden rows for the same reason
(advertised through `aria-keyshortcuts`; the grip is `aria-hidden`, and is deliberately not a second
focus stop per row). The list is the LOGICAL order, so it can place a hidden column and needs no
pin-region constraint — unlike the header drag, which is render-ordered and refuses a cross-region
drop. **The grid never self-reorders**: it emits `onColumnReorder` and the host re-resolves and calls
`setColumns`, which closes the chooser — so a chooser-initiated reorder arms a reopen for the
synchronous window of that emit, refocused on the row that moved — carrying the original opener across
(or the next Escape would strand focus on the grid) and the filter text with it (or the long list, the
only one with a filter, would be the only one that cannot be reordered without re-typing). Armed around the emit and cleared in a
`finally`: a host that does not rebuild synchronously leaves the chooser closed rather than having it
reappear at some later column change.

**Editing flow.** Double-click/Enter on an `editable` column opens the registered cell editor
(anchored overlay). Commit: client-side validation from the bound command's param schema
(mirroring server rules, see [forms-engine](forms-engine.md)) → `CommandTracker.submit()` → cell
enters `.sc-pending` (old value shown struck-through or spinner per config). `result` clears
pending (the authoritative value arrives as a DELTA); `reject`/`timeout` restores the value,
applies `.sc-rejected`, and shows the message inline (tooltip + status strip) and in the
notification panel — never toast-only (doc 05 error handling).

**Hierarchical rows.** Server-flattened tree (`hierarchy.parentKey` in config): rows carry
`depth` and `expanded` fields; the depth cell indents and renders a caret. Toggle →
`SUBSCRIBE_UPDATE {hierarchyExpand}` — the server re-flattens; the grid treats the result as
ordinary index-addressed deltas. `expandedKeys` persists in view state.

**Selection and keyboard.** Single/range/multi row selection (click, Shift-click range, Ctrl/Cmd-click
toggle); selection is keyed by `rowKey`, surviving moves. One focused ("active") cell uses **virtual
focus** — the root is the single tab stop and `aria-activedescendant` points at the active cell (true
roving tabindex is impractical when cells recycle): arrows/PageUp/PageDown/Home/End navigate (scrolling
the virtualizer; navigating to an unloaded row scrolls toward it and resolves the key once that window
loads), Enter edits-or-activates, Space/Ctrl-Cmd+Space/Shift+Space select, Ctrl/Cmd+C copies the
selection as TSV (header + selected rows, via the `copy` event so native copy inside inputs is intact).
**Type-ahead**: a printable keystroke accumulates a prefix (reset after an idle gap) and jumps focus to
the first *loaded* row matching on the sort column (the first column when unsorted); repeating a
character cycles matches — a viewport-scoped jump (issue #53). **Drag-select**: a
plain press begins a drag that extends the selection range over the dragged-over rows, live, within the
loaded window.
Focus + selection are derived presentation (a composing pseudo-element ring + a row overlay, cleared on
rebind/recycle, reconciled each render), preserved across re-binds by `rowKey`, not element identity;
the root carries `aria-rowcount`/`aria-colcount`/`aria-multiselectable` with per-row `aria-rowindex` and
per-cell `aria-colindex`. The **column chooser is fully keyboard-operable** (Q5): Shift+F10 / the
ContextMenu key opens it from the focused grid; it is a `role=menu` of `menuitemcheckbox` items with a
roving tabindex, arrow/Home/End navigation, Enter/Space to toggle a visibility/pin item, Alt+↑/Alt+↓ to
move the focused column, and Escape/Tab to close and return focus to **whatever opened it** — the grid
for Shift+F10, the toolbar control where that opened it (issue #53, ADR-0042). Where the filter box is
present it is the first tab stop, and only single-character keys (plus Backspace/Delete) are swallowed
there, so arrows still reach the list it filters. **Clipboard** covers the whole selection the client
has *observed*: each selected row is snapshotted by value when loaded, so Ctrl/Cmd+C still copies a
selected row after it scrolls out of the loaded window (the loaded row is preferred for freshness; a
selected key never observed here — e.g. an off-window link selection — is simply absent). **Range
selection is still viewport-scoped** (needs a server bounded key-range query, tracked in #53 slice 2): a
Shift range or drag whose anchor scrolled out resets to a single.

**Type-ahead reaches the full table (#53).** A printable key scans the loaded window for the first row
whose primary-sort-column value starts with the accumulated prefix (repeating a single char cycles; a new
char extends + re-searches from the top). The match is **case-sensitive on the raw value** — it must
agree with the server, whose order tree is keyed by the raw sort string. When no loaded row matches, the
grid falls back to a **LOCATE** query (`SubscriptionChannel.locate` → doc 08): the server binary-searches
the full sorted order and returns the first match's absolute index, which the grid scrolls into view and
focuses via the same pending-focus path as keyboard `End`. The fallback is gated on the server's WELCOME
`locate` capability (a pre-1.12 server, a non-string / non-primary-sort column, or a tree view answers
`found=false`, leaving the loaded-window scan as the only behaviour). A reply is applied only while the
same prefix is still active, so a stale reply (the reset timer fired, or a newer keystroke superseded it)
never yanks focus.

**Full search (server-side, tables.md T9).** One input above the header, **collapsed by default**
(`hidden`, so it costs no height) and opened by `openSearch()` — which the framework's Search control
and the view's Cmd/Ctrl+F binding both call. `canSearch()` reports whether a box exists at all, so a
host can leave the chord alone and let the browser's own find happen on a view that cannot search.
`closeSearch()` hides it, clears the query and emits the cleared search: leaving the server filtered
with the only control for it hidden is worse than not offering the control. `revealSearch()` shows it
**without taking focus**, for the one caller that is not a user gesture — the view restoring a
persisted search at mount, where the filter is already live but the caret must stay where it was. Opening and closing change
the body height, so both re-emit the viewport. Escape closes it **through the escape claim stack** —
`claimEscape()` pops and runs the innermost layer and returns whether it handled the key, so the grid
acts only on `!claimEscape()` and anything opened inside the box wins.

**Accessibility (Q5).** `role=grid` with `aria-rowcount`/`aria-rowindex` reflecting virtual
positions; full keyboard operability of grid, header menus, and editors is MVP; WCAG 2.1 AA
contrast comes from theme tokens. Full screen-reader support for streaming cells is best-effort
(per Q5, not MVP-gating): `aria-live` is **off** for the body (update rates make it useless);
a focused-cell live region announces the focused cell's value on change as the pragmatic middle.

**Inline row affordances, and how focus works (ADR-0029 §2 amendment, #148 slice 1b-1a).** Row actions
render as real controls in a framework-owned synthetic column. Focus is the hard part, because the grid
is a **single tab stop** driving *virtual* focus — the root holds DOM focus and points
`aria-activedescendant` at the active cell — and real buttons inside virtualised, recycled rows conflict
with that directly.

The mechanism follows the WAI-ARIA grid pattern, which specifies exactly this case: *"Only one of the
focusable elements contained by the grid is included in the page tab sequence"*, and, for a cell holding
widgets, **Enter** *"disables grid navigation and … places focus on the first widget"*, with
*"Right Arrow or Down Arrow … moves focus to the next widget inside the cell"*. Two modes, and the grid
already implements this shape once — for the inline editor.

**Grid navigation (default).** The action column is an ordinary column for navigation: Arrow keys reach
it like any other, `aria-activedescendant` points at the *cell*, and the affordances are **not** in the
tab sequence (`tabIndex = -1`). A viewport of 50 rows therefore adds zero tab stops, which is the whole
reason the grid is a single tab stop to begin with.

**Cell interaction, entered explicitly.** On the action cell, **Enter** disables grid navigation and
moves DOM focus to the first affordance. This needs an explicit branch *ahead of* the existing Enter
handling, which opens the editor on an editable cell and otherwise fires `onRowActivate` — the synthetic
column is not editable, so without the branch Enter would activate the row instead. Inside the cell:
Arrow keys move between affordances by roving tabindex — the same mechanism the header column menu
already uses — Enter/Space activates, **Escape** exits back to grid navigation (`returnFocusToRoot`,
active cell preserved), and **Tab** exits the mode *without* preventing default, so focus leaves the
grid naturally and the single-tab-stop contract holds.

**Restoring the root's tab stop is a timing problem, not an assignment.** Restoring `tabIndex = 0`
synchronously in the Tab keydown puts the root back in the sequence *before the browser performs the
move*, so **Shift+Tab lands on the root** — recreating the exact trap `tabIndex = -1` was added to
avoid. So the two exit kinds restore differently:

- **Escape and every forced exit** restore immediately and focus the root; that is the point of them.
- **Tab / Shift+Tab** must let the browser's default move happen while the root is still untabbable.
  Restoration therefore hangs off **`focusout`**, and its predicate is *leaving the **action cell***,
  not leaving the grid: Shift+Tab from an affordance lands in the filter or search
  controls, which are **inside** the grid root — "outside the grid" would never fire and the root would
  stay untabbable. So the handler restores when `relatedTarget` is outside the active cell, and ignores
  moves *between affordances of that same cell*, which are the roving mechanism doing its job.
  `relatedTarget === root` means a forced exit already ran and restored everything, so the handler is a
  no-op there rather than a second exit.

  **Order matters within a synchronous exit**: clear the mode and restore the root's `tabIndex` and
  `aria-activedescendant` *before* calling `root.focus()`. Reversed, the `focusout` that `root.focus()`
  itself provokes re-enters an exit that has not finished.

**The root's focus attributes change with the mode.** Mixing virtual and real focus is the way this
design fails quietly, so while DOM focus is inside a cell the root **clears `aria-activedescendant`**
(it is no longer describing where focus is) and takes **`tabIndex = -1`**. The second is not cosmetic:
with both the root and the active affordance at `tabIndex = 0`, Shift+Tab lands back on the root instead
of leaving the grid backwards. Both are restored on every exit.

**Disabled affordances are the case that breaks roving.** `presentAction` renders an unavailable control
rather than hiding it — a guard that fails, a toggle over a mixed selection, a toggle mid-flight — and a
disabled native button **cannot take focus**. So the contract carries *focusability*, roving skips
controls that cannot hold focus, and a remembered action id that is present but **no longer focusable
exits the mode** rather than focusing a neighbour: arming a different action than the one the user left
is the same defect as restoring by position.

**Unavailable therefore divides in two, and the split is about focus** (ADR-0029 §2). A guard-disabled or
indeterminate control is a natively disabled button: it cannot be focused, it reports `enabled: false`,
and roving passes it by. A toggle **mid-flight** is only `aria-disabled` — it stays focusable and reports
`enabled: true`. The native attribute would be actively wrong there, because disabling the *focused*
element blurs it: the browser moves focus to the body, `focusout` fires with a null `relatedTarget`, and
this grid reads that as "focus left the action cell" and exits the mode. A keyboard user who pressed
Enter on an inline toggle would be thrown out of the grid by their own click, at the moment the control
became busy. Unavailable-but-focusable is what `aria-disabled` is for; the cost is that the control still
emits click and Enter/Space, so **refusal lives in the affordance primitive**, not only in its callers.

jsdom does not blur on disable, so none of this is visible to a unit test — the contract is pinned by
asserting the attributes, on both renderers, at the primitive's own altitude.

**The grid drives the affordances, so the handle has to expose them.** `RowActionCellHandle` therefore
returns its controls in visual order with their id and enablement, and the grid — not the caller — owns
their `tabIndex`:
it normalises them to `-1` after every `create`/`update`, roves the active one to `0`, and focuses by
action id. Leaving tabbability to the caller would put every affordance of every visible row back in the tab
sequence the moment a caller forgot, which is precisely the failure this design exists to prevent.

Two properties fall out rather than needing machinery:

- **Nav keys cannot double-fire.** `handleNavKey` is already gated on `event.target === root`; once DOM
  focus is on an affordance the root is no longer the target, so grid navigation stops on its own.
- **The mode is tracked by `(rowKey, action id)`, never by element or position.** Like `focusCell`, it
  therefore survives re-sort and rebind, and a recycled cell cannot inherit it.

**Every path that unbinds a row must exit the mode**, because DOM focus genuinely lives inside a row
here: a row that goes away while its affordance is focused strands focus on an element about to be
re-bound to a *different* row, or on nothing at all. The editor has this exact problem and solves it in
`render()` — *"the edited row scrolled out of the window — cancel, don't commit"* — so the mode exits
the same way, at the same point. Recycling is not the only such path, and the others are easy to miss:

- **`setColumns`** discards every bound and pooled row to rebuild the body — exit first, then release
  and dispose the discarded handles (a gap that had already merged before this design was gated);
- **`Cmd/Ctrl+F`** is deliberately *not* gated on `event.target === root`, so it fires from inside the
  cell; `openQuickSearch` exits the mode before focusing its input;
- **visibility going false** on a `keepMounted` panel leaves focus inside hidden content, so it exits
  too;
- **any store-driven row disappearance**, which is the general case and reaches `render()`'s removal
  loop by many routes — a filter or sort change, an ancestor collapsing, a resnapshot or repoint, a
  delete delta. Naming only "scroll recycling" would invite an implementation that special-cases the
  one route it was written against;
- **`destroy()`** — a panel unmount or a terminal STALE reload — where the mode must exit before the
  DOM it points into is gone.

If the same row re-binds while the mode is active, focus is restored to the same affordance **by its
action id, not by index**. Index is display order and nothing more: an action that becomes hidden by a
guard, or one inserted ahead of it, shifts every position after it, and restoring position 1 would
silently arm a *different* action for the next Enter. That is the same class of defect as the
recycled-row state this design already guards — an identity reused for something else. `controls()`
therefore returns identified controls, and if the remembered id is gone on rebind the mode **exits**
rather than clamping to a neighbour.

**Pointer.** A click activates the affordance and leaves DOM focus on it, so the keyboard continues from
where the mouse left off; the cell's `mousedown` handler stops propagation (no row selection or
drag-select) but deliberately does **not** `preventDefault`, because the focus move is wanted.

**The cost, stated.** The affordances are unreachable by Tab alone — a user must arrow to the column and
press Enter. That is the grid contract rather than a shortcut, and it is the same bargain every cell in
the grid already makes; the alternative, one tab stop per control, puts 50–150 stops between the user
and whatever follows the grid.

## Value rendering (ADR-0034)

A `GridColumn` may carry the runtime SUBSCRIBED `type` and the column's declared `format`; the grid
resolves **one formatter per column** from the two, at the two places the column set is assigned
(construction and `setColumns`) and nowhere else. Resolving a format means PARSING a pattern, so doing
it per cell would re-parse it tens of thousands of times a second in a streaming grid.

A format the client cannot honour — an unparseable pattern, a number pattern meeting a `string` or
`timestamp` column, a document from a newer minor — degrades to the **type default**, never to the raw
carrier. The formatter's lifetime is the column set's — a live metadata re-adoption, a fresh schema after
a re-subscribe, or a layout change all arrive as a new column set — so there is no cache to
invalidate. A column with no `type` renders as a string, which is what a hand-built column list (the
notification panel) gets and what every column got before formatting existed.

Every surface that turns a value into text goes through that formatter, so what a user sees, searches
and copies cannot disagree. Which half each surface uses is a decision, not an accident:

| surface | uses | why |
|---|---|---|
| cells, tree labels, screen-reader announcements, clipboard | `text` | what the user perceives, and what they expect to paste |
| type-ahead prefix | `raw` | it falls back to a server-side LOCATE over the same column, and the server matches what it stores |
| a link's field match | `raw` | comparing a cell to a context value is data, not display — a link must not stop matching the day its column gains a format |

An **opaque** formatter (`BYTES`, every cell rendering `…`) is why the removed loaded-rows find had to
skip such a column entirely: a query of `…` would have matched every row and anything else none. The
server-side search has no such problem — it matches what the server stores, not what a cell renders.

## Interactions

- [data-layer](data-layer.md): `ViewportBinding`, `CommandTracker`, status strip from `status()`.
- [connection](connection.md) (indirect): `SUBSCRIBE_UPDATE`, `VIEWPORT` from state changes.
- [settings-framework](settings-framework.md): `flashDurationMs` via the panel
  host's settings accessor (ADR-0028 §5), applied live through `setFlashDurationMs`/`setQuickSearch`.
  A flash duration change lands on the next batch — the shared clear timer captures its duration when
  it is scheduled, so a live edit never re-arms the animation it is adjusting.
- [theme-engine](theme-engine.md): row height, paddings, flash colors from CSS custom properties.
- [layout-manager](layout-manager.md): mounted via the panel host contract; view-state get/set.

## Failure modes

- `SUBSCRIBE_REJECT` / `TABLE_STATUS ERROR`: error state in the status strip with retry.
- Stale/gap: dimmed overlay + age badge from store status; rows stay rendered (L9).
- Editor commit reject: value restored, inline reason, audit via ACTION_LOG.
- Pool exhaustion (window resize bigger): pool grows monotonically to the new max; never shrinks
  mid-session (avoids churn).

## Performance notes

L3/R2: zero React reconciliation per delta; changed-cell-only writes; pooled rows; one flash
batch and one class-removal timer per grid. L6: cadence inherited from the store's scheduler
(cohort skipping under load, D2). L1/L2: render share of freshness budget measured by
`client.freshness` probe rows. Budget: 25k changed cells/s sustained on a reference machine with
< 50% of one core (R2 headroom verified in `dev-harness` benchmarks).

## Testing notes

Vitest + jsdom for the column model, registry bookkeeping, selection, and keyboard map; pooling
and flash logic unit-tested with a fake flush clock. Playwright in `dev-harness`: scroll-storm
viewport coalescing, edit→reject flow, hierarchy expand, axe-core contrast/keyboard audits (Q5).
Perf suite drives a simulator subscription at C5 rates and asserts long-frame counts (doc 13).
