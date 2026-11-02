# Tables (Grid)

**Phase:** MVP

## Summary

The grid is the framework's flagship view: a virtualized, real-time table over a server-side
View (filter, sort, viewport window) of any Table. It renders only the viewport plus overscan,
applies conflated `DELTA` batches imperatively outside React, and supports the full editing,
grouping, and hierarchy feature set declared in the Application Definition. Architecture:
[../system/05-frontend-architecture.md](../system/05-frontend-architecture.md) (rendering
strategy), protocol: [../system/08-protocol.md](../system/08-protocol.md).

## User stories

- As a trader, I watch a 3,000-row watchlist and see price changes flash within the freshness SLO
  without my scrolling or typing ever stuttering.
- As a user, I sort, filter, and search the full table (not just loaded rows) and the server
  returns the correct window.
- As a user, I rearrange, resize, hide, and pin columns and find them the same way tomorrow.
- As a trader, I edit a limit price in the blotter; the edit becomes a command and a server reject
  puts the cell back with an inline error.
- As a user, I expand an order to see its executions as child rows.

## Functional behavior

### Real-time updates

- T1. The grid subscribes via `SUBSCRIBE` with a viewport `{first, last, overscan}` and applies
  `SNAPSHOT` then `DELTA` frames; only viewport + overscan rows are held in the PanelStore.
- T2. Cell DOM is updated imperatively from PanelStore deltas (renderers registered per
  `(rowKey, columnId)`), batched on the per-window rAF scheduler; updates never pass through
  React reconciliation.
- T3. Cells whose column declares `flashOnChange` toggle a flash CSS class on value change;
  flash duration is a settable value (default 400 ms, `flashDurationMs` setting). Up/down
  direction styling uses the theme tokens `--sc-up`/`--sc-down` for numeric columns.
- T4. Update cadence is the view's `updateCadenceMs` (default 100 ms = 10 Hz), sent as
  `cadence_ms` on `SUBSCRIBE`; the server conflates to it. The grid renders whatever cadence
  arrives and never queues more than one pending frame per panel (latest-value-wins per key).
- T5. `DELTA.moves` (sort-key changes) relocate pooled row elements without re-creating DOM;
  row add/remove reuses pooled rows.
- T6. Scrolling sends `VIEWPORT {first, last}` (debounced to one in-flight update); until the new
  window's rows arrive, placeholder rows render so scroll position never jumps.
- T6b. **Visibility gating.** When a grid panel is kept mounted while hidden (a linked table is kept
  mounted off-screen so panel-linking membership survives a tab switch), the grid **skips its DOM
  render** and throttles its store to 1 Hz keep-alive until it is shown again, catching up in one render
  on re-show — mirroring the chart wrapper's paint gating (charts.md; issue #55). A grid with no
  visibility signal always renders.

### Sorting, filtering, searching

- T7. Clicking a column header cycles sort asc → desc → none; shift-click appends a secondary
  sort. Sort is server-side: the grid sends `SUBSCRIBE_UPDATE {sort[]}`; row order comes entirely
  from server-assigned indices (the client performs no sorting).
- T8. User filters (enabled by view config `userFilter`) are built per column (text contains,
  numeric/timestamp ranges, enum sets), compiled to a filter expression, and applied server-side
  via `SUBSCRIBE_UPDATE {filter}`. `SUBSCRIBE_REJECT {INVALID_FILTER}` shows an inline filter
  error and reverts to the previous filter.
- T9. Full search (view config `search`) is a server-side filter across searchable columns
  (debounced ≥ 250 ms), and it is the ONLY search: the client-only "find in loaded rows" mode was
  removed (#223) because searching the loaded window is of little use against windowed data. Its box is
  **collapsed by default** and opened by the framework's **Search** control — a button pinned to the
  view toolbar wherever the view can answer a search — or by **Cmd/Ctrl+F** with the focus inside the
  view. Escape (or the close button) hides it and clears the query, which also clears the server
  filter. A column opts in with `searchable`, which must name a **text** column (`string`/`enum`),
  refused at publish from metadataVersion 1.19 — `contains` cannot match anything else. Search matches
  every column the view declares `searchable`, **whether or not that column is currently on screen**:
  the set is a property of the view, not of the user's column layout, so hiding a column does not
  silently narrow a search and showing one does not silently widen it (#230). A row can therefore
  match on a column the user cannot see — which is the same thing that already happens for a column
  scrolled out of the viewport.
- T10. Active sort/filter/search are reflected in header affordances and a removable filter chip
  row, and are persisted in panel view state.

### Column layout

- T11. Users can show/hide, reorder, resize (edge drag, double-click autosize), and pin columns left
  or right. Show/hide, reorder and pin live in **one column chooser** with two ways in: the framework's
  **Columns** control, a button pinned to the view toolbar of every table view, and a right-click on a
  column header. One chooser rather than two surfaces, because a second implementation would drift
  from the first — and the toolbar control is the only way in from a view whose columns are all hidden,
  where there is no header cell left to right-click (#230). The chooser lists **every declared column**
  in the view's logical order, hidden ones included, with a filter box once the list is long enough to
  need one. Reorder is a grip drag within that list (or **Alt+↑ / Alt+↓** on the focused row) as well
  as a header drag; the chooser list is the logical order, so it can place a hidden column, which a
  header drag cannot. Columns the view does not declare are **not** offered: the view's column set is
  curated metadata, not a default the user overrides (ADR-0042).
- T12. Column layout (visibility, order, widths, pinning) persists in per-panel view state within
  the Workspace; **Reset columns** (last row of the chooser) restores the view's metadata-declared
  layout. It *removes* the overrides rather than writing the declared values into them — materialising
  them would record the defaults as the user's own choice, after which a republish could never move a
  column the reset had touched. It clears the column layout and **nothing else**: a user resetting
  their columns has said nothing about their sort, filter or search, and clearing those would be a
  second unasked-for action under one label.
- T13. Column groups render as a two-row header per the view's `columnGroups` config; moving a
  grouped column is constrained within its group; groups can be collapsed to a representative
  column where declared.

### Editing

- T14. Columns listed in view config `editable` open an inline editor on double-click, Enter, or
  typing while focused. Editor type derives from the column type (string, enum select, numeric,
  decimal, timestamp picker) per the forms field catalog
  ([forms.md](forms.md)).
- T15. Client-side validation (type, bounds, required — mirrored from the bound command's param
  schema) runs before submit; invalid input keeps the editor open with an inline message.
- T16. Committing an edit sends the view-configured `COMMAND` with mapped params; the cell enters
  a *pending* visual state. `COMMAND_RESULT` clears pending (the authoritative value arrives via
  the normal data stream — the client does not locally fabricate the new value beyond the pending
  hint). `COMMAND_REJECT` reverts the cell, shows the reject message inline at the cell, and logs
  to the notification panel. `COMMAND_TIMEOUT` marks outcome unknown with explicit guidance text.
- T17. Escape cancels an open editor; Tab/Shift-Tab commits and moves to the next/previous
  editable cell.

### Hierarchy

- T18. Views with a `hierarchy` config render a server-flattened tree: each row carries depth and
  expandability; the expander column indents per depth. The client holds no tree structure. A
  hierarchy view takes no scope: publish refuses one with view params or over a table that declares
  params from metadataVersion 1.27 (doc 07 §View parameters, #324), and from 1.28 one whose
  `parentKey` names no column of its source table (#325).
- T19. Expand/collapse toggles send `SUBSCRIBE_UPDATE {hierarchyExpand[]}`; the server re-emits
  affected viewport indices. Expand state persists in panel view state. Expand-all/collapse-all
  are available from the context menu (server may cap expansion by row limit with a notice).

### Selection, context menu, status, keyboard

- T20. Selection model: single row, multi-row (Ctrl/Cmd-click, Shift-click range), and cell focus.
  Selection survives `DELTA` reordering by tracking row keys, not indices.
- T21. Right-click opens a context menu: copy cell/row(s), column chooser, sort/filter shortcuts,
  expand/collapse (tree views), plus view-declared command items (each gated by the user's roles).
- T22. The panel status strip shows live / stale (with age) / gap-recovering / error, driven by
  `TABLE_STATUS`, connection state, and `RESUMED {GAP}`; stale state also dims data with an
  overlay per L9 semantics.

  **Where this actually stands (#184 slice 4c).** Gap-recovering has always been driven from the
  client's own store status. `TABLE_STATUS` was not: the server had never sent one (slice 4b) and no
  view had ever consumed one — both halves missing, for the whole life of the protocol, under a
  sentence that read as though it were built. What exists now is a badge in the VIEW's toolbar
  (a panel can hold two views on two tables, so a panel-level badge is a claim about whichever one
  the shell happened to ask; a one-view panel folds its toolbar into the header) showing source
  health, plus this subscription's own data state from `SUB_STATE` — `incomplete`, meaning the rows
  are a truncated prefix. Still NOT built: the stale AGE, and the dimming overlay. A `refreshing`
  indicator was built and removed: on a table with a cadence it appears and disappears every tick,
  and a badge coming and going in the toolbar reflows the grid under the pointer.
- T23. Keyboard navigation: arrow keys move cell focus, PageUp/Down move a viewport, Home/End go
  to first/last row, Ctrl+C copies selection, Enter opens an editor or activates the row's
  default action. Focus is always visible (Q5).
- T24. Row count and filtered-count display in the status strip from `total_rows`.

## Non-functional notes

- L1/L2 (freshness), L3 (input p95 < 50 ms while streaming — guaranteed by the imperative data
  plane, T2), L6 (10–30 visual updates/sec cadence, degrading per D2), L9 (stale signaling within
  500 ms, T22), C2/C3 (viewport-bounded memory per R1/R2), Q5 (keyboard navigation; grid
  screen-reader support best-effort).

## Metadata/config surface

Per [../system/07-metadata-schema.md](../system/07-metadata-schema.md), a `type: "table"`
view controls: `columns[]` (ref, `format` — an ICU decimal pattern such as `"0.0'%'"` or the object
form `{ pattern, roundingMode, currency }`, ADR-0034; a column renders by its declared TYPE until one
is declared — `flashOnChange`, pinned, width), `columnGroups`,
`defaultSort`, `userFilter`, `search`, `editable[]` (with command binding + param mapping),
`hierarchy {parentKey}`, `updateCadenceMs`, context-menu command items, and contributed
`settings` (e.g. `flashDurationMs`). Column types and roles come from the referenced Table.

## Out of scope

- Client-side sorting/filtering of the full dataset (server-side by design).
- CSV export and printing (Phase 2), pivoting, row grouping with client aggregation.
- Full screen-reader grid semantics as an MVP gate (Q5 best-effort).
