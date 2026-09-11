/**
 * SolisGrid (grid v1): a virtualized, row-pooled, imperatively-updated table that renders a
 * server-sorted {@link PanelStore} viewport (grid.md). The body is plain DOM updated outside any
 * framework: only changed cells are rewritten (per-delta cost ∝ changed cells, not grid size),
 * row elements are pooled and re-bound on scroll, and numeric changes flash up/down in a single
 * batch cleared by one shared timer. Scroll emits a viewport request; header clicks emit a server
 * sort. Cells write via {@code textContent} only (XSS posture, doc 09).
 *
 * v1 is read-only (no editing/selection/tree/resize — grid v2, M6) and uses fixed row height.
 */
import type { FieldVal, PanelRow } from '@soliscode/connection';

import type { ColumnDescriptor, HeaderRow } from './column-model.js';
import type { GridFilter, GridFilterClause } from './grid-filter.js';
import { MIN_COLUMN_WIDTH } from './grid-view-state.js';
import { resolveFormatter, type ColumnFormat, type ColumnFormatter } from './value-format.js';

export interface GridColumn {
  id: string;
  title: string;
  flashOnChange?: boolean;
  /**
   * The column's runtime SUBSCRIBED type ordinal (doc 08), which decides how its values render
   * (ADR-0034). Absent ⇒ the values render as strings, which is what a hand-built column list gets
   * and what every column got before formatting existed.
   *
   * The column carries the TYPE rather than a formatter: a caller supplies data, the grid resolves
   * behaviour once per column, and there is no way for the two to disagree about when to rebuild it.
   */
  type?: number;
  /** The column's declared `format` (ADR-0034): an ICU pattern, or the object form. */
  format?: ColumnFormat;
  /** Fixed width in px; when absent the column flexes to share the remaining space equally. */
  width?: number;
  /** Cell text alignment; defaults to start (left) when absent. */
  align?: 'left' | 'right' | 'center';
  /** Pins the column to a side; any pinned column switches the grid to fixed-width sticky layout. */
  pinned?: 'left' | 'right';
  /** Whether a cell in this column can be edited (double-click opens an inline editor). */
  editable?: boolean;
  /**
   * Enables a per-column filter input (tables.md T8). `'text'` does a `contains`; `'number'` accepts a
   * comparison/range syntax (`>100`, `>=1`, `<5`, `100..200`, or a bare `100` for equals). Absent ⇒ the
   * column has no filter input. The table view derives this from the column's schema type.
   */
  filterKind?: 'text' | 'number';
}

/**
 * The minimal row feed a {@link SolisGrid} renders from: rows in display order (each row's `index`
 * positions it), the total row count, and a change subscription. {@link PanelStore} is the streaming
 * implementation; a small in-window source (e.g. the notification panel over the notification store) is
 * another — the grid does no sorting/filtering itself, so a local source applies those before `rows()`.
 */
export interface GridRowSource {
  rows(): PanelRow[];
  total(): number;
  onChange(cb: () => void): () => void;
}

/**
 * Live panel visibility (layout-manager.md `PanelVisibility`; structurally the shell's panel visibility).
 * When provided, the grid **skips its DOM render** while the panel is hidden — the store keeps applying
 * deltas, but the grid re-renders only when visible, catching up in one render on re-show (tables.md,
 * mirroring the chart's paint gating, issue #55). Omit to always render.
 */
export interface GridVisibility {
  readonly visible: boolean;
  onChange(listener: (visible: boolean) => void): () => void;
}

/**
 * The grid's current row selection (ADR-0019 Phase B). `keys` is every selected row key (loaded or not),
 * so `keys.length` is the true selection count; `rows` are the resolved snapshots for the loaded + cached
 * rows (a subset of `keys` when some selected rows have scrolled out of the loaded window).
 */
export interface GridSelectionSnapshot {
  keys: string[];
  rows: PanelRow[];
}

/**
 * The synthetic action column's id (ADR-0029 §2 amendment). NUL-prefixed so it can never collide with a
 * data column: metadata column ids follow the id grammar, which admits no control characters. The same
 * reasoning `SettingsService` uses for its value-key separator — and, unlike the accident in
 * `toggle-pending.ts`, deliberate and named.
 */
export const ROW_ACTION_COLUMN_ID = '\u0000sc-row-actions';

/**
 * Per-row affordances rendered INLINE in the grid (ADR-0029 §2 amendment, #148 slice 1b-1a).
 *
 * A framework-owned synthetic column, not an overlay and not React portals. The grid already has a
 * column model with widths and pinning, and a cell is the unit it recycles; an overlay would have to
 * track row geometry independently of the virtualizer, and portals would put React inside a per-frame
 * imperative render path this grid deliberately is not.
 *
 * The grid owns the column so a caller re-resolving its columns cannot drop it, and the column chooser
 * (built from `columnMenu`) cannot see it: it is chrome, not data — never hideable, reorderable or
 * resizable.
 */
export interface RowActionColumn {
  /** Fixed column width in px, derived by the caller from how many affordances it renders. */
  width: number;
  /** Which edge to pin to. Defaults to `right`. */
  pinned?: 'left' | 'right';
  /**
   * Build the cell's persistent controls, ONCE per pooled cell. The returned handle is then updated in
   * place — the cell is never rewritten from `textContent`, because the value path does exactly that on
   * every bind and would erase anything appended here.
   */
  create(cell: HTMLElement): RowActionCellHandle;
  /**
   * Release anything the caller keeps for the LIFETIME OF THE GRID, once, at teardown.
   *
   * Deliberately not folded into {@link RowActionCellHandle.dispose}: a cell is disposed on ordinary
   * pooling churn as well as teardown, and the two are indistinguishable from inside a cell. State that
   * belongs to the view — a data-backed toggle's in-flight set, keyed by row and outliving any one
   * pooled cell — has to be released from here or it is never released at all.
   */
  dispose?(): void;
}

/** One focusable affordance in an action cell, tagged with the action it invokes. */
export interface RowAffordance {
  /** The action's id — stable across rebinds, unlike the control's position. */
  id: string;
  el: HTMLElement;
  /**
   * Whether the control can take focus — **not** whether activating it will do anything.
   *
   * `presentAction` renders unavailable affordances rather than hiding them, and they divide in two.
   * A guard-disabled or indeterminate one is a natively disabled button, which cannot hold focus: it
   * is `false` here, roving skips it, and a remembered id that is present but no longer focusable
   * exits cell-interaction mode rather than arming a neighbour. A toggle **mid-flight** is only
   * ARIA-disabled and stays focusable, so it is `true` — a pending control that reported `false`
   * would make the grid rove away from the very control the user just activated (ADR-0029 §2).
   */
  enabled: boolean;
}

/** One pooled action cell's lifecycle. See {@link RowActionColumn.create}. */
export interface RowActionCellHandle {
  /**
   * The cell's focusable affordances, in visual order, each with the **stable id of the action it
   * invokes**.
   *
   * The GRID owns their `tabIndex` and their focus, not the caller: it normalises them to `-1` after
   * every `create`/`update`, roves the active ENABLED one to `0`, and restores focus BY ID (grid.md, *Inline
   * row affordances, and how focus works*). Left to the caller, one forgotten `tabIndex` would put
   * every affordance of every visible row back into the page tab sequence — the failure the
   * single-tab-stop grid contract exists to prevent.
   *
   * Identified rather than positional because position is display order and nothing more: an action
   * hidden by a guard, or one inserted ahead of it, shifts everything after — and restoring position 1
   * would silently arm a *different* action for the next Enter.
   */
  controls(): RowAffordance[];
  /** Bind or refresh for a row. Called on every (re)bind and on every update that touches the row. */
  update(row: PanelRow): void;
  /**
   * The row left the window and the cell is going back to the pool. Clear every per-row trace: the same
   * DOM will be reused for a DIFFERENT key, and a control that keeps its old state is the defect this
   * design is most likely to have.
   */
  release(): void;
  dispose(): void;
}

export interface SolisGridOptions {
  columns: GridColumn[];
  /**
   * Header rows from the column model. More than one row renders a grouped (multi-row) header with
   * column/row spans; one row (or omitted) renders the flat single-row header from {@link columns}.
   */
  headerRows?: HeaderRow[];
  rowHeight?: number;
  overscan?: number;
  flashDurationMs?: number;
  /** The sort the subscription was opened with, so the header indicator matches the data. */
  initialSort?: { column: string; dir: 'asc' | 'desc' };
  onViewport?: (first: number, last: number) => void;
  onSort?: (column: string, dir: 'asc' | 'desc') => void;
  /**
   * Invoked with a column id + its new width (px) when the user finishes a header resize drag.
   * Providing it enables the resize handles; the grid updates widths live during the drag and fires
   * this once on release (the table view persists it into GridViewState). A client-only column-layout
   * op — no subscription round-trip.
   */
  onColumnResize?: (id: string, width: number) => void;
  /**
   * Invoked when the user drops a header drag onto another column in the SAME pin region: a semantic
   * move (dragged id, target id, before/after). The table view applies it to the LOGICAL column order
   * (render order moves pinned columns to the edges, so a visible-order array would be ambiguous) and
   * re-resolves + {@link SolisGrid.setColumns}. A client-only layout op — no subscription round-trip.
   */
  onColumnReorder?: (draggedId: string, targetId: string, position: 'before' | 'after') => void;
  /** Inline per-row affordances (ADR-0029 §2 amendment): a framework-owned synthetic column. */
  rowActions?: RowActionColumn;
  /**
   * The full column set (visible + hidden) for the header context-menu column chooser. With
   * {@link onColumnVisibilityChange}, a right-click on the header opens a checklist to hide/show columns.
   */
  columnMenu?: ColumnDescriptor[];
  /** Invoked with a column id + its new visibility when the user toggles it in the column chooser. */
  onColumnVisibilityChange?: (id: string, visible: boolean) => void;
  /**
   * Invoked with a column id + its new pin side (`'left'`/`'right'`, or `null` to unpin) when the user
   * toggles pinning in the column chooser (tables.md T11/T12). Providing it renders the chooser's pin
   * toggles. A client-only layout op — persisted in view state, no subscription round-trip.
   */
  onColumnPinChange?: (id: string, pin: 'left' | 'right' | null) => void;
  /**
   * Invoked when the user commits an inline edit (double-click an editable cell → text overlay →
   * Enter/blur). The grid does NOT mutate the cell (no optimistic update): the table view validates +
   * submits a command, marks the cell pending via {@link SolisGrid.setCellState}, and the authoritative
   * value arrives later as a DELTA. Editing is enabled per column via {@link GridColumn.editable}.
   */
  onCellEdit?: (rowKey: string, columnId: string, value: string) => void;
  /** Invoked with a row's key when its row is clicked (e.g. the notification panel's row actions). */
  onRowActivate?: (key: string) => void;
  /**
   * Invoked on a **row right-click** (ADR-0019 Phase B row actions) with the row key + loaded row and the
   * cursor position, so the host can open a row action menu. The grid selects the row first if it isn't
   * already selected (a single-row action acts on it; an already-selected row keeps the multi-set), and
   * suppresses the native menu. Absent → the browser's default context menu is left alone.
   */
  onRowContextMenu?: (
    rowKey: string,
    row: PanelRow | undefined,
    clientX: number,
    clientY: number
  ) => void;
  /**
   * Invoked when the **user** changes the row selection (click or Space), with the row acted on and its
   * loaded row. The panel-linking emit path (ADR-0016) reports this as user-initiated context. A
   * link-origin selection applied via {@link SolisGrid.applyLinkSelection} deliberately does NOT fire
   * this — a reaction-applied selection must never re-broadcast (loop safety).
   */
  onSelectionChange?: (rowKey: string, row: PanelRow | undefined) => void;
  /**
   * Invoked when the selection **set** changes (added/removed/cleared), with the full current selection
   * (ADR-0019 Phase B action enablement). Unlike {@link onSelectionChange} this fires for BOTH user and
   * link-origin selections (it feeds local action-enablement state, not a re-broadcast), and only on a
   * genuine set change — NOT on a data rebind — so it stays off the data-plane hot path. `rows` are a
   * point-in-time snapshot taken at selection time (the freshest loaded values), resolved for the loaded
   * + cached rows; `keys` is the complete selection, so `keys.length` is the true count.
   */
  onSelectionSetChange?: (snapshot: GridSelectionSnapshot) => void;
  /** Whether header clicks sort. Default true; false for a source with a fixed order (no indicators). */
  sortable?: boolean;
  /**
   * Tree (hierarchical) view: render a depth indent + expander caret in the FIRST column from each
   * row's synthetic {@code _sc_depth}/{@code _sc_hasChildren} fields (the server flattens the tree; the
   * client holds none). Pair with {@link expandedKeys} (caret direction) and {@link onToggleExpand}.
   */
  hierarchical?: boolean;
  /** Currently-expanded row keys (tree views) — drives the caret glyph (▾ expanded / ▸ collapsed). */
  expandedKeys?: string[];
  /** Invoked when an expander caret is clicked, with the row key and the desired next expanded state. */
  onToggleExpand?: (rowKey: string, expand: boolean) => void;
  /**
   * Invoked (debounced) with the assembled structured filter whenever the user edits a per-column
   * filter input. Providing it renders the filter row for columns that declare a {@link GridColumn.filterKind}.
   * The table view serializes the filter and drives a full-state SUBSCRIBE_UPDATE.
   */
  onFilterChange?: (filter: GridFilter) => void;
  /** Debounce (ms) before a filter edit fires {@link onFilterChange}; default 300 (tables.md T8/T9). */
  filterDebounceMs?: number;
  /** Renders a full-text search box above the header (tables.md T9). Pair with {@link onSearchChange}. */
  searchable?: boolean;
  /** Invoked (debounced) with the search query when the user edits the search box. */
  onSearchChange?: (query: string) => void;
  /**
   * Full-table type-ahead fallback (#53): when a keyboard type-ahead prefix matches no LOADED row, the
   * grid calls this to locate the first match in the server's FULL sorted order and scrolls to it. Given
   * the case-sensitive prefix, the primary sort column, an inclusive cycle anchor index, and the search
   * direction (always forward); resolves the absolute row index + key, or `found=false` (the grid then
   * leaves focus put). Absent → type-ahead stays confined to the loaded window. Wired to `channel.locate`.
   */
  onLocate?: (
    prefix: string,
    column: string,
    fromIndex: number,
    forward: boolean
  ) => Promise<{ found: boolean; index: number; key: string }>;
  /**
   * Requests the row keys of a selection range between two anchor keys in the server's full sorted order,
   * for a Shift range whose anchor scrolled out of the loaded window (#53 slice 2). Resolves
   * `resolved=false` (anchor gone / no host support) or `truncated` (too large) — the grid then keeps a
   * single-select. Absent → range selection stays viewport-scoped. Wired to `channel.range`.
   */
  onRange?: (
    anchorKey: string,
    targetKey: string
  ) => Promise<{ resolved: boolean; keys: string[]; truncated: boolean; spanCount: number }>;
  /**
   * Notified when an off-window range is too large to select ({@link onRange} returned `truncated`), with
   * the full span row count — the host surfaces a "range too large: N rows" notice. The grid keeps a
   * single-select rather than partial-selecting.
   */
  onRangeTooLarge?: (spanCount: number) => void;
  /**
   * Enables the client-only **quick search** (tables.md T9): a fixed-height toolbar above the grid that
   * highlights + jumps between matches within the currently LOADED viewport rows, with zero server
   * round-trip (labelled "loaded rows" to distinguish it from the server-side full search). Independent
   * of {@link searchable}; works for hierarchical views too. Purely local — never persisted.
   */
  quickSearch?: boolean;
  /**
   * Enables keyboard navigation + a single focused ("active") cell (tables.md T23, grid.md). The grid
   * root becomes the tab stop; arrows / PageUp-Down / Home-End move the active cell (scrolling the
   * virtualizer), with `aria-activedescendant` + `aria-rowindex`/`aria-colindex` for assistive tech.
   * The active cell is tracked by `(rowKey, columnId)` so it survives re-sort/rebind. Row selection +
   * clipboard layer on top via {@link selectionMode}.
   */
  keyboardNavigation?: boolean;
  /**
   * Row selection (tables.md T20). `'multiple'` enables single click, Ctrl/Cmd-click toggle, Shift-click
   * range, and the keyboard equivalents (Space / Ctrl-Cmd+Space / Shift+Space); Ctrl/Cmd+C copies the
   * selection as TSV. Selection is keyed by `rowKey` (survives re-sort) but **viewport-scoped** for MVP:
   * only loaded rows can be selected/copied, and a range whose anchor has scrolled out resets. Pairs
   * with {@link keyboardNavigation} for the keyboard paths. Default `'none'`.
   */
  selectionMode?: 'none' | 'multiple';
  /** Live panel visibility; when hidden the grid skips its DOM render (keep-alive). Omit to always render. */
  visibility?: GridVisibility;
}

export interface ViewportRange {
  first: number;
  last: number;
}

/** Inclusive [first, last] row range to render for a scroll position (pure; unit-tested). */
export function computeRange(
  scrollTop: number,
  viewportHeight: number,
  rowHeight: number,
  overscan: number,
  total: number
): ViewportRange {
  if (total <= 0 || rowHeight <= 0) {
    return { first: 0, last: 0 };
  }
  const firstVisible = Math.floor(scrollTop / rowHeight);
  const visibleCount = Math.ceil(viewportHeight / rowHeight);
  const maxIndex = total - 1;
  // Clamp first to [0, maxIndex] too: a stale scrollTop after `total` shrinks must not emit a
  // first beyond the table (which would yield an invalid huge range).
  const first = Math.min(Math.max(0, firstVisible - overscan), maxIndex);
  const last = Math.min(maxIndex, firstVisible + visibleCount - 1 + overscan);
  return { first, last: Math.max(first, last) };
}

/** Parses a numeric scalar (number or plain decimal string), else NaN — rejects booleans/text. */
function toNumeric(value: FieldVal | undefined): number {
  if (typeof value === 'number') {
    return value;
  }
  // Not ReDoS-able; see the DECIMAL_RE note in field-contract.ts for the disjoint-class argument
  // and the measurements.
  // eslint-disable-next-line security/detect-unsafe-regex
  if (typeof value === 'string' && /^-?\d+(\.\d+)?$/.test(value)) {
    return Number(value);
  }
  return Number.NaN;
}

/** Flash direction for a numeric change, or null when unchanged/non-numeric (pure; unit-tested). */
export function flashDirection(
  prev: FieldVal | undefined,
  next: FieldVal | undefined
): 'up' | 'down' | null {
  if (prev === undefined || prev === next) {
    return null;
  }
  const a = toNumeric(prev);
  const b = toNumeric(next);
  if (Number.isFinite(a) && Number.isFinite(b) && a !== b) {
    return b > a ? 'up' : 'down';
  }
  return null;
}

/**
 * A column with no declared type renders as a string — today's behaviour for every column, kept for
 * hand-built column lists (the notification panel) that have no schema to draw a type from.
 */
const UNTYPED = resolveFormatter(undefined);

/** True when {@code text} is a non-empty, finite numeric literal (a guard before building a clause). */
function isFiniteNumber(text: string): boolean {
  return text !== '' && Number.isFinite(Number(text));
}

/**
 * Parse one filter input's text into clause(s) for {@code column}. Text → a single `contains`. Number →
 * `>`/`>=`/`<`/`<=` prefixes, an `a..b` range (two clauses), or a bare value (`eq`); a non-numeric value
 * yields no clause (so an in-progress number doesn't round-trip a reject).
 */
function parseFilterInput(
  column: string,
  kind: 'text' | 'number',
  text: string
): GridFilterClause[] {
  if (kind === 'text') {
    return [{ column, op: 'contains', values: [text] }];
  }
  const dots = text.indexOf('..');
  if (dots >= 0) {
    const lo = text.slice(0, dots).trim();
    const hi = text.slice(dots + 2).trim();
    const clauses: GridFilterClause[] = [];
    if (isFiniteNumber(lo)) {
      clauses.push({ column, op: 'gte', values: [lo] });
    }
    if (isFiniteNumber(hi)) {
      clauses.push({ column, op: 'lte', values: [hi] });
    }
    return clauses;
  }
  const match = /^(>=|<=|>|<)?\s*(.*)$/.exec(text);
  const prefix = match?.[1] ?? '';
  const value = (match?.[2] ?? '').trim();
  if (!isFiniteNumber(value)) {
    return [];
  }
  const op: GridFilterClause['op'] =
    prefix === '>'
      ? 'gt'
      : prefix === '>='
        ? 'gte'
        : prefix === '<'
          ? 'lt'
          : prefix === '<='
            ? 'lte'
            : 'eq';
  return [{ column, op, values: [value] }];
}

/** Reverse of {@link parseFilterInput}: render a column's clauses back into the compact input text. */
function clausesToInput(clauses: GridFilterClause[]): string {
  const gte = clauses.find((c) => c.op === 'gte')?.values[0];
  const lte = clauses.find((c) => c.op === 'lte')?.values[0];
  if (clauses.length === 2 && gte !== undefined && lte !== undefined) {
    return `${gte}..${lte}`;
  }
  const clause = clauses[0];
  if (!clause) {
    return '';
  }
  const value = clause.values[0] ?? '';
  switch (clause.op) {
    case 'contains':
    case 'eq':
      return value;
    case 'gt':
      return `>${value}`;
    case 'gte':
      return `>=${value}`;
    case 'lt':
      return `<${value}`;
    case 'lte':
      return `<=${value}`;
    default:
      return value;
  }
}

/** A row's tree depth (zero-based) and whether it has children, from its synthetic fields. */
function treeMeta(row: PanelRow): { depth: number; hasChildren: boolean } {
  const depth = row.fields[DEPTH_FIELD];
  return {
    depth: typeof depth === 'number' ? depth : 0,
    hasChildren: row.fields[HAS_CHILDREN_FIELD] === true,
  };
}

/** Pointer travel (px) before a header mousedown is treated as a reorder drag rather than a sort click. */
const REORDER_THRESHOLD_PX = 4;

/**
 * How long a changed cell stays flashed when nothing overrides it (tables.md T5). ONE home: the
 * constructor and {@link SolisGrid.setFlashDurationMs} both fall back to it, so an app that never
 * declares `grid.flashDurationMs` — or one whose declaration is dropped by a live metadata update —
 * lands on the same value from either direction.
 */
const DEFAULT_FLASH_DURATION_MS = 400;
/** Type-ahead resets its accumulated prefix after this idle gap (the standard list type-ahead cadence). */
const TYPEAHEAD_RESET_MS = 1000;

/** Effective width for a flex column when the grid switches to fixed-width (pinned) layout. */
const DEFAULT_COLUMN_WIDTH = 120;

/** Reserved synthetic tree fields a hierarchical view carries per row (mirror the server's
 *  TreeViewInstance). They are NOT columns — they ride in the row field map to drive the expander. */
const DEPTH_FIELD = '_sc_depth';
const HAS_CHILDREN_FIELD = '_sc_hasChildren';
/** Per-depth indent (px) added to the expander column; the base 8px matches the `.sc-cell` padding. */
const TREE_INDENT_PX = 14;
const CELL_PAD_PX = 8;

const STYLE_ID = 'sc-grid-styles';

/** Per-instance id seed so each grid's cell ids (for aria-activedescendant) are unique on the page. */
let gridInstanceSeq = 0;
/* All colours are themed via the `--sc-*` tokens the ThemeEngine writes to `:root` (light/dark per
   theme; ADR-0020). Each `var()` carries the original light-mode literal as a fallback so the grid
   still renders standalone (no theme registered, e.g. the dev-harness grid page). Genuine drop-shadows
   stay literal black — shadows read the same in both modes; translucent state overlays (row selection)
   stay rgba because they must let the cell's own background show through. */
const STYLES = `
.sc-grid{display:flex;flex-direction:column;height:100%;font:var(--sc-font-size, 13px)/1.5 system-ui,sans-serif;background:var(--sc-grid-bg, transparent);color:var(--sc-color-text, inherit)}
.sc-grid-header{display:flex;flex:none;min-height:1.5em;border-bottom:1px solid var(--sc-color-border, #ccc);font-weight:600;user-select:none}
.sc-grid-header .sc-cell{cursor:pointer}
.sc-grid-header-grouped .sc-cell{display:flex;align-items:center;border-right:1px solid var(--sc-color-border-subtle, #eee)}
.sc-grid-header-grouped .sc-group-cell{justify-content:center;border-bottom:1px solid var(--sc-color-border, #ddd)}
.sc-grid-header .sc-resizable{position:relative}
.sc-resize-handle{position:absolute;top:0;right:0;width:6px;height:100%;cursor:col-resize;z-index:1}
.sc-resize-handle:hover{background:var(--sc-color-border, rgba(0,0,0,0.12))}
.sc-grid-header .sc-reorderable{cursor:grab}
.sc-col-menu{position:fixed;background:var(--sc-color-bg-elevated, #fff);color:var(--sc-color-text, inherit);border:1px solid var(--sc-color-border, #ccc);box-shadow:0 2px 8px rgba(0,0,0,0.2);z-index:10;padding:4px 0;font:13px/1.5 system-ui,sans-serif}
.sc-col-menu-item{display:flex;align-items:center;justify-content:space-between;gap:14px;padding:4px 14px;white-space:nowrap;user-select:none}
.sc-col-menu-item:hover{background:var(--sc-color-selected, #f4f4f4)}
.sc-col-menu-label{cursor:default}
.sc-col-menu-clickable{cursor:pointer}
.sc-col-menu-clickable:hover{text-decoration:underline}
.sc-col-menu-item-disabled{color:var(--sc-color-text-disabled, #aaa);cursor:default}
/* Pin toggles (tables.md T11): per-column left/right pin buttons; the active side is filled. */
.sc-col-menu-pins{display:flex;gap:2px}
.sc-col-pin{cursor:pointer;border:1px solid var(--sc-color-border, #ccc);border-radius:3px;background:var(--sc-color-bg-surface, #fff);color:inherit;font:inherit;font-size:12px;line-height:1.3;padding:0 5px}
.sc-col-pin-active{background:var(--sc-color-primary, #2563eb);color:#fff;border-color:var(--sc-color-primary, #2563eb)}
.sc-grid-body{flex:1;overflow:auto;position:relative}
.sc-grid-spacer{position:relative;width:100%}
.sc-row{position:absolute;left:0;right:0;display:flex;align-items:center;will-change:transform}
.sc-cell{position:relative;flex:1 1 0;box-sizing:border-box;padding:0 var(--sc-pad, 8px);overflow:hidden;white-space:nowrap;text-overflow:ellipsis}
.sc-cell.sc-pinned{position:sticky;z-index:2;background:var(--sc-grid-bg, #fff)}
.sc-grid-header .sc-cell.sc-pinned{z-index:3;background:var(--sc-grid-bg, #fff)}
/* Flash rules come AFTER (and match the specificity of) .sc-cell.sc-pinned so a pinned cell still
   flashes — its opaque background must not win over the change flash. */
.sc-cell.sc-flash-up{background:var(--sc-flash-up, rgba(0,160,0,0.30))}
.sc-cell.sc-flash-down{background:var(--sc-flash-down, rgba(200,0,0,0.30))}
.sc-cell.sc-pending{opacity:0.6}
.sc-cell.sc-rejected{box-shadow:inset 0 0 0 1px var(--sc-color-error, #c00)}
.sc-cell-editor{position:absolute;inset:0;width:100%;box-sizing:border-box;border:1px solid var(--sc-color-primary, #4a90d9);background:var(--sc-form-input-bg, #fff);color:var(--sc-form-input-text, inherit);font:inherit;padding:0 var(--sc-pad, 8px)}
/* Tree expander: a fixed-width caret keeps leaf labels aligned under their parents' labels. */
.sc-caret{display:inline-block;width:1.1em;text-align:center;user-select:none;color:var(--sc-color-text-secondary, #555)}
.sc-caret-toggle{cursor:pointer}
.sc-tree-label{overflow:hidden;text-overflow:ellipsis}
/* Full-text search box (tables.md T9): a single input above the header. */
.sc-search{flex:none;display:flex;align-items:center;gap:6px;padding:3px 6px;border-bottom:1px solid var(--sc-color-border, #ddd);background:var(--sc-color-bg-base, #f4f4f4)}
.sc-search-input{flex:1;box-sizing:border-box;border:1px solid var(--sc-color-border, #ccc);border-radius:3px;background:var(--sc-form-input-bg, #fff);color:var(--sc-form-input-text, inherit);font:inherit;font-size:12px;padding:1px 6px}
/* Per-column filter row (tables.md T8): one input per column, aligned to the header tracks. */
.sc-filter-row{display:flex;flex:none;border-bottom:1px solid var(--sc-color-border, #ddd);background:var(--sc-color-bg-base, #fafafa)}
.sc-filter-row .sc-cell{padding:1px 4px}
.sc-filter-input{width:100%;box-sizing:border-box;border:1px solid var(--sc-color-border, #ccc);border-radius:2px;background:var(--sc-form-input-bg, #fff);color:var(--sc-form-input-text, inherit);font:inherit;font-size:12px;padding:0 4px}
.sc-filter-input.sc-filter-active{border-color:var(--sc-color-primary, #4a90d9);background:var(--sc-color-selected, #eef5fc)}
/* Quick search (tables.md T9): a fixed-height "find in loaded rows" toolbar; collapsed = a trigger
   button, open = input + counter + prev/next + close. Same height in both states (no geometry churn). */
.sc-quick{flex:none;box-sizing:border-box;display:flex;align-items:center;justify-content:flex-end;gap:6px;height:27px;padding:2px 6px;border-bottom:1px solid var(--sc-color-border, #ddd);background:var(--sc-color-bg-base, #eef2f7);font-size:12px;overflow:hidden}
.sc-quick-trigger{cursor:pointer;border:1px solid var(--sc-color-border, #ccc);border-radius:3px;background:var(--sc-color-bg-surface, #fff);color:inherit;font:inherit;font-size:12px;padding:0 8px}
.sc-quick-label{color:var(--sc-color-text-secondary, #555);white-space:nowrap;font-weight:600}
.sc-quick-input{flex:1;box-sizing:border-box;border:1px solid var(--sc-color-border, #ccc);border-radius:3px;background:var(--sc-form-input-bg, #fff);color:var(--sc-form-input-text, inherit);font:inherit;font-size:12px;padding:1px 6px}
.sc-quick-count{color:var(--sc-color-text-secondary, #555);white-space:nowrap;min-width:11em;text-align:right}
.sc-quick-btn{cursor:pointer;border:1px solid var(--sc-color-border, #ccc);border-radius:3px;background:var(--sc-color-bg-surface, #fff);color:inherit;font:inherit;font-size:12px;line-height:1.4;padding:0 7px}
.sc-quick-btn:disabled{opacity:0.4;cursor:default}
/* Whole-cell highlight via the outline property (distinct from box-shadow/background) so it COMPOSES
   with the flash/pending/rejected states rather than overriding their shadow/background; cells write
   textContent only, so no substring spans. The current match is a thicker, opaque outline. */
.sc-cell.sc-qs-match{outline:2px solid var(--sc-color-warning, rgba(245,158,11,0.65));outline-offset:-2px}
.sc-cell.sc-qs-current{outline:3px solid var(--sc-color-warning, #f59e0b);outline-offset:-3px}
/* Keyboard focus ring (tables.md T23): a pseudo-element inset border so it composes with the cell's own
   background / flash / pinned / quick-search outline rather than replacing any of them. */
.sc-grid:focus{outline:none}
/* Only the ring pseudo-element is raised (z-index 4) — NOT the whole cell, which would lift its text
   over pinned columns (z-index 2) during horizontal scroll. The pseudo still paints above the selection
   overlay (3) via the shared row stacking context. */
.sc-cell.sc-focus::after{content:'';position:absolute;inset:0;box-shadow:inset 0 0 0 2px var(--sc-color-primary, #2563eb);pointer-events:none;z-index:4}
/* Row selection (tables.md T20): a row-level overlay (pseudo-element) so it composes with the cells'
   own / pinned / flash backgrounds instead of replacing them; the focused cell (z-index 4) stays above it.
   Stays a translucent literal: an opaque token here would hide the cell content it overlays. */
.sc-row.sc-selected::after{content:'';position:absolute;inset:0;background:rgba(37,99,235,0.14);pointer-events:none;z-index:3}
/* Visually-hidden live region: announces value changes to the focused cell while streaming (Q5). */
.sc-grid-live{position:absolute;width:1px;height:1px;margin:-1px;padding:0;overflow:hidden;clip-path:inset(50%);white-space:nowrap;border:0}
`;

function injectStyles(): void {
  if (typeof document === 'undefined' || document.getElementById(STYLE_ID)) {
    return;
  }
  const style = document.createElement('style');
  style.id = STYLE_ID;
  style.textContent = STYLES;
  document.head.appendChild(style);
}

/**
 * Read the density row height (`--sc-row-height`, px) from the element's document root, where the theme
 * engine writes the density tokens. The virtualizer positions rows by absolute math, so it needs a
 * concrete number (cell font/padding are CSS vars and update without JS). Returns undefined when
 * unset/unparseable (e.g. an unthemed mount) so the caller falls back to a default.
 */
function readDensityRowHeight(el: HTMLElement): number | undefined {
  const root = el.ownerDocument.documentElement;
  const view = el.ownerDocument.defaultView;
  // Prefer the resolved cascade; fall back to the inline value the engine writes on the document root
  // (engine.applyTo(documentElement.style)) — that fallback also makes this reliable under jsdom.
  const computed = view ? view.getComputedStyle(root).getPropertyValue('--sc-row-height') : '';
  const raw = (computed || root.style.getPropertyValue('--sc-row-height')).trim();
  const px = Number.parseInt(raw, 10);
  return Number.isFinite(px) && px > 0 ? px : undefined;
}

interface BoundRow {
  el: HTMLElement;
  cells: HTMLElement[];
  /** The action cell's handle, when the grid renders inline row affordances. */
  actions?: RowActionCellHandle;
  // Undefined marks a field the row currently has no value for, so a later reappearance with the
  // same value is still detected as a change (vs. a missing key).
  rendered: Record<string, FieldVal | undefined>;
}

/** A virtualized, imperatively-updated grid over a PanelStore. */
export class SolisGrid {
  private readonly store: GridRowSource;
  // Mutable so setColumns can swap the column set (reorder/visibility); the elements are the grid's own.
  private columns: GridColumn[];
  /**
   * One formatter per column (ADR-0034 §4), rebuilt at the two places the column set is assigned —
   * construction and {@link setColumns} — and nowhere else.
   *
   * Its lifetime is the column set's, which is the point: a formatter with a lifetime of its own is
   * one that outlives the type it was built for. A live metadata re-adoption, a fresh SUBSCRIBED
   * schema, a virtual table whose derived schema changed and a column-layout change all arrive here
   * as a new column set, so there is no separate cache to invalidate.
   */
  private readonly formatters = new Map<string, ColumnFormatter>();

  /** Inline row affordances (ADR-0029 §2 amendment); absent ⇒ no synthetic column at all. */
  private readonly rowActions?: RowActionColumn;

  /**
   * Cell-interaction mode (grid.md, *Inline row affordances, and how focus works*): the WAI-ARIA grid
   * pattern's second mode, where grid navigation is disabled and DOM focus lives on an affordance.
   *
   * Tracked by `(rowKey, action id)` — never by element or position. Like {@link focusCell} it then
   * survives a re-sort and a rebind, and a recycled cell cannot inherit it; and an action hidden by a
   * guard cannot silently shift a remembered position onto a different action.
   */
  private cellInteraction?: { rowKey: string; actionId: string };
  // Mutable: density (--sc-row-height) changes re-read it via refreshDensity(). The virtualizer math
  // (row.index * rowHeight) needs a concrete px number, so it can't be a pure CSS var like font/padding.
  private rowHeight: number;
  // True when the caller passed an explicit rowHeight (a test/chart override); then density doesn't apply.
  private readonly fixedRowHeight: boolean;
  private readonly overscan: number;
  private flashDurationMs: number;
  private readonly onViewport?: (first: number, last: number) => void;
  private readonly onSort?: (column: string, dir: 'asc' | 'desc') => void;
  private readonly onColumnResize?: (id: string, width: number) => void;
  private readonly onColumnReorder?: (
    draggedId: string,
    targetId: string,
    position: 'before' | 'after'
  ) => void;
  private readonly onColumnVisibilityChange?: (id: string, visible: boolean) => void;
  private readonly onColumnPinChange?: (id: string, pin: 'left' | 'right' | null) => void;
  private readonly onCellEdit?: (rowKey: string, columnId: string, value: string) => void;
  private readonly onRowActivate?: (key: string) => void;
  private readonly onRowContextMenu?: (
    rowKey: string,
    row: PanelRow | undefined,
    clientX: number,
    clientY: number
  ) => void;
  private readonly onSelectionChange?: (rowKey: string, row: PanelRow | undefined) => void;
  private readonly onSelectionSetChange?: (snapshot: GridSelectionSnapshot) => void;
  // Signature of the last emitted selection set, so a data rebind (same keys) doesn't re-emit.
  private lastSelectionSig = '';
  // Set by a selection GESTURE (not the per-render data rebind); gates the selection-signature recompute
  // so a large (e.g. off-window range) selection isn't re-sorted on every streaming render (#53 slice 2).
  private selectionDirty = false;
  private readonly sortable: boolean;
  private readonly hierarchical: boolean;
  private readonly onToggleExpand?: (rowKey: string, expand: boolean) => void;
  private expandedKeys: Set<string>;
  private readonly onFilterChange?: (filter: GridFilter) => void;
  private readonly filterDebounceMs: number;
  private filterRowEl?: HTMLElement;
  private readonly filterInputs = new Map<string, HTMLInputElement>();
  private filterDebounce: ReturnType<typeof setTimeout> | undefined;
  private readonly searchable: boolean;
  private readonly onSearchChange?: (query: string) => void;
  private readonly onLocate?: (
    prefix: string,
    column: string,
    fromIndex: number,
    forward: boolean
  ) => Promise<{ found: boolean; index: number; key: string }>;
  private readonly onRange?: (
    anchorKey: string,
    targetKey: string
  ) => Promise<{ resolved: boolean; keys: string[]; truncated: boolean; spanCount: number }>;
  private readonly onRangeTooLarge?: (spanCount: number) => void;
  private searchInputEl?: HTMLInputElement;
  private searchDebounce: ReturnType<typeof setTimeout> | undefined;
  // Quick search (client-only find within loaded rows). Match state is fully derived from the loaded
  // rows + the query; cell classes are reconciled in render() and cleared on rebind, never persisted.
  private quickSearchEnabled: boolean;
  /**
   * Whether the root's keydown listener — which carries the Cmd/Ctrl+F chord — is bound. Set at
   * construction only when quick search, keyboard nav or selection was enabled there; {@link
   * setQuickSearch} binds it late for a grid that had none of the three and is switched on afterwards.
   */
  private rootKeysBound = false;
  private quickSearchBarEl?: HTMLElement;
  private quickSearchInputEl?: HTMLInputElement;
  private quickSearchCountEl?: HTMLElement;
  private quickSearchPrevBtn?: HTMLButtonElement;
  private quickSearchNextBtn?: HTMLButtonElement;
  private quickSearchOpen = false;
  private quickSearchQuery = '';
  private quickMatches: { rowKey: string; columnId: string }[] = [];
  // The current match, tracked by identity (rowKey,columnId) so it survives re-sort/scroll; cleared when
  // it leaves the loaded window or stops matching (never silently clamped to an unrelated match).
  private quickCurrent?: { rowKey: string; columnId: string };
  // Keyboard navigation / virtual focus. The active cell is tracked by (rowKey, columnId) so it follows
  // its row across re-sort/rebind; the root holds DOM focus and points aria-activedescendant at the
  // active cell's id while it is bound. pendingFocus is a navigation target whose row is not yet loaded:
  // we scroll toward it and resolve the key in render() once it arrives (generation supersedes stale ones).
  private readonly keyboardNav: boolean;
  private readonly gridId = `scg${String((gridInstanceSeq += 1))}`;
  // Maps a (rowKey, columnId) pair to a safe, injective DOM id for aria-activedescendant. Keys can be
  // arbitrary strings (whitespace, delimiters), which would break/alias a string-built id — so we mint
  // a plain `${gridId}c<n>` id per pair instead, keyed by a length-prefixed pair that can't collide.
  private readonly cellIdMap = new Map<string, string>();
  private focusCell?: { rowKey: string; columnId: string };
  // `key`, when set (a LOCATE target, #53), binds the pending focus by the located row's STABLE key rather
  // than the stale index — a live reorder between the query and its arrival then focuses the right row.
  private pendingFocus?: { index: number; columnId: string; generation: number; key?: string };
  private focusGeneration = 0;
  // Bumped on every type-ahead keystroke; an async LOCATE reply is applied only if it still matches, so a
  // superseding keystroke (or the reset) can't let a late reply yank focus. Independent of typeaheadQuery
  // so a valid reply arriving AFTER the 1s query reset still lands (the token, unlike the string, survives).
  private locateToken = 0;
  // Bumped by every selection gesture (and destroy); an in-flight off-window RANGE reply applies only while
  // its captured token is still current, so a stale span can't clobber a newer selection (#53 slice 2).
  private selectionToken = 0;
  // Type-ahead (issue #53): keystrokes accumulate a prefix (reset after TYPEAHEAD_RESET_MS idle) matched
  // against the sort column of the LOADED rows — a jump within the viewport window, like quick search.
  private typeaheadQuery = '';
  private typeaheadTimer: ReturnType<typeof setTimeout> | undefined;
  private liveRegionEl?: HTMLElement;
  // Live panel visibility: while hidden the grid skips its DOM render (the store keeps applying deltas);
  // one render on re-show catches up (issue #55). `offVisibility` unsubscribes on destroy.
  private readonly visibility?: GridVisibility;
  private offVisibility?: () => void;
  // Row selection (tables.md T20), keyed by rowKey so it survives re-sort; viewport-scoped for MVP.
  // selectionAnchor is the range pivot (Shift extends from it); reset when it scrolls out of the window.
  private readonly selectionMode: 'none' | 'multiple';
  private readonly selected = new Set<string>();
  private selectionAnchor?: string;
  // Snapshots (by value) of selected rows that have been LOADED, so a Ctrl/Cmd+C copy still covers a
  // selected row after it scrolls out of the loaded window (issue #53). Keyed by rowKey, kept in sync
  // with `selected` in reconcileSelectedRows(): evicted on deselect, refreshed while loaded, retained
  // once observed. A selected key never loaded here (e.g. an off-window link selection) stays uncached
  // and is simply absent from the copy — the cache covers rows the client has observed.
  private readonly selectedRows = new Map<string, PanelRow>();
  private columnMenu: ColumnDescriptor[];
  private columnMenuEl?: HTMLElement;
  private columnMenuCleanup?: () => void;
  /** The element focused when the column menu opened, restored when it closes by keyboard/activation. */
  private columnMenuOpener?: HTMLElement;
  // Pinned-column layout: when any column is pinned the grid switches to fixed-width content (so the
  // body scrolls horizontally) and pins stay put via position:sticky at these cumulative offsets.
  private pinned = false;
  private contentWidth = 0;
  private readonly pinnedOffsets = new Map<string, { side: 'left' | 'right'; offset: number }>();

  private readonly root: HTMLElement;
  private headerEl: HTMLElement;
  private readonly body: HTMLElement;
  private readonly spacer: HTMLElement;
  private readonly headerCells = new Map<string, HTMLElement>();
  private readonly columnIndexById = new Map<string, number>();
  private readonly bound = new Map<string, BoundRow>();
  private readonly pool: BoundRow[] = [];
  private readonly flashed = new Set<HTMLElement>();
  private readonly unsubscribe: () => void;

  private sortColumn?: string;
  private sortDir: 'asc' | 'desc' = 'asc';
  private flashTimer: ReturnType<typeof setTimeout> | undefined;
  private lastRange: ViewportRange = { first: -1, last: -1 };
  // The document-level handlers of the in-flight resize drag, so they're removed on release AND on
  // destroy() (a drag interrupted by teardown must not leak listeners or fire late).
  private activeResize?: { onMove: (event: MouseEvent) => void; onUp: () => void };
  // The in-flight header-reorder drag (same teardown discipline as activeResize).
  private activeReorder?: {
    onMove: (event: MouseEvent) => void;
    onUp: (event: MouseEvent) => void;
  };
  // The in-flight row drag-select drag (same teardown discipline; issue #53).
  private activeDragSelect?: { onMove: (event: MouseEvent) => void; onUp: () => void };
  // Set when a resize drag moves, so the synthetic click the browser fires after the drag (whose
  // target is the header cell, not the handle) is swallowed instead of toggling the sort.
  private suppressSortClick = false;
  // The one open inline editor (one per grid); close(commit) ends it. Forced closes pass commit=false.
  private activeEditor?: { rowKey: string; columnId: string; close: (commit: boolean) => void };
  // Per-(rowKey, columnId) presentation state (pending/rejected), keyed by data (NOT the pooled cell
  // element), so it survives row recycling and is re-applied on every bind.
  private readonly cellStates = new Map<
    string,
    Map<string, { kind: 'pending' | 'rejected'; message?: string }>
  >();

  constructor(container: HTMLElement, store: GridRowSource, options: SolisGridOptions) {
    injectStyles();
    this.store = store;
    this.rowActions = options.rowActions;
    this.columns = this.withActionColumn(options.columns);
    this.resolveFormatters();
    // Density-driven by default (--sc-row-height); an explicit option pins it (overrides density).
    this.fixedRowHeight = options.rowHeight !== undefined;
    this.rowHeight = options.rowHeight ?? readDensityRowHeight(container) ?? 24;
    this.overscan = options.overscan ?? 8;
    this.flashDurationMs = options.flashDurationMs ?? DEFAULT_FLASH_DURATION_MS;
    this.onViewport = options.onViewport;
    this.onSort = options.onSort;
    this.onColumnResize = options.onColumnResize;
    this.onColumnReorder = options.onColumnReorder;
    this.onColumnVisibilityChange = options.onColumnVisibilityChange;
    this.onColumnPinChange = options.onColumnPinChange;
    this.columnMenu = options.columnMenu ?? [];
    this.onCellEdit = options.onCellEdit;
    this.onRowActivate = options.onRowActivate;
    this.onSelectionChange = options.onSelectionChange;
    this.onSelectionSetChange = options.onSelectionSetChange;
    this.onRowContextMenu = options.onRowContextMenu;
    this.sortable = options.sortable ?? true;
    this.hierarchical = options.hierarchical ?? false;
    this.onToggleExpand = options.onToggleExpand;
    this.expandedKeys = new Set(options.expandedKeys ?? []);
    this.onFilterChange = options.onFilterChange;
    this.filterDebounceMs = options.filterDebounceMs ?? 300;
    this.searchable = options.searchable ?? false;
    this.onSearchChange = options.onSearchChange;
    this.onLocate = options.onLocate;
    this.onRange = options.onRange;
    this.onRangeTooLarge = options.onRangeTooLarge;
    this.quickSearchEnabled = options.quickSearch ?? false;
    this.keyboardNav = options.keyboardNavigation ?? false;
    this.selectionMode = options.selectionMode ?? 'none';
    this.visibility = options.visibility;
    this.columns.forEach((column, index) => this.columnIndexById.set(column.id, index));
    this.computePinLayout();
    if (options.initialSort) {
      this.sortColumn = options.initialSort.column;
      this.sortDir = options.initialSort.dir;
    }

    const root = document.createElement('div');
    root.className = 'sc-grid';
    root.setAttribute('role', 'grid');
    this.root = root;
    if (this.quickSearchEnabled || this.keyboardNav || this.selectionMode !== 'none') {
      // Focusable so Cmd/Ctrl+F works after a click on a (non-focusable) cell, the active cell can hold
      // virtual focus via aria-activedescendant, selection can receive a copy event, and closing quick
      // search can return focus to the grid.
      root.tabIndex = 0;
      this.rootKeysBound = true;
      root.addEventListener('focusout', (event) => {
        this.handleGridFocusOut(event);
      });
      root.addEventListener('keydown', (event) => {
        if (this.cellInteraction && event.target !== root) {
          // DOM focus is on an affordance: this is the cell's key handling, not the grid's. (Grid
          // navigation is already inert here — `handleNavKey` is gated on `event.target === root`.)
          this.handleCellInteractionKey(event);
          if (event.defaultPrevented) {
            return;
          }
        }
        if (this.isFindChord(event)) {
          event.preventDefault();
          this.openQuickSearch();
          return;
        }
        // Shift+F10 / the ContextMenu key opens the column chooser from the keyboard (accessibility Q5,
        // issue #53) — the same menu the header context-menu opens, positioned at the grid's top-left.
        if (
          event.target === root &&
          this.columnMenu.length > 0 &&
          (this.onColumnVisibilityChange || this.onColumnPinChange) &&
          ((event.shiftKey && event.key === 'F10') || event.key === 'ContextMenu')
        ) {
          event.preventDefault();
          const rect = root.getBoundingClientRect();
          this.openColumnMenu(rect.left + 8, rect.top + 8);
          return;
        }
        // Navigation + selection keys act only when the grid root itself has focus — never while a cell
        // editor, the search/filter inputs, the quick-search box, or a header button is focused.
        if (event.target === root) {
          if (this.selectionMode !== 'none' && this.handleSelectionKey(event)) {
            return;
          }
          if (this.keyboardNav) {
            this.handleNavKey(event);
          }
        }
      });
      // Ctrl/Cmd+C → copy the selection as TSV. Handle the copy EVENT (not the chord) and only when the
      // grid root itself holds focus, so native copy inside the search/filter/quick-search inputs is intact.
      root.addEventListener('copy', (event) => {
        if (this.selectionMode === 'none' || document.activeElement !== root) {
          return;
        }
        const tsv = this.selectionTsv();
        if (tsv !== '' && event.clipboardData) {
          event.clipboardData.setData('text/plain', tsv);
          event.preventDefault();
        }
      });
    }
    if (this.keyboardNav || this.selectionMode !== 'none') {
      if (this.selectionMode === 'multiple') {
        root.setAttribute('aria-multiselectable', 'true');
      }
      // A click on a cell sets the active cell + selection (and focuses the root so keys flow). Activation
      // (the notification panel's onRowActivate) is a separate, passive capability and stays click-driven.
      root.addEventListener('mousedown', (event) => {
        if (event.button !== 0) {
          return; // selection is a LEFT-button gesture; a right-click is the contextmenu listener's job,
          // so it must not collapse a multi-selection before the row menu reads it (ADR-0019 B4b).
        }
        const target = event.target as HTMLElement | null;
        if (target?.closest('.sc-cell-editor') || target?.closest('.sc-caret-toggle')) {
          return; // editing / expander clicks keep their own behaviour
        }
        const rowKey = target?.closest<HTMLElement>('[data-key]')?.dataset['key'];
        const columnId = target?.closest<HTMLElement>('[data-col]')?.dataset['col'];
        if (rowKey === undefined || columnId === undefined) {
          return;
        }
        if (this.keyboardNav) {
          this.setFocusCell({ rowKey, columnId }, { scroll: false });
        }
        if (this.selectionMode !== 'none') {
          if (event.shiftKey) {
            this.selectRange(rowKey); // extend from the anchor
          } else if (event.metaKey || event.ctrlKey) {
            this.toggleSelect(rowKey);
          } else {
            this.selectSingle(rowKey);
            // A plain press begins a potential drag-select: dragging over rows extends the range from
            // this anchor (issue #53). A press with no drag is just the single-select above.
            this.beginDragSelect(rowKey);
          }
          this.emitUserSelection(rowKey);
        }
        root.focus();
      });
    }
    if (this.onRowContextMenu) {
      // Row right-click → the row action menu (ADR-0019 B4b). Select the row if it isn't already part of
      // the selection (so a single-row action acts on it); an already-selected row keeps the multi-set
      // (bulk intent). This is LOCAL only — it updates the set via applySelection (feeding
      // onSelectionSetChange for action enablement) and deliberately does NOT emitUserSelection (no
      // panel-linking re-broadcast, loop safety).
      root.addEventListener('contextmenu', (event) => {
        const target = event.target as HTMLElement | null;
        if (target?.closest('.sc-cell-editor') || target?.closest('.sc-caret-toggle')) {
          return; // an active inline editor / expander keeps its native menu (mirror the mousedown guard)
        }
        const rowKey = target?.closest<HTMLElement>('.sc-row[data-key]')?.dataset['key'];
        if (rowKey === undefined) {
          return; // not over a body row (e.g. the header has its own column-chooser menu)
        }
        event.preventDefault();
        // Opening the row menu finalizes the current selection intent — supersede any in-flight off-window
        // range so a late reply can't overwrite it, even when the clicked row is already selected (#53).
        this.selectionToken += 1;
        if (this.selectionMode !== 'none' && !this.selected.has(rowKey)) {
          this.selected.clear();
          this.selected.add(rowKey);
          this.selectionAnchor = rowKey;
          this.applySelection(true);
        }
        this.onRowContextMenu?.(
          rowKey,
          this.store.rows().find((r) => r.key === rowKey),
          event.clientX,
          event.clientY
        );
      });
    }
    if (this.keyboardNav) {
      const live = document.createElement('div');
      live.className = 'sc-grid-live';
      live.setAttribute('aria-live', 'polite');
      live.setAttribute('aria-atomic', 'true');
      this.liveRegionEl = live;
      root.appendChild(live);
      // Tabbing into the grid must show a focused cell (the root's own outline is suppressed). Initialize
      // to the first loaded cell when there is no focus yet — without scrolling (a tab-in shouldn't jump).
      root.addEventListener('focus', () => {
        if (this.focusCell || this.pendingFocus) {
          return;
        }
        const row = this.store.rows().find((r) => r.index === this.firstLoadedIndex());
        const columnId = this.columns[0]?.id;
        if (row && columnId !== undefined) {
          this.setFocusCell({ rowKey: row.key, columnId }, { scroll: false });
        }
      });
    }

    this.headerEl = this.buildHeader(options.headerRows);

    this.body = document.createElement('div');
    this.body.className = 'sc-grid-body';
    this.spacer = document.createElement('div');
    this.spacer.className = 'sc-grid-spacer';
    this.body.appendChild(this.spacer);
    this.body.addEventListener('scroll', () => {
      this.onScroll();
    });
    this.body.addEventListener('click', (event) => {
      const target = event.target as HTMLElement | null;
      // An expander caret toggles its row's expansion; it is consumed here so it never falls through to
      // row activation (even if no toggle handler is wired).
      const caret = target?.closest<HTMLElement>('.sc-caret-toggle');
      if (caret) {
        const rowKey = caret.closest<HTMLElement>('[data-key]')?.dataset['key'];
        if (rowKey !== undefined) {
          this.onToggleExpand?.(rowKey, !this.expandedKeys.has(rowKey));
        }
        return;
      }
      if (!this.onRowActivate) {
        return;
      }
      const key = target?.closest<HTMLElement>('[data-key]')?.dataset['key'];
      if (key !== undefined) {
        this.onRowActivate(key);
      }
    });
    this.body.addEventListener('dblclick', (event) => {
      if (!this.onCellEdit) {
        return;
      }
      const target = event.target as HTMLElement | null;
      if (target?.closest('.sc-cell-editor')) {
        return; // a double-click inside the open editor must not restart it (would discard the text)
      }
      const rowKey = target?.closest<HTMLElement>('[data-key]')?.dataset['key'];
      const columnId = target?.closest<HTMLElement>('[data-col]')?.dataset['col'];
      if (rowKey !== undefined && columnId !== undefined && this.isColumnEditable(columnId)) {
        this.beginEdit(rowKey, columnId);
      }
    });

    this.filterRowEl = this.buildFilterRow();
    const searchRow = this.buildSearchRow();
    const quickBar = this.buildQuickSearchBar();
    const stack: HTMLElement[] = [];
    if (quickBar) {
      stack.push(quickBar);
    }
    if (searchRow) {
      stack.push(searchRow);
    }
    stack.push(this.headerEl);
    if (this.filterRowEl) {
      stack.push(this.filterRowEl);
    }
    stack.push(this.body);
    root.append(...stack);
    container.appendChild(root);

    this.unsubscribe = store.onChange(() => {
      // Skip the DOM render while the panel is hidden — the store still applies deltas, and re-show
      // renders once to catch up (issue #55). Absent visibility ⇒ always render.
      if (this.isVisible()) {
        this.render();
      }
    });
    // On becoming visible again, render once to reflect the deltas that landed while hidden.
    this.offVisibility = this.visibility?.onChange((nowVisible) => {
      if (nowVisible) {
        this.render();
      } else {
        // A keepMounted panel going hidden would otherwise leave DOM focus inside content the user
        // can no longer see (grid.md).
        this.exitCellInteraction({ focusRoot: false });
        this.restoreRootTabStop();
      }
    });
    if (this.sortable) {
      this.renderSortIndicators();
    }
    this.render();
    this.applyContentWidth();
    // Emit the initial viewport from the actual rendered height, not just on the first scroll.
    this.onScroll();
  }

  private buildHeader(headerRows: HeaderRow[] | undefined): HTMLElement {
    const header = document.createElement('div');
    header.className = 'sc-grid-header';
    if (headerRows && headerRows.length > 1) {
      this.buildGroupedHeader(header, headerRows);
    } else {
      this.buildFlatHeader(header);
    }
    if (this.columnMenu.length > 0 && (this.onColumnVisibilityChange || this.onColumnPinChange)) {
      header.addEventListener('contextmenu', (event) => {
        event.preventDefault();
        this.openColumnMenu(event.clientX, event.clientY);
      });
    }
    return header;
  }

  /**
   * Build the per-column filter row (tables.md T8) — one input per column that declares a filterKind,
   * aligned to the column tracks. Returns undefined when filtering is off (no handler / no filterable
   * column), so the row isn't rendered. Editing an input debounces an {@link onFilterChange} with the
   * assembled structured filter.
   */
  private buildFilterRow(): HTMLElement | undefined {
    if (!this.onFilterChange || !this.columns.some((column) => column.filterKind)) {
      return undefined;
    }
    const row = document.createElement('div');
    row.className = 'sc-filter-row';
    this.filterInputs.clear();
    for (const column of this.columns) {
      const cell = document.createElement('div');
      cell.className = 'sc-cell';
      this.layoutCell(cell, column);
      if (column.filterKind) {
        const input = document.createElement('input');
        input.className = 'sc-filter-input';
        input.type = 'text';
        input.placeholder = column.filterKind === 'number' ? '> < .. =' : 'contains…';
        input.setAttribute('aria-label', `Filter ${column.title}`);
        input.dataset['col'] = column.id;
        input.addEventListener('input', () => {
          input.classList.toggle('sc-filter-active', input.value.trim() !== '');
          this.scheduleFilterEmit();
        });
        cell.appendChild(input);
        this.filterInputs.set(column.id, input);
      }
      row.appendChild(cell);
    }
    return row;
  }

  private scheduleFilterEmit(): void {
    if (this.filterDebounce) {
      clearTimeout(this.filterDebounce);
    }
    this.filterDebounce = setTimeout(() => {
      this.filterDebounce = undefined;
      this.onFilterChange?.(this.collectFilter());
    }, this.filterDebounceMs);
  }

  /** Build the full-text search box (tables.md T9), or undefined when search is off. */
  private buildSearchRow(): HTMLElement | undefined {
    if (!this.onSearchChange || !this.searchable) {
      return undefined;
    }
    const row = document.createElement('div');
    row.className = 'sc-search';
    const input = document.createElement('input');
    input.className = 'sc-search-input';
    input.type = 'search';
    input.placeholder = 'Search…';
    input.setAttribute('aria-label', 'Search');
    input.addEventListener('input', () => {
      if (this.searchDebounce) {
        clearTimeout(this.searchDebounce);
      }
      const query = input.value;
      this.searchDebounce = setTimeout(() => {
        this.searchDebounce = undefined;
        this.onSearchChange?.(query.trim());
      }, this.filterDebounceMs);
    });
    row.appendChild(input);
    this.searchInputEl = input;
    return row;
  }

  /** Set the search box text (restore/revert) without emitting a change. */
  setSearch(query: string): void {
    // Cancel a pending debounced emit: otherwise a revert here could be overwritten when the stale timer
    // fires the old query, desyncing the box from the committed/persisted state.
    if (this.searchDebounce !== undefined) {
      clearTimeout(this.searchDebounce);
      this.searchDebounce = undefined;
    }
    if (this.searchInputEl) {
      this.searchInputEl.value = query;
    }
  }

  /**
   * Re-read the density row height (`--sc-row-height`) and re-lay-out if it changed (theme-engine.md:
   * "the grid re-reads row height and re-binds the virtualizer"). The app shell calls this on a density
   * switch. Cell font + padding are CSS vars and update on their own — only the virtualizer's row math
   * needs a re-read. No-op when the row height was pinned via an explicit option.
   */
  refreshDensity(): void {
    if (this.fixedRowHeight) {
      return;
    }
    const next = readDensityRowHeight(this.root);
    if (next !== undefined && next !== this.rowHeight) {
      this.rowHeight = next;
      this.render();
    }
  }

  /**
   * Build the quick-search toolbar (tables.md T9), or undefined when disabled. It is always present at a
   * fixed height — collapsed shows a "Find in loaded rows" trigger, open shows the find controls — so
   * toggling it never changes the body height (and so never churns the server viewport window).
   */
  private buildQuickSearchBar(): HTMLElement | undefined {
    if (!this.quickSearchEnabled) {
      return undefined;
    }
    const bar = document.createElement('div');
    bar.className = 'sc-quick';
    this.quickSearchBarEl = bar;
    this.renderQuickSearchBar();
    return bar;
  }

  /** Populate the quick-search bar for its current open/closed state (same fixed height in both). */
  private renderQuickSearchBar(): void {
    const bar = this.quickSearchBarEl;
    if (!bar) {
      return;
    }
    bar.textContent = '';
    this.quickSearchInputEl = undefined;
    this.quickSearchCountEl = undefined;
    this.quickSearchPrevBtn = undefined;
    this.quickSearchNextBtn = undefined;
    if (!this.quickSearchOpen) {
      const trigger = document.createElement('button');
      trigger.type = 'button';
      trigger.className = 'sc-quick-trigger';
      trigger.textContent = 'Find in loaded rows';
      trigger.addEventListener('click', () => {
        this.openQuickSearch();
      });
      bar.append(trigger);
      return;
    }
    const label = document.createElement('span');
    label.className = 'sc-quick-label';
    label.textContent = 'Loaded rows:'; // persistent label — clarifies this is NOT the full server search
    const input = document.createElement('input');
    input.type = 'search';
    input.className = 'sc-quick-input';
    input.setAttribute('aria-label', 'Find in loaded rows');
    input.placeholder = 'Find…';
    input.value = this.quickSearchQuery;
    input.addEventListener('input', () => {
      this.quickSearchQuery = input.value;
      this.quickCurrent = undefined; // a new query restarts navigation
      this.reconcileQuickMatches({ scroll: false });
    });
    input.addEventListener('keydown', (event) => {
      if (event.key === 'Enter') {
        event.preventDefault();
        this.stepQuickMatch(event.shiftKey ? -1 : 1);
      } else if (event.key === 'Escape') {
        event.preventDefault();
        this.closeQuickSearch();
      }
    });
    this.quickSearchInputEl = input;
    const count = document.createElement('span');
    count.className = 'sc-quick-count';
    this.quickSearchCountEl = count;
    const prev = this.quickNavButton('↑', 'Previous match', -1);
    const next = this.quickNavButton('↓', 'Next match', 1);
    this.quickSearchPrevBtn = prev;
    this.quickSearchNextBtn = next;
    const close = document.createElement('button');
    close.type = 'button';
    close.className = 'sc-quick-btn';
    close.textContent = '✕';
    close.setAttribute('aria-label', 'Close find');
    close.addEventListener('click', () => {
      this.closeQuickSearch();
    });
    bar.append(label, input, count, prev, next, close);
    this.updateQuickCount();
  }

  private quickNavButton(glyph: string, label: string, dir: 1 | -1): HTMLButtonElement {
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'sc-quick-btn';
    btn.textContent = glyph;
    btn.setAttribute('aria-label', label);
    btn.addEventListener('click', () => {
      this.stepQuickMatch(dir);
    });
    return btn;
  }

  /** The find chord, in ONE place: the construction-time listener and the late-bound one share it. */
  private isFindChord(event: KeyboardEvent): boolean {
    return (
      this.quickSearchEnabled &&
      (event.metaKey || event.ctrlKey) &&
      (event.key === 'f' || event.key === 'F') &&
      !event.defaultPrevented
    );
  }

  /**
   * Make Cmd/Ctrl+F reachable on a grid that was built with quick search, keyboard nav AND selection
   * all off and is switched on through {@link setQuickSearch}: the root's tabIndex and keydown listener
   * are installed at construction only when one of those three was on, so the bar would otherwise
   * render with its documented keyboard entry point dead. Idempotent.
   *
   * `mountTableView` always enables keyboard nav, so this is the guard for other hosts — but a setter
   * that produces a half-working control is exactly the defect this whole change is about.
   */
  private ensureFindChord(): void {
    if (this.rootKeysBound) {
      return;
    }
    this.rootKeysBound = true;
    this.root.tabIndex = 0;
    this.root.addEventListener('keydown', (event) => {
      if (this.isFindChord(event)) {
        event.preventDefault();
        this.openQuickSearch();
      }
    });
  }

  /** Open quick search (Cmd/Ctrl+F or the trigger), focusing the input. No-op when disabled. */
  openQuickSearch(): void {
    if (!this.quickSearchEnabled) {
      return;
    }
    // The find chord is deliberately NOT gated on `event.target === root`, so it fires from inside an
    // action cell too — leave the mode before moving focus to the find input (grid.md).
    this.exitCellInteraction({ focusRoot: false });
    this.restoreRootTabStop();
    // Moving focus to the find input must not let an open editor blur-commit — cancel FIRST, including
    // when quick search is already open (Cmd/Ctrl+F pressed while editing with the bar already showing).
    this.cancelEdit();
    if (this.quickSearchOpen) {
      this.quickSearchInputEl?.focus();
      return;
    }
    this.quickSearchOpen = true;
    this.renderQuickSearchBar();
    this.quickSearchInputEl?.focus();
    this.reconcileQuickMatches({ scroll: false });
  }

  /** Close quick search, clear all highlights, and return focus to the grid. */
  closeQuickSearch(): void {
    if (!this.quickSearchOpen) {
      return;
    }
    this.quickSearchOpen = false;
    this.quickSearchQuery = '';
    this.quickCurrent = undefined;
    this.quickMatches = [];
    this.clearQuickHighlights();
    this.renderQuickSearchBar();
    this.root.focus();
  }

  /** Remove every quick-search class from the loaded (bound) cells. */
  private clearQuickHighlights(): void {
    for (const entry of this.bound.values()) {
      for (const cell of entry.cells) {
        cell.classList.remove('sc-qs-match', 'sc-qs-current');
      }
    }
  }

  /**
   * Recompute the match list from the LOADED rows (zero server round-trip) and re-apply the highlight
   * classes. Matching is a case-insensitive substring over the same display string the cells render
   * ({@link formatCell}) across all visible columns; an empty query yields no matches. The current match
   * is preserved by identity and dropped if it left the loaded window. Only navigation scrolls.
   */
  private reconcileQuickMatches(opts: { scroll: boolean }): void {
    if (!this.quickSearchOpen) {
      return;
    }
    this.clearQuickHighlights();
    this.quickMatches = [];
    const needle = this.quickSearchQuery.trim().toLowerCase();
    if (needle !== '') {
      for (const row of this.store.rows()) {
        for (const column of this.columns) {
          // Formatted text OR the raw carrier (ADR-0034 §4). Matching only the formatted text
          // breaks the searches people actually run — the epoch a ticket quotes, the exact figure
          // behind a rounded price — and matching only the carrier means you cannot search for what
          // is on your screen. An OPAQUE column is skipped: every cell renders the same placeholder,
          // so a query of it matches every row and anything else matches none.
          const formatter = this.formatterFor(column.id);
          if (formatter.opaque) {
            continue;
          }
          const value = row.fields[column.id];
          if (
            formatter.text(value).toLowerCase().includes(needle) ||
            formatter.raw(value).toLowerCase().includes(needle)
          ) {
            this.quickMatches.push({ rowKey: row.key, columnId: column.id });
          }
        }
      }
    }
    if (this.quickCurrent && this.matchIndex(this.quickCurrent) === -1) {
      this.quickCurrent = undefined; // the current match scrolled out of the loaded window or stopped matching
    }
    this.applyQuickHighlights();
    this.updateQuickCount();
    if (opts.scroll) {
      this.scrollQuickCurrentIntoView();
    }
  }

  private matchIndex(target: { rowKey: string; columnId: string }): number {
    return this.quickMatches.findIndex(
      (m) => m.rowKey === target.rowKey && m.columnId === target.columnId
    );
  }

  private cellFor(match: { rowKey: string; columnId: string }): HTMLElement | undefined {
    const entry = this.bound.get(match.rowKey);
    const index = this.columnIndexById.get(match.columnId);
    return entry && index !== undefined ? entry.cells[index] : undefined;
  }

  private applyQuickHighlights(): void {
    for (const match of this.quickMatches) {
      this.cellFor(match)?.classList.add('sc-qs-match');
    }
    if (this.quickCurrent) {
      this.cellFor(this.quickCurrent)?.classList.add('sc-qs-current');
    }
  }

  /** Move the current match by ±1 with wraparound; next from none → first, prev from none → last. */
  private stepQuickMatch(dir: 1 | -1): void {
    if (this.quickMatches.length === 0) {
      return;
    }
    const current = this.quickCurrent ? this.matchIndex(this.quickCurrent) : -1;
    const n = this.quickMatches.length;
    const nextIndex = current === -1 ? (dir === 1 ? 0 : n - 1) : (current + dir + n) % n;
    this.quickCurrent = this.quickMatches[nextIndex];
    // Repaint the current marker without a full reconcile (the match set is unchanged).
    for (const entry of this.bound.values()) {
      for (const cell of entry.cells) {
        cell.classList.remove('sc-qs-current');
      }
    }
    this.applyQuickHighlights();
    this.updateQuickCount();
    this.scrollQuickCurrentIntoView();
  }

  /** Scroll the current match's row into view within the grid body only (never the page/dock ancestors). */
  private scrollQuickCurrentIntoView(): void {
    if (!this.quickCurrent) {
      return;
    }
    const row = this.store.rows().find((r) => r.key === this.quickCurrent?.rowKey);
    if (!row) {
      return;
    }
    const top = row.index * this.rowHeight;
    const bottom = top + this.rowHeight;
    const viewTop = this.body.scrollTop;
    const viewBottom = viewTop + this.body.clientHeight;
    if (top < viewTop) {
      this.body.scrollTop = top;
    } else if (bottom > viewBottom) {
      this.body.scrollTop = bottom - this.body.clientHeight;
    }
  }

  private updateQuickCount(): void {
    const el = this.quickSearchCountEl;
    if (!el) {
      return;
    }
    const n = this.quickMatches.length;
    if (this.quickSearchQuery.trim() === '') {
      el.textContent = '';
    } else if (n === 0) {
      el.textContent = 'No matches in loaded rows';
    } else if (this.quickCurrent) {
      el.textContent = `${String(this.matchIndex(this.quickCurrent) + 1)} / ${String(n)} in loaded rows`;
    } else {
      el.textContent = `${String(n)} in loaded rows`;
    }
    const disabled = n === 0;
    if (this.quickSearchPrevBtn) {
      this.quickSearchPrevBtn.disabled = disabled;
    }
    if (this.quickSearchNextBtn) {
      this.quickSearchNextBtn.disabled = disabled;
    }
  }

  // ── Keyboard navigation / virtual focus (tables.md T23) ───────────────────────────────────────────

  /** Dispatch a navigation key (only called when the grid root itself holds focus). */
  private handleNavKey(event: KeyboardEvent): void {
    const page = Math.max(1, Math.floor(this.body.clientHeight / this.rowHeight) - 1);
    switch (event.key) {
      case 'ArrowDown':
        this.moveFocusByRows(1);
        break;
      case 'ArrowUp':
        this.moveFocusByRows(-1);
        break;
      case 'ArrowRight':
        this.moveFocusByColumns(1);
        break;
      case 'ArrowLeft':
        this.moveFocusByColumns(-1);
        break;
      case 'PageDown':
        this.moveFocusByRows(page);
        break;
      case 'PageUp':
        this.moveFocusByRows(-page);
        break;
      case 'Home':
        this.focusRowIndex(0);
        break;
      case 'End':
        this.focusRowIndex(this.store.total() - 1);
        break;
      case 'Enter': {
        const fc = this.focusCell;
        if (!fc) {
          return;
        }
        // Enter opens the editor on an editable cell (only with a commit handler, like dblclick), else
        // activates the row's default action (T23).
        if (fc.columnId === ROW_ACTION_COLUMN_ID) {
          // Ahead of both branches below: the synthetic column is not editable, so without this Enter
          // would activate the ROW instead of entering the cell (WAI-ARIA grid pattern).
          this.enterCellInteraction(fc.rowKey);
        } else if (this.onCellEdit && this.isColumnEditable(fc.columnId)) {
          this.beginEdit(fc.rowKey, fc.columnId);
        } else {
          this.onRowActivate?.(fc.rowKey);
        }
        break;
      }
      default:
        if (this.tryTypeahead(event)) {
          break; // a type-ahead jump consumed the key
        }
        return; // not a handled key — let it through
    }
    event.preventDefault();
  }

  /**
   * Type-ahead (issue #53): a printable keystroke accumulates a prefix (reset after an idle gap) and
   * jumps focus to the first LOADED row whose sort column (or the first column when unsorted) matches —
   * a viewport-scoped jump, like quick search: it cannot reach a row outside the loaded window (that
   * would need server support). Repeating a single character cycles through matches. Returns whether the
   * key was consumed. Modifier chords (Ctrl/Meta/Alt) and Space (a selection key) are left alone.
   */
  private tryTypeahead(event: KeyboardEvent): boolean {
    if (
      event.key.length !== 1 ||
      event.key === ' ' ||
      event.ctrlKey ||
      event.metaKey ||
      event.altKey
    ) {
      return false;
    }
    const column = this.sortColumn ?? this.columns[0]?.id;
    const rows = this.store.rows();
    if (column === undefined || rows.length === 0) {
      return false;
    }
    // Every type-ahead keystroke supersedes any in-flight off-window LOCATE (this key's own scan, or a
    // later one, is now authoritative), so a late reply is dropped rather than yanking focus.
    this.locateToken += 1;
    // Case-SENSITIVE on the raw cell value — the server-side LOCATE fallback (#53) matches on the raw
    // string in the order tree, so the loaded-window scan must match identically or the two disagree.
    const ch = event.key;
    // Same single character repeated ⇒ cycle to the next match; otherwise extend the prefix + search
    // from the top so accumulating characters narrows to the first match.
    const cycle = this.typeaheadQuery === ch;
    if (!cycle) {
      this.typeaheadQuery += ch;
    }
    if (this.typeaheadTimer !== undefined) {
      clearTimeout(this.typeaheadTimer);
    }
    this.typeaheadTimer = setTimeout(() => {
      this.typeaheadQuery = '';
    }, TYPEAHEAD_RESET_MS);

    const query = this.typeaheadQuery;
    const startIndex = cycle ? rows.findIndex((row) => row.key === this.focusCell?.rowKey) + 1 : 0;
    for (let i = 0; i < rows.length; i += 1) {
      const row = rows[(startIndex + i) % rows.length];
      // The RAW carrier, not the formatted text: this search falls back to a server-side LOCATE over
      // the same column, and the server matches the value it stores. Matching formatted text locally
      // would make the local hit and the remote one disagree about the same keystrokes.
      if (row && this.formatterFor(column).raw(row.fields[column]).startsWith(query)) {
        this.setFocusCell({ rowKey: row.key, columnId: column }, { scroll: true });
        return true;
      }
    }
    // No LOADED row matched: fall back to a full-table LOCATE so type-ahead reaches off-window rows
    // (#53). Anchor the cycle just past the focused row's absolute index (repeated char), else the top.
    this.locateOffWindow(query, column, cycle);
    return true; // type-ahead owns the printable key while active, even if nothing matched
  }

  /** Ask the host to locate a type-ahead prefix match in the full sorted order, then scroll to it (#53). */
  private locateOffWindow(query: string, column: string, cycle: boolean): void {
    const locate = this.onLocate;
    if (!locate) {
      return;
    }
    // Cycle just past the current match's absolute index — the loaded focused row, else a still-loading
    // off-window LOCATE target (pendingFocus); a fresh (non-cycle) prefix searches from the top.
    const focusRow = this.store.rows().find((row) => row.key === this.focusCell?.rowKey);
    const anchorIndex = focusRow?.index ?? (cycle ? this.pendingFocus?.index : undefined);
    const fromIndex = cycle && anchorIndex !== undefined ? anchorIndex + 1 : 0;
    const token = this.locateToken;
    void locate(query, column, fromIndex, true).then((result) => {
      // Apply only if no later keystroke superseded this request (the token — not the reset-cleared query
      // string — so a valid reply after the 1s reset still lands). Focus by the located KEY so a reorder
      // between request and reply focuses the right row, not whatever now sits at the returned index.
      if (result.found && this.locateToken === token) {
        this.focusRowByKey(result.key, result.index, column);
      }
    });
  }

  // ── Row selection + clipboard (tables.md T20) ─────────────────────────────────────────────────────

  /** Handle a selection key (Space + modifiers) when the root holds focus; returns true if consumed. */
  private handleSelectionKey(event: KeyboardEvent): boolean {
    if (event.key !== ' ' && event.key !== 'Spacebar') {
      return false;
    }
    const rowKey = this.focusCell?.rowKey;
    if (rowKey === undefined) {
      return false;
    }
    event.preventDefault();
    if (event.metaKey || event.ctrlKey) {
      this.toggleSelect(rowKey); // Ctrl/Cmd+Space toggles
    } else if (event.shiftKey) {
      this.selectRange(rowKey); // Shift+Space extends from the anchor
    } else {
      this.selectSingle(rowKey); // Space selects just this row
    }
    this.emitUserSelection(rowKey);
    return true;
  }

  /** Report a user-initiated selection to the host (panel-linking emit path, ADR-0016). */
  private emitUserSelection(rowKey: string): void {
    if (!this.onSelectionChange) {
      return;
    }
    this.onSelectionChange(
      rowKey,
      this.store.rows().find((r) => r.key === rowKey)
    );
  }

  /**
   * Apply a **link-origin** selection (ADR-0016 consume): select the row and scroll it into view,
   * WITHOUT firing {@link SolisGridOptions.onSelectionChange} — a reaction-applied selection must
   * never re-broadcast (loop safety, panel-linking.md T11). Scrolls to the row when it is in the
   * loaded window (selection is viewport-scoped, tables.md T20).
   */
  applyLinkSelection(rowKey: string): void {
    this.selectionToken += 1; // a new selection supersedes any in-flight off-window range (#53 slice 2)
    if (this.selectionMode !== 'none') {
      this.selected.clear();
      this.selected.add(rowKey);
      this.selectionAnchor = rowKey;
      this.applySelection(true);
    }
    const row = this.store.rows().find((r) => r.key === rowKey);
    if (row) {
      this.scrollRowIndexIntoView(row.index);
    }
  }

  /**
   * Apply a link-origin highlight by FIELD rather than row key (ADR-0016 consume): select every loaded
   * row whose `field` equals `value` and scroll the first into view, WITHOUT firing
   * {@link SolisGridOptions.onSelectionChange} (loop safety, panel-linking.md T11). Generalizes
   * {@link applyLinkSelection} so a table keyed by something other than the linked field (e.g. an order
   * blotter keyed by order id, linked on `symbol`) can still follow a context. No match clears selection.
   * In the degenerate keyed case (the linked column IS the key, e.g. `symbol`) this picks the one keyed
   * row, assuming that column's formatted cell value equals the row key (the symbol-keyed metadata).
   */
  applyLinkSelectionByField(field: string, value: string): void {
    this.selectionToken += 1; // a new selection supersedes any in-flight off-window range (#53 slice 2)
    if (this.selectionMode === 'none') {
      return;
    }
    this.selected.clear();
    let firstIndex = -1;
    for (const row of this.store.rows()) {
      // RAW: this compares a cell against a value that arrived over panel linking, which is data
      // rather than display. Comparing formatted text would make a link stop matching the moment its
      // column gained a format.
      if (this.formatterFor(field).raw(row.fields[field]) === value) {
        this.selected.add(row.key);
        if (firstIndex < 0) {
          firstIndex = row.index;
        }
      }
    }
    this.selectionAnchor = this.selected.values().next().value;
    this.applySelection(true);
    if (firstIndex >= 0) {
      this.scrollRowIndexIntoView(firstIndex);
    }
  }

  private selectSingle(rowKey: string): void {
    this.selectionToken += 1; // a new selection supersedes any in-flight off-window range (#53 slice 2)
    this.selected.clear();
    this.selected.add(rowKey);
    this.selectionAnchor = rowKey;
    this.applySelection(true);
  }

  private toggleSelect(rowKey: string): void {
    this.selectionToken += 1; // a new selection supersedes any in-flight off-window range (#53 slice 2)
    if (this.selected.has(rowKey)) {
      this.selected.delete(rowKey);
    } else {
      this.selected.add(rowKey);
    }
    this.selectionAnchor = rowKey;
    this.applySelection(true);
  }

  /**
   * Select the inclusive range from the anchor to rowKey. When both are loaded, fill from the window (fast
   * path). When the anchor has scrolled out of the loaded window but the target is loaded, ask the server
   * for the span's keys so the selection spans unloaded rows (#53 slice 2); otherwise fall back to a single.
   */
  private selectRange(rowKey: string): void {
    // Any range gesture supersedes an in-flight off-window RANGE reply (this one, or a later gesture).
    this.selectionToken += 1;
    const rows = this.store.rows();
    const anchorRow =
      this.selectionAnchor !== undefined
        ? rows.find((r) => r.key === this.selectionAnchor)
        : undefined;
    const toRow = rows.find((r) => r.key === rowKey);
    if (anchorRow && toRow) {
      const lo = Math.min(anchorRow.index, toRow.index);
      const hi = Math.max(anchorRow.index, toRow.index);
      this.selected.clear();
      for (const row of rows) {
        if (row.index >= lo && row.index <= hi) {
          this.selected.add(row.key);
        }
      }
      this.applySelection(true);
      return;
    }
    if (this.selectionAnchor === undefined || toRow === undefined) {
      // No anchor, or the target itself isn't loaded — fall back to a single-select of the target.
      this.selectSingle(rowKey);
      return;
    }
    // The target is loaded but the anchor scrolled out: fetch the span's keys from the server (#53 slice 2).
    this.selectRangeOffWindow(this.selectionAnchor, rowKey, this.selectionToken);
  }

  /**
   * Extend a Shift range across an unloaded anchor by asking the host for the span's key set (#53 slice 2),
   * then REPLACING the selection with those keys (clear-then-set, like the loaded-window range). Applied
   * only if no later selection gesture superseded this request (the token). Fails closed: no host support,
   * an unresolved anchor, or a too-large (truncated) span keeps a single-select of the target — a truncated
   * span is never silently partial-selected; its size is surfaced via {@link SolisGridOptions.onRangeTooLarge}.
   */
  private selectRangeOffWindow(anchorKey: string, targetKey: string, token: number): void {
    const requestRange = this.onRange;
    if (!requestRange) {
      this.selectSingle(targetKey); // no host support — keep the viewport-scoped single-select
      return;
    }
    void requestRange(anchorKey, targetKey).then((result) => {
      if (this.selectionToken !== token) {
        return; // a later gesture (or destroy) superseded this request — drop the stale reply
      }
      if (result.truncated) {
        this.selectSingle(targetKey);
        this.onRangeTooLarge?.(result.spanCount);
        return;
      }
      if (!result.resolved || result.keys.length === 0) {
        this.selectSingle(targetKey); // an anchor left the view — behave like a fresh single-select
        return;
      }
      // Replace the selection with the returned span (its keys already include both edges, contiguous).
      this.selected.clear();
      for (const key of result.keys) {
        this.selected.add(key);
      }
      this.selectionAnchor = anchorKey; // keep the pivot so a further Shift-extend works
      this.applySelection(true);
    });
  }

  /**
   * Drag-select loop (issue #53): the mousedown already selected the anchor row; dragging over rows
   * extends the selection range from that anchor, live. On release, if the pointer left the anchor row,
   * broadcast the range's lead (like a shift-click's target). Same teardown discipline as the reorder
   * drag — the listeners are removed on release AND on destroy, so an interrupted drag can't leak or
   * fire late. Viewport-scoped: dragging within the loaded rows (no auto-scroll), matching the MVP.
   */
  private beginDragSelect(anchorKey: string): void {
    this.endDragSelect(); // defensive
    let leadKey = anchorKey;
    const onMove = (event: MouseEvent): void => {
      const target = event.target;
      const key =
        target instanceof Element
          ? target.closest<HTMLElement>('.sc-row[data-key]')?.dataset['key']
          : undefined;
      // The listener is document-level, so a drag can pass over ANOTHER grid's rows — only extend to a
      // row currently bound in THIS grid (issue #53 review), never an external `data-key`.
      if (key === undefined || key === leadKey || !this.bound.has(key)) {
        return;
      }
      leadKey = key;
      this.selectRange(key); // extend from the anchor set by the mousedown's selectSingle
    };
    const onUp = (): void => {
      this.endDragSelect();
      if (leadKey !== anchorKey) {
        this.emitUserSelection(leadKey); // the drag moved: broadcast the range lead
      }
    };
    this.activeDragSelect = { onMove, onUp };
    document.addEventListener('mousemove', onMove);
    document.addEventListener('mouseup', onUp);
  }

  private endDragSelect(): void {
    if (this.activeDragSelect) {
      document.removeEventListener('mousemove', this.activeDragSelect.onMove);
      document.removeEventListener('mouseup', this.activeDragSelect.onUp);
      this.activeDragSelect = undefined;
    }
  }

  /**
   * Re-derive the sc-selected class + aria-selected on the bound rows from the selection set.
   * {@code selectionChanged} is set by the gesture callers (not the per-render data rebind), so a large
   * selection's signature is recomputed only when the set actually changed — a 10k-key range must not be
   * re-sorted on every streaming render (#53 slice 2).
   */
  private applySelection(selectionChanged = false): void {
    if (selectionChanged) {
      this.selectionDirty = true;
    }
    if (this.selectionMode === 'none') {
      return;
    }
    for (const [key, entry] of this.bound) {
      const on = this.selected.has(key);
      entry.el.classList.toggle('sc-selected', on);
      entry.el.setAttribute('aria-selected', on ? 'true' : 'false');
    }
    this.reconcileSelectedRows();
    this.emitSelectionSetIfChanged();
  }

  /**
   * Emit the current selection set (ADR-0019 Phase B) — but only when the SET of keys actually changed,
   * so a data rebind (which re-applies selection with the same keys) doesn't re-fire onto the React
   * chrome. `rows` are resolved from the loaded rows + the snapshot cache at emit time.
   */
  private emitSelectionSetIfChanged(): void {
    if (this.onSelectionSetChange === undefined) {
      return;
    }
    // Skip the (potentially large) sort when no gesture changed the set since the last emit — the data
    // rebind that re-applies the same selection every render must not re-sort a big range (#53 slice 2).
    if (!this.selectionDirty) {
      return;
    }
    this.selectionDirty = false;
    const sig = [...this.selected].sort().join('\u0001');
    if (sig === this.lastSelectionSig) {
      return;
    }
    this.lastSelectionSig = sig;
    const loaded = new Map(this.store.rows().map((r) => [r.key, r]));
    const keys = [...this.selected];
    const rows = keys
      .map((key) => loaded.get(key) ?? this.selectedRows.get(key))
      .filter((row): row is PanelRow => row !== undefined);
    this.onSelectionSetChange({ keys, rows });
  }

  /**
   * Keep the selected-row snapshot cache in sync with `selected` (issue #53): evict entries no longer
   * selected; (re)snapshot BY VALUE every selected row currently loaded (freshest values — store patches
   * mutate the live row in place); leave a selected-but-unloaded key's prior snapshot in place so a copy
   * still covers it after it scrolls out. Evicts only keys absent from `selected`, never keys merely not
   * loaded now.
   */
  private reconcileSelectedRows(): void {
    for (const key of this.selectedRows.keys()) {
      if (!this.selected.has(key)) {
        this.selectedRows.delete(key);
      }
    }
    for (const row of this.store.rows()) {
      if (this.selected.has(row.key)) {
        this.selectedRows.set(row.key, {
          index: row.index,
          key: row.key,
          fields: { ...row.fields },
        });
      }
    }
  }

  /**
   * The selection as TSV (header + one row per line): every selected row the client has observed —
   * preferring the fresh loaded row, falling back to the snapshot cache for rows that scrolled out of the
   * loaded window (issue #53). Ordered by row index (best-effort for cached rows after a re-sort). With no
   * selection at all, copies the focused row — but NOT when selected keys exist yet none resolved (an
   * uncached off-window selection copies nothing, never the focused row by accident).
   */
  private selectionTsv(): string {
    const loaded = new Map(this.store.rows().map((r) => [r.key, r]));
    let rows: PanelRow[];
    if (this.selected.size > 0) {
      rows = [...this.selected]
        .map((key) => loaded.get(key) ?? this.selectedRows.get(key))
        .filter((row): row is PanelRow => row !== undefined)
        .sort((a, b) => a.index - b.index);
    } else {
      const focused = this.focusCell ? loaded.get(this.focusCell.rowKey) : undefined;
      rows = focused ? [focused] : [];
    }
    if (rows.length === 0) {
      return '';
    }
    const escape = (text: string): string => text.replace(/[\t\n\r]+/g, ' ');
    const header = this.columns.map((c) => escape(c.title)).join('\t');
    const body = rows
      .map((row) =>
        this.columns.map((c) => escape(this.formatterFor(c.id).text(row.fields[c.id]))).join('\t')
      )
      .join('\n');
    return `${header}\n${body}`;
  }

  private currentColumnId(): string {
    return this.focusCell?.columnId ?? this.pendingFocus?.columnId ?? this.columns[0]?.id ?? '';
  }

  /** The focused row's current absolute index, the pending target, or -1 when there is no focus. */
  private currentRowIndex(): number {
    if (this.focusCell) {
      const row = this.store.rows().find((r) => r.key === this.focusCell?.rowKey);
      if (row) {
        return row.index;
      }
    }
    return this.pendingFocus?.index ?? -1;
  }

  private firstLoadedIndex(): number {
    let min = -1;
    for (const row of this.store.rows()) {
      if (min < 0 || row.index < min) {
        min = row.index;
      }
    }
    return min < 0 ? 0 : min;
  }

  private moveFocusByRows(delta: number): void {
    if (this.store.total() === 0) {
      return;
    }
    const base = this.currentRowIndex();
    const target = base < 0 ? this.firstLoadedIndex() : base + delta;
    this.focusRowIndex(target);
  }

  private moveFocusByColumns(delta: number): void {
    if (this.columns.length === 0) {
      return;
    }
    const from = this.columnIndexById.get(this.currentColumnId()) ?? 0;
    const targetCol =
      this.columns[Math.max(0, Math.min(from + delta, this.columns.length - 1))]?.id;
    if (targetCol === undefined) {
      return;
    }
    if (this.focusCell) {
      this.setFocusCell({ rowKey: this.focusCell.rowKey, columnId: targetCol }, { scroll: true });
    } else if (this.pendingFocus) {
      this.pendingFocus = {
        ...this.pendingFocus,
        columnId: targetCol,
        generation: (this.focusGeneration += 1),
      };
      this.scrollColumnIntoView(targetCol);
    } else {
      this.focusRowIndex(this.firstLoadedIndex(), targetCol);
    }
  }

  /** Focus the cell at an absolute row index; if that row is not loaded, scroll toward it and resolve in render(). */
  private focusRowIndex(index: number, columnId: string = this.currentColumnId()): void {
    const total = this.store.total();
    if (total === 0 || columnId === '') {
      return;
    }
    const clamped = Math.max(0, Math.min(index, total - 1));
    const row = this.store.rows().find((r) => r.index === clamped);
    if (row) {
      this.setFocusCell({ rowKey: row.key, columnId }, { scroll: true });
      return;
    }
    // Target row not in the loaded window: record the target (generation supersedes stale ones), scroll
    // toward it, and let render() resolve the key once the server delivers that window.
    this.pendingFocus = { index: clamped, columnId, generation: (this.focusGeneration += 1) };
    this.focusCell = undefined;
    this.root.removeAttribute('aria-activedescendant');
    this.applyFocusRing();
    this.scrollRowIndexIntoView(clamped);
    this.scrollColumnIntoView(columnId);
  }

  /**
   * Focus a row by its STABLE key, scrolling {@code indexHint} into view when it is not loaded (#53 LOCATE):
   * the pending focus then binds by key on load, so a live reorder can't focus a different row that drifted
   * into the returned index. If the key is already loaded it focuses immediately, ignoring the hint.
   */
  private focusRowByKey(key: string, indexHint: number, columnId: string): void {
    const total = this.store.total();
    if (total === 0 || columnId === '') {
      return;
    }
    const loaded = this.store.rows().find((r) => r.key === key);
    if (loaded) {
      this.setFocusCell({ rowKey: key, columnId }, { scroll: true });
      return;
    }
    const clamped = Math.max(0, Math.min(indexHint, total - 1));
    this.pendingFocus = { index: clamped, columnId, generation: (this.focusGeneration += 1), key };
    this.focusCell = undefined;
    this.root.removeAttribute('aria-activedescendant');
    this.applyFocusRing();
    this.scrollRowIndexIntoView(clamped);
    this.scrollColumnIntoView(columnId);
  }

  private setFocusCell(
    cell: { rowKey: string; columnId: string },
    opts: { scroll: boolean }
  ): void {
    this.pendingFocus = undefined;
    this.focusCell = cell;
    this.applyFocusRing();
    if (opts.scroll) {
      const row = this.store.rows().find((r) => r.key === cell.rowKey);
      if (row) {
        this.scrollRowIndexIntoView(row.index);
      }
      this.scrollColumnIntoView(cell.columnId);
    }
    // Movement is announced by the aria-activedescendant change; the live region is reserved for
    // streaming value updates to a stationary focus (avoids double announcements).
  }

  /** Resolve a pending (scrolled-to) focus once its row has loaded; superseded generations are ignored. */
  private resolvePendingFocus(): void {
    const pending = this.pendingFocus;
    if (!pending || pending.generation !== this.focusGeneration) {
      return;
    }
    const total = this.store.total();
    if (total === 0) {
      this.pendingFocus = undefined;
      return;
    }
    // A LOCATE target (#53) binds by its stable KEY: focus the located row wherever it now sits once it
    // loads, so a reorder can't bind a different row that drifted into the hint index. If the key never
    // loads (e.g. filtered out) the target simply lingers until a new focus generation supersedes it.
    if (pending.key !== undefined) {
      const byKey = this.store.rows().find((r) => r.key === pending.key);
      if (byKey) {
        this.pendingFocus = undefined;
        this.focusCell = { rowKey: byKey.key, columnId: pending.columnId };
      }
      return;
    }
    // Persist the clamp so a later total *increase* can't revive a stale out-of-range target.
    const clamped = Math.max(0, Math.min(pending.index, total - 1));
    pending.index = clamped;
    // Index-based resolution (a positional jump): after a re-sort the row at this index may differ from
    // the one in view when navigation started — that is the intended "go to position N" behaviour.
    const row = this.store.rows().find((r) => r.index === clamped);
    if (row) {
      this.pendingFocus = undefined;
      this.focusCell = { rowKey: row.key, columnId: pending.columnId };
    }
  }

  /** A safe, injective DOM id for a cell, minted once per (rowKey, columnId) pair (see cellIdMap). */
  private cellDomId(rowKey: string, columnId: string): string {
    const pair = `${String(rowKey.length)}:${rowKey}:${columnId}`; // length-prefixed → injective
    let id = this.cellIdMap.get(pair);
    if (id === undefined) {
      id = `${this.gridId}c${String(this.cellIdMap.size)}`;
      this.cellIdMap.set(pair, id);
    }
    return id;
  }

  /** Re-derive the focus ring + aria-activedescendant from focusCell against the currently bound rows. */
  private applyFocusRing(): void {
    for (const entry of this.bound.values()) {
      for (const cell of entry.cells) {
        cell.classList.remove('sc-focus');
      }
    }
    // If the focused column was hidden, fall back to the first column (keeping the row).
    if (this.focusCell && !this.columnIndexById.has(this.focusCell.columnId)) {
      const first = this.columns[0]?.id;
      this.focusCell = first ? { rowKey: this.focusCell.rowKey, columnId: first } : undefined;
    }
    if (!this.focusCell) {
      this.root.removeAttribute('aria-activedescendant');
      return;
    }
    const entry = this.bound.get(this.focusCell.rowKey);
    const index = this.columnIndexById.get(this.focusCell.columnId);
    const cell = entry && index !== undefined ? entry.cells[index] : undefined;
    if (cell) {
      cell.classList.add('sc-focus');
      this.root.setAttribute('aria-activedescendant', cell.id);
    } else {
      // The focused row is not currently loaded (scrolled out / pending) — keep the virtual focus but
      // point at no DOM cell until it binds again.
      this.root.removeAttribute('aria-activedescendant');
    }
  }

  private scrollRowIndexIntoView(index: number): void {
    const top = index * this.rowHeight;
    const bottom = top + this.rowHeight;
    const viewTop = this.body.scrollTop;
    const viewBottom = viewTop + this.body.clientHeight;
    if (top < viewTop) {
      this.body.scrollTop = top;
    } else if (bottom > viewBottom) {
      this.body.scrollTop = bottom - this.body.clientHeight;
    }
  }

  /** Horizontal scroll only matters in pinned mode (fixed-width content overflows the body). */
  private scrollColumnIntoView(columnId: string): void {
    if (!this.pinned) {
      return;
    }
    const index = this.columnIndexById.get(columnId);
    if (index === undefined) {
      return;
    }
    const target = this.columns[index];
    if (!target || target.pinned) {
      return; // a pinned column is sticky — always on screen, never scroll for it
    }
    // The center column's content-space extent, and the gutters that left/right pinned columns reserve
    // (they float over the center, so a center cell under a gutter is NOT actually visible).
    let left = 0;
    let leftGutter = 0;
    let rightGutter = 0;
    this.columns.forEach((column, i) => {
      const width = this.effectiveWidth(column);
      if (i < index) {
        left += width;
      }
      if (column.pinned === 'left') {
        leftGutter += width;
      } else if (column.pinned === 'right') {
        rightGutter += width;
      }
    });
    const right = left + this.effectiveWidth(target);
    const viewLeft = this.body.scrollLeft + leftGutter;
    const viewRight = this.body.scrollLeft + this.body.clientWidth - rightGutter;
    if (left < viewLeft) {
      this.body.scrollLeft = left - leftGutter;
    } else if (right > viewRight) {
      this.body.scrollLeft = right - this.body.clientWidth + rightGutter;
    }
  }

  private announce(text: string): void {
    if (this.liveRegionEl) {
      this.liveRegionEl.textContent = text;
    }
  }

  /** Return focus to the grid root (after a keyboard edit commit/cancel) so navigation keys keep working. */
  private returnFocusToRoot(): void {
    if (this.keyboardNav) {
      this.root.focus();
    }
  }

  /** Assemble the structured filter from the current per-column filter inputs (clauses ANDed). */
  private collectFilter(): GridFilter {
    const clauses: GridFilterClause[] = [];
    for (const column of this.columns) {
      const input = this.filterInputs.get(column.id);
      const text = input?.value.trim() ?? '';
      if (column.filterKind && text !== '') {
        clauses.push(...parseFilterInput(column.id, column.filterKind, text));
      }
    }
    return { clauses };
  }

  /**
   * Populate the filter inputs from a structured filter (restore on mount, or revert after a rejected
   * filter) WITHOUT emitting a change — the caller owns the committed state.
   */
  setFilter(filter: GridFilter): void {
    // Cancel a pending debounced emit so a stale per-column timer can't overwrite this restored value.
    if (this.filterDebounce !== undefined) {
      clearTimeout(this.filterDebounce);
      this.filterDebounce = undefined;
    }
    const byColumn = new Map<string, GridFilterClause[]>();
    for (const clause of filter.clauses) {
      const list = byColumn.get(clause.column) ?? [];
      list.push(clause);
      byColumn.set(clause.column, list);
    }
    for (const [columnId, input] of this.filterInputs) {
      const value = clausesToInput(byColumn.get(columnId) ?? []);
      input.value = value;
      input.classList.toggle('sc-filter-active', value !== '');
    }
  }

  /** A pin toggle button for one side; pressed when the column is pinned there (click toggles it off). */
  private buildPinToggle(
    descriptor: ColumnDescriptor,
    side: 'left' | 'right',
    glyph: string
  ): HTMLButtonElement {
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'sc-col-pin';
    button.dataset['pin'] = side;
    button.textContent = glyph;
    const active = descriptor.pinned === side;
    // A checkable menu item (re-clicking the active side unpins, so it's a toggle, not a radio). The menu
    // uses roving tabindex, so it starts un-tabbable; `openColumnMenu` makes exactly one item the tab stop.
    button.setAttribute('role', 'menuitemcheckbox');
    button.setAttribute('aria-checked', active ? 'true' : 'false');
    button.setAttribute('aria-label', `Pin ${descriptor.title} ${side}`);
    button.tabIndex = -1;
    if (active) {
      button.classList.add('sc-col-pin-active');
    }
    button.addEventListener('click', () => {
      this.onColumnPinChange?.(descriptor.id, active ? null : side); // toggle: re-clicking the side unpins
      this.closeColumnMenuRestoringFocus(); // a deliberate chooser action keeps keyboard nav alive
    });
    return button;
  }

  /**
   * Open the header column chooser at (x, y): a checklist of all columns toggling hide/show + pinning.
   * Fully keyboard-operable (accessibility Q5, issue #53): a `role=menu` with `menuitemcheckbox` items,
   * roving tabindex, arrow/Home/End navigation, Enter/Space activation, and Escape/Tab to close + return
   * focus to the grid. Focus moves into the menu on open (WAI-ARIA menu pattern) whether opened by the
   * header context-menu or the keyboard (Shift+F10 / the ContextMenu key).
   */
  private openColumnMenu(x: number, y: number): void {
    this.closeColumnMenu();
    if (this.columnMenu.length === 0) {
      return;
    }
    const menu = document.createElement('div');
    menu.className = 'sc-col-menu';
    menu.setAttribute('role', 'menu');
    menu.setAttribute('aria-label', 'Column options');
    menu.style.left = `${String(x)}px`;
    menu.style.top = `${String(y)}px`;
    const items: HTMLElement[] = []; // focusable controls in visual order, for the roving tabindex
    const visibleCount = this.columnMenu.filter((descriptor) => !descriptor.hidden).length;
    for (const descriptor of this.columnMenu) {
      const item = document.createElement('div');
      item.className = 'sc-col-menu-item';
      item.dataset['col'] = descriptor.id;

      // Visibility toggle (checkbox + title). Disabled for the last visible column (hiding it would
      // collapse the header + make the chooser unreachable); a non-clickable label when not wired.
      const label = document.createElement('span');
      label.className = 'sc-col-menu-label';
      label.textContent = `${descriptor.hidden ? '☐' : '☑'} ${descriptor.title}`;
      if (this.onColumnVisibilityChange) {
        label.setAttribute('role', 'menuitemcheckbox');
        label.setAttribute('aria-checked', descriptor.hidden ? 'false' : 'true');
        label.tabIndex = -1;
        if (!descriptor.hidden && visibleCount <= 1) {
          // Focusable but inert, so a keyboard user can see the item exists and why it can't be toggled.
          label.classList.add('sc-col-menu-item-disabled');
          label.setAttribute('aria-disabled', 'true');
          label.setAttribute('title', 'At least one column must remain visible');
        } else {
          label.classList.add('sc-col-menu-clickable');
          label.addEventListener('click', () => {
            this.onColumnVisibilityChange?.(descriptor.id, descriptor.hidden);
            this.closeColumnMenuRestoringFocus(); // a deliberate chooser action keeps keyboard nav alive
          });
        }
        items.push(label);
      }
      item.appendChild(label);

      // Pin toggles (left / right): clicking the already-pinned side unpins; the other side re-pins.
      if (this.onColumnPinChange) {
        const pins = document.createElement('span');
        pins.className = 'sc-col-menu-pins';
        const left = this.buildPinToggle(descriptor, 'left', '⇤');
        const right = this.buildPinToggle(descriptor, 'right', '⇥');
        pins.append(left, right);
        items.push(left, right);
        item.appendChild(pins);
      }
      menu.appendChild(item);
    }

    // Roving tabindex: exactly one item is the tab stop; arrows move focus, Enter/Space activate the
    // focused control (a `click`, which its own handler turns into the visibility/pin change + close).
    let current = 0;
    const focusAt = (index: number): void => {
      if (items.length === 0) {
        return;
      }
      const next = ((index % items.length) + items.length) % items.length;
      items.forEach((el, i) => {
        el.tabIndex = i === next ? 0 : -1;
      });
      current = next;
      items[next]?.focus();
    };
    menu.addEventListener('keydown', (event) => {
      switch (event.key) {
        case 'ArrowDown':
          event.preventDefault();
          focusAt(current + 1);
          break;
        case 'ArrowUp':
          event.preventDefault();
          focusAt(current - 1);
          break;
        case 'Home':
          event.preventDefault();
          focusAt(0);
          break;
        case 'End':
          event.preventDefault();
          focusAt(items.length - 1);
          break;
        case 'Enter':
        case ' ': {
          event.preventDefault();
          const el = items[current];
          if (el && el.getAttribute('aria-disabled') !== 'true') {
            el.click();
          }
          break;
        }
        case 'Tab':
        case 'Escape':
          event.preventDefault();
          this.closeColumnMenuRestoringFocus();
          break;
        default:
          break;
      }
    });

    const onDocMouseDown = (event: MouseEvent): void => {
      if (!menu.contains(event.target as Node)) {
        this.closeColumnMenu();
      }
    };
    // Backup Escape at the document level for the rare case focus is not inside the menu (the menu-level
    // handler covers the normal path, since focus moves into the menu on open).
    const onDocKey = (event: KeyboardEvent): void => {
      if (event.key === 'Escape') {
        this.closeColumnMenuRestoringFocus();
      }
    };
    this.columnMenuCleanup = (): void => {
      document.removeEventListener('mousedown', onDocMouseDown);
      document.removeEventListener('keydown', onDocKey);
    };
    document.addEventListener('mousedown', onDocMouseDown);
    document.addEventListener('keydown', onDocKey);
    document.body.appendChild(menu);
    this.columnMenuEl = menu;
    // Remember what had focus so a keyboard/activation close returns focus there (not to `body`) — the
    // grid root when opened via Shift+F10, which works even on a selection-only grid (issue #53 review).
    this.columnMenuOpener = (document.activeElement as HTMLElement | null) ?? undefined;
    focusAt(0); // move focus into the menu so it is immediately keyboard-operable
  }

  /** Close the chooser and return focus to the element that opened it (fallback: the grid root). */
  private closeColumnMenuRestoringFocus(): void {
    const opener = this.columnMenuOpener;
    this.closeColumnMenu();
    if (opener?.isConnected) {
      opener.focus();
    } else {
      this.returnFocusToRoot();
    }
  }

  private closeColumnMenu(): void {
    if (this.columnMenuEl) {
      this.columnMenuEl.remove();
      this.columnMenuEl = undefined;
    }
    if (this.columnMenuCleanup) {
      this.columnMenuCleanup();
      this.columnMenuCleanup = undefined;
    }
    this.columnMenuOpener = undefined;
  }

  private buildFlatHeader(header: HTMLElement): void {
    for (const column of this.columns) {
      const cell = document.createElement('div');
      cell.className = 'sc-cell';
      cell.dataset['col'] = column.id;
      this.setHeaderLabel(cell, column.title);
      this.layoutCell(cell, column);
      this.wireHeaderCell(cell, column.id);
      this.addReorderDrag(cell, column.id);
      this.addResizeHandle(cell, column.id);
      header.appendChild(cell);
    }
  }

  /**
   * Set a leaf header cell's text via a dedicated `.sc-label` span, so the sort indicator can be
   * rewritten without clobbering the cell's other children (the resize handle).
   */
  private setHeaderLabel(cell: HTMLElement, text: string): void {
    let label = cell.querySelector<HTMLElement>(':scope > .sc-label');
    if (!label) {
      label = document.createElement('span');
      label.className = 'sc-label';
      cell.textContent = '';
      cell.appendChild(label);
    }
    label.textContent = text;
  }

  /** The grid-template-columns track list for the grouped header: px per column (fixed in pinned mode). */
  private gridTemplateColumns(): string {
    return this.columns
      .map((column) =>
        this.pinned
          ? `${String(this.effectiveWidth(column))}px`
          : column.width !== undefined
            ? `${String(column.width)}px`
            : '1fr'
      )
      .join(' ');
  }

  private effectiveWidth(column: GridColumn): number {
    return column.width ?? DEFAULT_COLUMN_WIDTH;
  }

  /**
   * Recompute pinned-column layout from the current columns: whether any column is pinned (→ fixed-width
   * content mode), the total content width, and each pinned column's cumulative sticky offset (left
   * pins measured from the left edge, right pins from the right). Render order is left → centre → right.
   */
  private computePinLayout(): void {
    this.pinnedOffsets.clear();
    this.pinned = this.columns.some((column) => column.pinned !== undefined);
    this.contentWidth = this.columns.reduce((sum, column) => sum + this.effectiveWidth(column), 0);
    if (!this.pinned) {
      return;
    }
    let left = 0;
    for (const column of this.columns) {
      if (column.pinned === 'left') {
        this.pinnedOffsets.set(column.id, { side: 'left', offset: left });
        left += this.effectiveWidth(column);
      }
    }
    let right = 0;
    for (let i = this.columns.length - 1; i >= 0; i -= 1) {
      const column = this.columns[i];
      if (column?.pinned === 'right') {
        this.pinnedOffsets.set(column.id, { side: 'right', offset: right });
        right += this.effectiveWidth(column);
      }
    }
  }

  /** Apply a column's width + alignment to a header/body cell, incl. sticky positioning when pinned. */
  private layoutCell(cell: HTMLElement, column: GridColumn): void {
    if (column.align !== undefined) {
      cell.style.textAlign = column.align;
    }
    if (this.pinned) {
      cell.style.flex = `0 0 ${String(this.effectiveWidth(column))}px`;
      const pin = this.pinnedOffsets.get(column.id);
      if (pin) {
        cell.classList.add('sc-pinned');
        cell.style.position = 'sticky';
        cell.style[pin.side] = `${String(pin.offset)}px`;
      }
    } else if (column.width !== undefined) {
      cell.style.flex = `0 0 ${String(column.width)}px`;
    }
  }

  /** Size the scroller content to the fixed column total in pinned mode (so the body scrolls h-ly). */
  private applyContentWidth(): void {
    if (this.pinned) {
      this.spacer.style.width = `${String(this.contentWidth)}px`;
      this.headerEl.style.overflow = 'hidden';
      // Reserve the vertical-scrollbar gutter on BOTH the body and the (overflow-hidden) header so the
      // right edge — hence right-pinned columns — line up regardless of whether the body scrollbar shows.
      this.body.style.scrollbarGutter = 'stable';
      this.headerEl.style.scrollbarGutter = 'stable';
      if (this.filterRowEl) {
        // The filter row tracks the header: overflow-hidden + the same gutter, scroll-mirrored in onScroll.
        this.filterRowEl.style.overflow = 'hidden';
        this.filterRowEl.style.scrollbarGutter = 'stable';
      }
    } else {
      this.spacer.style.width = '';
      this.headerEl.style.overflow = '';
      this.body.style.scrollbarGutter = '';
      this.headerEl.style.scrollbarGutter = '';
      if (this.filterRowEl) {
        this.filterRowEl.style.overflow = '';
        this.filterRowEl.style.scrollbarGutter = '';
      }
    }
    const widthFor = (row: BoundRow): void => {
      if (this.pinned) {
        row.el.style.right = 'auto';
        row.el.style.width = `${String(this.contentWidth)}px`;
      } else {
        row.el.style.right = '';
        row.el.style.width = '';
      }
    };
    this.bound.forEach(widthFor);
    this.pool.forEach(widthFor);
  }

  /**
   * Render a multi-row header from the column model as a CSS grid: one column track per leaf (px for a
   * fixed width, else `1fr` — matching the flex body so tracks line up), group cells spanning their
   * leaves, and ungrouped/leaf cells placed by leaf index. Leaf cells (id = a column id) are sortable
   * and carry the sort indicator; group cells (id = `group:*`) are labels only.
   */
  private buildGroupedHeader(header: HTMLElement, headerRows: HeaderRow[]): void {
    header.classList.add('sc-grid-header-grouped');
    header.style.display = 'grid';
    header.style.gridTemplateColumns = this.gridTemplateColumns();
    header.style.gridTemplateRows = `repeat(${String(headerRows.length)}, auto)`;

    const columnById = new Map(this.columns.map((column) => [column.id, column]));
    const leafIndex = new Map(this.columns.map((column, index) => [column.id, index + 1]));

    headerRows.forEach((row, rowIndex) => {
      for (const headerCell of row) {
        const cell = document.createElement('div');
        cell.className = 'sc-cell';
        cell.textContent = headerCell.title;
        const start = leafIndex.get(headerCell.leafIds[0] ?? '') ?? 1;
        cell.style.gridColumn = `${String(start)} / span ${String(headerCell.colSpan)}`;
        cell.style.gridRow = `${String(rowIndex + 1)} / span ${String(headerCell.rowSpan)}`;
        // Collision-proof leaf/group test: a leaf cell's id is exactly its single leaf id; a group
        // cell's id (`group:<key>`) never equals its first leaf — so a column literally named
        // `group:g0` is still treated as a sortable leaf, not a group label.
        const isLeaf = headerCell.leafIds.length === 1 && headerCell.leafIds[0] === headerCell.id;
        const column = isLeaf ? columnById.get(headerCell.id) : undefined;
        if (column) {
          cell.dataset['col'] = column.id;
          this.setHeaderLabel(cell, headerCell.title); // leaf label in a span (sort-indicator safe)
          if (column.align !== undefined) {
            cell.style.textAlign = column.align;
          }
          this.applyHeaderSticky(cell, headerCell.leafIds); // pin a grouped leaf cell to its edge
          this.wireHeaderCell(cell, column.id);
          this.addReorderDrag(cell, column.id);
          this.addResizeHandle(cell, column.id);
        } else {
          cell.classList.add('sc-group-cell');
          cell.style.cursor = 'default';
          this.applyHeaderSticky(cell, headerCell.leafIds); // pin a group label whose run is pinned
        }
        header.appendChild(cell);
      }
    });
  }

  /**
   * Pin a grouped-header cell (leaf or group label) to its edge when its column(s) are pinned. The run
   * shares one pin region (groups are split at region boundaries): a left run sticks at its first leaf's
   * offset, a right run at its last leaf's offset (the smallest right offset). No-op when not pinned.
   */
  private applyHeaderSticky(cell: HTMLElement, leafIds: string[]): void {
    const firstPin = this.pinnedOffsets.get(leafIds[0] ?? '');
    if (!firstPin) {
      return;
    }
    const anchorId = firstPin.side === 'left' ? leafIds[0] : leafIds[leafIds.length - 1];
    const pin = this.pinnedOffsets.get(anchorId ?? '');
    if (pin) {
      cell.classList.add('sc-pinned');
      cell.style.position = 'sticky';
      cell.style[pin.side] = `${String(pin.offset)}px`;
    }
  }

  private wireHeaderCell(cell: HTMLElement, columnId: string): void {
    if (this.sortable) {
      cell.addEventListener('click', () => {
        // Swallow the synthetic click that follows a resize drag (its target is the cell, so the
        // handle's stopPropagation can't catch it) rather than toggling the sort.
        if (this.suppressSortClick) {
          this.suppressSortClick = false;
          return;
        }
        this.toggleSort(columnId);
      });
    } else {
      cell.style.cursor = 'default';
    }
    this.headerCells.set(columnId, cell);
  }

  /** Add a drag handle at a leaf header cell's right edge that resizes the column (when enabled). */
  private addResizeHandle(headerCell: HTMLElement, columnId: string): void {
    if (!this.onColumnResize) {
      return;
    }
    headerCell.classList.add('sc-resizable');
    const handle = document.createElement('div');
    handle.className = 'sc-resize-handle';
    handle.addEventListener('mousedown', (event) => {
      event.preventDefault();
      event.stopPropagation(); // don't let the cell mousedown also start a reorder drag
      this.beginResize(columnId, event.clientX);
    });
    // A click on the handle must not bubble to the header cell (which would toggle the sort).
    handle.addEventListener('click', (event) => {
      event.stopPropagation();
    });
    headerCell.appendChild(handle);
  }

  /** Enable header-drag reorder on a leaf cell (when onColumnReorder is provided). */
  private addReorderDrag(headerCell: HTMLElement, columnId: string): void {
    if (!this.onColumnReorder) {
      return;
    }
    headerCell.classList.add('sc-reorderable');
    headerCell.addEventListener('mousedown', (event) => {
      this.beginReorder(columnId, event.clientX);
    });
  }

  /**
   * Drag loop for a header reorder: arm on mousedown, treat it as a reorder only once the pointer
   * actually moves (so a plain click still sorts), and on release emit the new visible order if the
   * drop landed on a different leaf header cell. The grid does not self-reorder — the table view
   * re-resolves the column model and calls {@link setColumns}, so group/hidden/pin invariants hold.
   */
  private beginReorder(columnId: string, startX: number): void {
    this.endReorderDrag(); // defensive
    let moved = false;
    const onMove = (event: MouseEvent): void => {
      if (!moved && Math.abs(event.clientX - startX) > REORDER_THRESHOLD_PX) {
        moved = true;
        this.suppressSortClick = true; // a real drag → swallow the trailing sort click
      }
    };
    const onUp = (event: MouseEvent): void => {
      this.endReorderDrag();
      window.setTimeout(() => {
        this.suppressSortClick = false;
      }, 0);
      if (!moved) {
        return; // a click, not a drag — let it sort
      }
      const target = (event.target as HTMLElement | null)?.closest<HTMLElement>('[data-col]');
      // The drop target must be a HEADER cell of THIS grid — body cells also carry data-col now, and
      // another grid's header is out of scope.
      if (!target || !this.headerEl.contains(target)) {
        return;
      }
      const targetId = target.dataset['col'];
      if (targetId === undefined || targetId === columnId || !this.columnIndexById.has(targetId)) {
        return;
      }
      const fromIndex = this.columnIndexById.get(columnId);
      const targetIndex = this.columnIndexById.get(targetId);
      if (fromIndex === undefined || targetIndex === undefined) {
        return;
      }
      // Reorder only within the same pin region (left/centre/right) — a cross-region drop is a no-op;
      // moving between regions is a (future) pin operation, not a reorder.
      if (this.columns[fromIndex]?.pinned !== this.columns[targetIndex]?.pinned) {
        return;
      }
      // Emit a semantic move on the LOGICAL order: drop AFTER the target when dragging rightward in
      // render order, BEFORE when leftward (so an adjacent drop swaps). Same region ⇒ render-order
      // direction matches logical-order direction.
      this.onColumnReorder?.(columnId, targetId, fromIndex < targetIndex ? 'after' : 'before');
    };
    this.activeReorder = { onMove, onUp };
    document.addEventListener('mousemove', onMove);
    document.addEventListener('mouseup', onUp);
  }

  private endReorderDrag(): void {
    if (this.activeReorder) {
      document.removeEventListener('mousemove', this.activeReorder.onMove);
      document.removeEventListener('mouseup', this.activeReorder.onUp);
      this.activeReorder = undefined;
    }
  }

  /** Drag loop for a column resize: live-update the width on move, persist once on release. */
  private beginResize(columnId: string, startX: number): void {
    const index = this.columnIndexById.get(columnId);
    if (index === undefined) {
      return;
    }
    this.endResizeDrag(); // defensive: end any prior drag before starting a new one
    const headerCell = this.headerCells.get(columnId);
    const startWidth =
      this.columns[index]?.width ?? Math.round(headerCell?.getBoundingClientRect().width ?? 0);

    const onMove = (event: MouseEvent): void => {
      this.suppressSortClick = true; // a real drag → swallow the trailing synthetic sort click
      this.applyColumnWidth(
        index,
        Math.max(MIN_COLUMN_WIDTH, startWidth + (event.clientX - startX))
      );
    };
    const onUp = (): void => {
      this.endResizeDrag();
      // Fallback clear in case no synthetic click follows (e.g. mouseup outside the header cell).
      window.setTimeout(() => {
        this.suppressSortClick = false;
      }, 0);
      const width = this.columns[index]?.width;
      if (width !== undefined) {
        this.onColumnResize?.(columnId, width);
      }
    };
    this.activeResize = { onMove, onUp };
    document.addEventListener('mousemove', onMove);
    document.addEventListener('mouseup', onUp);
  }

  /** Remove the in-flight resize drag's document listeners (on release, on a new drag, or on destroy). */
  private endResizeDrag(): void {
    if (this.activeResize) {
      document.removeEventListener('mousemove', this.activeResize.onMove);
      document.removeEventListener('mouseup', this.activeResize.onUp);
      this.activeResize = undefined;
    }
  }

  /** Apply a column's width live to the header track/cell and every pooled body cell at its index. */
  private applyColumnWidth(index: number, width: number): void {
    const column = this.columns[index];
    if (!column) {
      return;
    }
    column.width = Math.round(width);
    if (this.pinned) {
      // A width change shifts pinned offsets + content width: recompute and re-apply all cell layouts.
      this.relayoutPinned();
      return;
    }
    if (this.headerEl.classList.contains('sc-grid-header-grouped')) {
      this.headerEl.style.gridTemplateColumns = this.gridTemplateColumns();
    } else {
      const headerCell = this.headerCells.get(column.id);
      if (headerCell) {
        headerCell.style.flex = `0 0 ${String(column.width)}px`;
      }
    }
    const apply = (row: BoundRow): void => {
      const cell = row.cells[index];
      if (cell) {
        cell.style.flex = `0 0 ${String(column.width)}px`;
      }
    };
    this.bound.forEach(apply);
    this.pool.forEach(apply);
    this.relayoutFilterRow(); // keep the filter inputs aligned to the resized column
  }

  /** Re-apply the current column widths/pin offsets to the filter-row cells (after a resize/relayout). */
  private relayoutFilterRow(): void {
    if (!this.filterRowEl) {
      return;
    }
    const cells = this.filterRowEl.children;
    this.columns.forEach((column, i) => {
      const cell = cells[i];
      if (cell instanceof HTMLElement) {
        this.layoutCell(cell, column);
      }
    });
  }

  /** Recompute pinned offsets/content width and re-apply layout to every header + body cell. */
  private relayoutPinned(): void {
    this.computePinLayout();
    if (this.headerEl.classList.contains('sc-grid-header-grouped')) {
      this.headerEl.style.gridTemplateColumns = this.gridTemplateColumns();
    }
    for (const [id, cell] of this.headerCells) {
      const column = this.columns[this.columnIndexById.get(id) ?? -1];
      if (column) {
        this.layoutCell(cell, column);
      }
    }
    const apply = (row: BoundRow): void => {
      this.columns.forEach((column, i) => {
        const cell = row.cells[i];
        if (cell) {
          this.layoutCell(cell, column);
        }
      });
    };
    this.bound.forEach(apply);
    this.pool.forEach(apply);
    this.relayoutFilterRow(); // pinned offsets/widths shifted — realign the filter inputs too
    this.applyContentWidth();
  }

  /** Detaches store/timer listeners (call on panel teardown). */
  destroy(): void {
    this.exitCellInteraction({ focusRoot: false }); // the DOM the mode points into is going away
    for (const entry of [...this.bound.values(), ...this.pool]) {
      entry.actions?.dispose();
    }
    this.rowActions?.dispose?.(); // the column's own view-lifetime state, which no cell can release
    this.unsubscribe();
    this.selectionToken += 1; // drop any in-flight off-window RANGE reply that would apply post-teardown
    this.cancelEdit();
    this.endResizeDrag(); // a drag interrupted by teardown must not leak document listeners
    this.endReorderDrag();
    this.endDragSelect();
    this.offVisibility?.();
    this.closeColumnMenu();
    if (this.flashTimer !== undefined) {
      clearTimeout(this.flashTimer);
    }
    if (this.filterDebounce !== undefined) {
      clearTimeout(this.filterDebounce); // a pending filter emit must not fire after teardown
    }
    if (this.searchDebounce !== undefined) {
      clearTimeout(this.searchDebounce);
    }
    if (this.typeaheadTimer !== undefined) {
      clearTimeout(this.typeaheadTimer); // a pending prefix reset must not fire after teardown
    }
  }

  /**
   * Replace the column set and (optionally) header rows + chooser list live — used after a reorder or
   * visibility change re-resolves the column model. Rebuilds the header and re-pools the body rows in
   * the new order; the sort/viewport state and the store subscription persist.
   */
  setColumns(
    columns: GridColumn[],
    headerRows?: HeaderRow[],
    columnMenu?: ColumnDescriptor[]
  ): void {
    this.endResizeDrag();
    this.endReorderDrag();
    this.closeColumnMenu();
    this.cancelEdit(); // the columns/cells are about to be rebuilt — drop any open editor
    // Capture the active filter BEFORE the column swap: collectFilter reads this.columns, so once the new
    // (possibly fewer) columns are in place the values for columns being hidden are no longer reachable.
    const activeFilter = this.filterRowEl ? this.collectFilter() : undefined;
    if (columnMenu) {
      this.columnMenu = columnMenu;
    }
    this.columns = this.withActionColumn(columns);
    this.resolveFormatters();
    this.columnIndexById.clear();
    this.columns.forEach((column, index) => this.columnIndexById.set(column.id, index));
    this.computePinLayout();

    this.headerCells.clear();
    const nextHeader = this.buildHeader(headerRows);
    this.headerEl.replaceWith(nextHeader);
    this.headerEl = nextHeader;
    if (this.sortable) {
      this.renderSortIndicators();
    }

    // Rebuild the per-column filter row to match the new columns, preserving the active filter. Also
    // handle the case where the row was previously absent (every filterable column had been hidden) but a
    // filterable column is now visible again — buildFilterRow returns a row, so re-insert it.
    {
      const nextFilterRow = this.buildFilterRow();
      if (this.filterRowEl) {
        if (nextFilterRow) {
          this.filterRowEl.replaceWith(nextFilterRow);
          this.filterRowEl = nextFilterRow;
        } else {
          this.filterRowEl.remove();
          this.filterRowEl = undefined;
          this.filterInputs.clear();
        }
      } else if (nextFilterRow) {
        // Re-insert after the (new) header so the stack order stays search / header / filter / body.
        this.headerEl.after(nextFilterRow);
        this.filterRowEl = nextFilterRow;
      }
      if (activeFilter && this.filterRowEl) {
        this.setFilter(activeFilter);
      }
    }

    // The body cells differ by column (count/order), so discard every pooled/bound row and rebuild.
    // Their action handles go with them: this is a row-unbind path like the recycle in `render()`, and
    // leaving it out leaked every handle a column change had ever built. Found in the focus design's
    // gate, in code that had already merged.
    this.exitCellInteraction({ focusRoot: true }); // the row holding focus is about to be discarded
    for (const entry of this.bound.values()) {
      entry.actions?.release();
      entry.actions?.dispose();
      entry.el.remove();
    }
    for (const entry of this.pool) {
      entry.actions?.dispose();
      entry.el.remove();
    }
    this.bound.clear();
    this.pool.length = 0;
    this.flashed.clear();
    this.render();
    this.applyContentWidth();
    // A header-row-count change (flat ↔ grouped) changes the body height, hence the visible range —
    // re-emit the viewport so the subscription window matches the new layout.
    this.onScroll();
  }

  private toggleSort(column: string): void {
    if (this.sortColumn === column) {
      this.sortDir = this.sortDir === 'asc' ? 'desc' : 'asc';
    } else {
      this.sortColumn = column;
      this.sortDir = 'asc';
    }
    this.renderSortIndicators();
    this.onSort?.(column, this.sortDir);
  }

  private renderSortIndicators(): void {
    for (const [id, cell] of this.headerCells) {
      const base = this.columns.find((c) => c.id === id)?.title ?? id;
      this.setHeaderLabel(
        cell,
        id === this.sortColumn ? `${base} ${this.sortDir === 'asc' ? '▲' : '▼'}` : base
      );
    }
  }

  private onScroll(): void {
    this.cancelEdit(); // scrolling cancels an open editor (the cell may recycle); never commits
    // Mirror horizontal scroll onto the (overflow-hidden) header + filter row so pinned/centre columns
    // track the body — before the vertical-range early-return, since a pure h-scroll changes neither.
    if (this.pinned) {
      this.headerEl.scrollLeft = this.body.scrollLeft;
      if (this.filterRowEl) {
        this.filterRowEl.scrollLeft = this.body.scrollLeft;
      }
    }
    this.emitViewport();
  }

  /**
   * Recompute the viewport window from scroll + panel height and emit it when it changed. Called on
   * scroll AND on every data change ({@link render}) — a small table (e.g. a freshly-loaded or
   * just-expanded tree) never scrolls, so without the render-time recompute the window would stay
   * clamped to the row count at first paint (total 0 ⇒ a single-row window) and rows beyond it (a
   * sibling, or a newly-expanded subtree) would never enter the server window. Emitting nothing while
   * total is 0 leaves the SUBSCRIBE's initial viewport in force until the first rows arrive.
   */
  private emitViewport(): void {
    if (this.store.total() === 0) {
      return;
    }
    const range = computeRange(
      this.body.scrollTop,
      this.body.clientHeight,
      this.rowHeight,
      this.overscan,
      this.store.total()
    );
    if (range.first === this.lastRange.first && range.last === this.lastRange.last) {
      return;
    }
    this.lastRange = range;
    this.onViewport?.(range.first, range.last);
  }

  /** Whether the panel is visible (always true when no visibility signal was provided). */
  private isVisible(): boolean {
    return this.visibility === undefined || this.visibility.visible;
  }

  private render(): void {
    const total = this.store.total();
    this.spacer.style.height = `${String(total * this.rowHeight)}px`;

    const rows = this.store.rows();
    const present = new Set<string>();
    for (const row of rows) {
      present.add(row.key);
    }
    // Recycle rows that left the window.
    for (const [key, entry] of this.bound) {
      if (!present.has(key)) {
        if (this.activeEditor?.rowKey === key) {
          this.cancelEdit(); // the edited row scrolled out of the window — cancel, don't commit
        }
        entry.el.style.display = 'none';
        // Clear the key so a pooled (hidden) row no longer matches a `[data-key=…]` lookup — otherwise a
        // departed/collapsed row keeps matching by key (it's just display:none) until the slot is reused.
        delete entry.el.dataset['key'];
        // ...and its POSITION, for the same reason and with the same consequence (#166). A pooled row
        // is bound to nothing, so it has no row index; leaving one behind means the grid advertises
        // `aria-rowindex` 19..50 on rows that hold whatever data they last displayed. It is invisible
        // (`display:none` also keeps it out of the accessibility tree), which is precisely why it
        // survived: only a query notices. `aria-rowindex` is the one honest way to ask for a row by
        // VISUAL position — DOM order is pool-recycle order — so every such query silently mixed live
        // rows with retired ones. That is what made `processes.spec.ts`'s sort assertion fail a
        // quarter of the time, on rows the user cannot see.
        entry.el.removeAttribute('aria-rowindex');
        // Drop quick-search + focus marks so a pooled row carries no stale class (derived-state invariant)
        // — and the cell's IDENTITY with them. `cellDomId` mints an id per (rowKey, columnId), so a
        // retired cell holds the id of the key it last showed. The pool is LIFO, so that key can
        // re-enter on a DIFFERENT element and the document then contains the id twice: every id lookup
        // resolves to whichever comes first in DOM order, which may be the hidden one. That matters
        // because `aria-activedescendant` addresses the focused cell BY ID — the focus ring can end up
        // naming a cell that is not on screen. `aria-colindex` goes for the same reason `aria-rowindex`
        // does; both are restored by bind and update whenever keyboard navigation is on.
        for (const cell of entry.cells) {
          cell.classList.remove('sc-qs-match', 'sc-qs-current', 'sc-focus');
          cell.removeAttribute('id');
          cell.removeAttribute('aria-colindex');
          // The rest of the per-cell surface, so "a pooled row exposes no per-row state" is the whole
          // truth rather than most of it: the pending/rejected marks and their `title` (through the
          // helper that owns them, so the class names live in one place), and a flash mid-animation.
          // None of it is lost — `cellStates` is keyed by (rowKey, columnId), NOT by the pooled cell,
          // precisely so a row can be re-bound and get its state back.
          cell.classList.remove('sc-flash-up', 'sc-flash-down');
          this.flashed.delete(cell);
          this.applyCellState(cell, undefined);
        }
        entry.el.classList.remove('sc-selected'); // row-level selection mark — also derived
        // ...and its ARIA twin, which the class removal above had been leaving behind. `applySelection`
        // only ever walks the BOUND rows, so nothing else clears it: a selected row that scrolled out
        // kept `aria-selected="true"` forever, and `[aria-selected="true"]` matched rows that are no
        // longer selected, no longer displayed, and no longer that row. Exactly the `aria-rowindex`
        // defect above, found by looking for its siblings rather than waiting for it to be reported.
        entry.el.removeAttribute('aria-selected');
        // The same DOM is about to be reused for a DIFFERENT key, so every per-row trace has to go —
        // a control that keeps its old state is the likeliest defect in this design.
        if (this.cellInteraction?.rowKey === key) {
          // The general case, reached by every store-driven disappearance — a scroll, a filter or sort
          // change, an ancestor collapsing, a resnapshot, a delete delta. DOM focus is inside a row
          // about to be re-bound to a different key, so the mode ends here (grid.md), exactly as the
          // editor cancels for the same reason a few lines above.
          this.exitCellInteraction({ focusRoot: true });
        }
        entry.actions?.release();
        this.pool.push(entry);
        this.bound.delete(key);
      }
    }
    // Bind/update visible rows.
    for (const row of rows) {
      const existing = this.bound.get(row.key);
      if (existing) {
        this.updateRow(existing, row);
      } else {
        this.bound.set(row.key, this.bindRow(row));
      }
    }
    this.scheduleFlashClear();
    // Re-derive quick-search highlights from the (now-bound) loaded rows. A passive DELTA can change
    // which rows/values match, but it must never auto-scroll — only explicit navigation does that. Skip
    // the per-render scan entirely when the bar is open but empty (the idle case) — nothing to highlight.
    if (this.quickSearchOpen && this.quickSearchQuery.trim() !== '') {
      this.reconcileQuickMatches({ scroll: false });
    }
    if (this.keyboardNav) {
      this.root.setAttribute('aria-rowcount', String(total));
      this.root.setAttribute('aria-colcount', String(this.columns.length));
      this.resolvePendingFocus(); // a scrolled-to target row may have just loaded
      this.applyFocusRing(); // re-derive the focus ring + aria-activedescendant after the rebind
    }
    this.applySelection(); // re-derive the sc-selected class on the (re)bound rows (no-op when 'none')
    // The row count may have grown/shrunk (seed, expand/collapse); re-emit the viewport so the server
    // window covers the panel's visible capacity rather than staying clamped to the first-paint count.
    this.emitViewport();
  }

  /**
   * Paint the expander column for a tree row: a depth indent, a caret (▾ expanded / ▸ collapsed for a
   * node with children; a blank fixed-width spacer for a leaf, so labels stay aligned), then the value.
   * The caret glyph follows {@link expandedKeys}; the row data carries no expansion state.
   */
  private paintTreeCell(
    cell: HTMLElement,
    columnId: string,
    value: FieldVal | undefined,
    rowKey: string,
    depth: number,
    hasChildren: boolean
  ): void {
    cell.textContent = '';
    cell.style.paddingLeft = `${String(CELL_PAD_PX + depth * TREE_INDENT_PX)}px`;
    const caret = document.createElement('span');
    caret.className = 'sc-caret';
    if (hasChildren) {
      caret.classList.add('sc-caret-toggle');
      caret.textContent = this.expandedKeys.has(rowKey) ? '▾' : '▸';
    }
    const label = document.createElement('span');
    label.className = 'sc-tree-label';
    // The column is passed rather than assumed to be `columns[0]`: it IS the first column today,
    // and a formatter looked up by position is one that silently formats the wrong column the day a
    // tree renders its expander anywhere else.
    label.textContent = this.formatterFor(columnId).text(value);
    cell.append(caret, label);
  }

  /**
   * Replace the expanded-key set and repoint the carets of currently-bound rows (the row data is
   * unchanged — only the glyph flips). Called by the table view right after a toggle, so the caret
   * responds immediately while the membership delta (children entering/leaving) streams in.
   */
  /**
   * Change the row-flash duration live (ADR-0028 §5): a panel-scope setting the table view watches.
   *
   * Applies to the NEXT flash batch, not one already in flight — {@link scheduleFlashClear} captures
   * the duration when it arms its timer. Re-arming a running timer would make a slider drag fight the
   * animation it is adjusting, and the next batch is a tick away on any live table.
   */
  setFlashDurationMs(ms: number | undefined): void {
    // `undefined` restores the built-in default rather than being stored: the setter is driven by a
    // settings watcher, and a live metadata update that REMOVES the declaration resolves the id to
    // `undefined`. Passing that through would leave `setTimeout(…, undefined)` — a 0 ms flash — and the
    // default belongs here, next to the constructor's, rather than duplicated in every caller.
    this.flashDurationMs = ms ?? DEFAULT_FLASH_DURATION_MS;
  }

  /**
   * Show or hide the quick-search bar live (ADR-0028 §5): a panel-scope setting the table view watches.
   *
   * Structural, unlike the flash duration. The bar is built once into the root's child stack and is
   * deliberately always present at a FIXED height so opening it never changes the body height — which
   * means adding or removing it does, so the server viewport window has to be re-emitted (
   * {@link emitViewport} measures `clientHeight` live).
   *
   * Disabling clears any active find first: leaving a query filtering + highlighting rows with the
   * only control for it gone is worse than not offering the toggle. It does NOT call
   * {@link closeQuickSearch}, which focuses the grid root — this toggle comes from a control in the
   * panel settings popover, and stealing focus from the switch the user just flipped is its own bug.
   *
   * The Cmd/Ctrl+F handler needs no change: it re-reads the flag at event time.
   */
  setQuickSearch(enabled: boolean): void {
    if (enabled === this.quickSearchEnabled) {
      return;
    }
    this.quickSearchEnabled = enabled;
    if (enabled) {
      this.ensureFindChord();
      const bar = this.buildQuickSearchBar();
      if (bar) {
        this.root.prepend(bar); // first in the stack, as at construction
      }
    } else {
      this.quickSearchOpen = false;
      this.quickSearchQuery = '';
      this.quickCurrent = undefined;
      this.quickMatches = [];
      this.clearQuickHighlights();
      this.quickSearchBarEl?.remove();
      this.quickSearchBarEl = undefined;
      this.quickSearchInputEl = undefined;
      this.quickSearchCountEl = undefined;
      this.quickSearchPrevBtn = undefined;
      this.quickSearchNextBtn = undefined;
    }
    // The body just grew or shrank by the bar's height: re-measure so the server window matches what
    // is actually visible.
    this.emitViewport();
  }

  setExpandedKeys(keys: string[]): void {
    this.expandedKeys = new Set(keys);
    if (!this.hierarchical) {
      return;
    }
    for (const [rowKey, entry] of this.bound) {
      const caret = entry.cells[0]?.querySelector<HTMLElement>('.sc-caret-toggle');
      if (caret) {
        caret.textContent = this.expandedKeys.has(rowKey) ? '▾' : '▸';
      }
    }
  }

  private bindRow(row: PanelRow): BoundRow {
    const entry = this.pool.pop() ?? this.createRow();
    entry.el.style.display = 'flex';
    entry.el.style.transform = `translateY(${String(row.index * this.rowHeight)}px)`;
    // Re-apply height here (not only at element creation): a pooled row reused after a density change
    // would otherwise keep its stale height (refreshDensity changes rowHeight + re-renders).
    entry.el.style.height = `${String(this.rowHeight)}px`;
    entry.el.dataset['key'] = row.key;
    if (this.keyboardNav) {
      entry.el.setAttribute('aria-rowindex', String(row.index + 1)); // 1-based virtual position (a11y)
    }
    entry.rendered = {};
    entry.actions?.update(row);
    const states = this.cellStates.get(row.key);
    const tree = this.hierarchical ? treeMeta(row) : undefined;
    this.columns.forEach((column, i) => {
      const cell = entry.cells[i];
      if (column.id === ROW_ACTION_COLUMN_ID) {
        // Skip the VALUE write (it rewrites textContent, which would erase the controls) — but not the
        // cell's ARIA identity. `applyFocusRing` points `aria-activedescendant` at a cell id, so an
        // action cell without one is a focus target that announces nothing. Found in the focus design's
        // gate, in code that had already merged.
        if (cell && this.keyboardNav) {
          cell.id = this.cellDomId(row.key, column.id);
          cell.setAttribute('aria-colindex', String(i + 1));
        }
        return;
      }
      const value = row.fields[column.id];
      if (cell) {
        if (i === 0 && tree) {
          this.paintTreeCell(cell, column.id, value, row.key, tree.depth, tree.hasChildren);
        } else {
          cell.textContent = this.formatterFor(column.id).text(value);
        }
        // A pooled cell may carry a stale flash/edit/quick-match/focus state from its previous key —
        // clear on rebind, then re-apply this row's keyed pending/rejected state (it follows the data,
        // not the element). Quick-match + focus classes are re-derived by the post-render reconcile.
        cell.classList.remove(
          'sc-flash-up',
          'sc-flash-down',
          'sc-qs-match',
          'sc-qs-current',
          'sc-focus'
        );
        if (this.keyboardNav) {
          cell.id = this.cellDomId(row.key, column.id); // safe, injective id for aria-activedescendant
          cell.setAttribute('aria-colindex', String(i + 1));
        }
        this.flashed.delete(cell);
        this.applyCellState(cell, states?.get(column.id));
      }
      entry.rendered[column.id] = value;
    });
    if (tree) {
      entry.rendered[DEPTH_FIELD] = tree.depth;
      entry.rendered[HAS_CHILDREN_FIELD] = tree.hasChildren;
    }
    return entry;
  }

  private updateRow(entry: BoundRow, row: PanelRow): void {
    entry.el.style.transform = `translateY(${String(row.index * this.rowHeight)}px)`;
    // Keep the height current so a live density change (refreshDensity → render) resizes bound rows too.
    entry.el.style.height = `${String(this.rowHeight)}px`;
    if (this.keyboardNav) {
      entry.el.setAttribute('aria-rowindex', String(row.index + 1)); // a re-sort changes the row's index
    }
    // Tree expander column: re-paint when the value OR the depth/hasChildren meta changes (a re-parent
    // or a leaf gaining children arrives as a field patch, not a column change), preserving the caret.
    const tree = this.hierarchical ? treeMeta(row) : undefined;
    // Refresh the inline affordances on every update, not only on bind: a data-backed control reads
    // the row's CURRENT values, and a delta that changes them arrives here.
    entry.actions?.update(row);
    // ...and the refresh can invalidate the mode itself: a guard may have just hidden or disabled the
    // very affordance holding focus. Re-roving settles that (or exits), and without it a control that
    // became hidden keeps `tabIndex = 0` and reappears tabbable.
    if (this.cellInteraction?.rowKey === row.key) {
      this.roveCellInteraction(this.cellInteraction.actionId);
    }
    this.columns.forEach((column, i) => {
      if (column.id === ROW_ACTION_COLUMN_ID) {
        return; // the value path rewrites textContent, which would erase the controls
      }
      const next = row.fields[column.id];
      const prev = entry.rendered[column.id];
      const cell = entry.cells[i];
      if (!cell) {
        return;
      }
      if (i === 0 && tree) {
        const metaChanged =
          tree.depth !== entry.rendered[DEPTH_FIELD] ||
          tree.hasChildren !== entry.rendered[HAS_CHILDREN_FIELD];
        if (next !== prev || metaChanged) {
          if (this.activeEditor?.rowKey === row.key && this.activeEditor.columnId === column.id) {
            this.cancelEdit();
          }
          this.paintTreeCell(cell, column.id, next, row.key, tree.depth, tree.hasChildren);
          if (next !== prev) {
            if (
              this.keyboardNav &&
              this.focusCell?.rowKey === row.key &&
              this.focusCell.columnId === column.id
            ) {
              // The announcement is what the user PERCEIVES, so it is the formatted text (Q5).
              this.announce(`${column.title}: ${this.formatterFor(column.id).text(next)}`);
            }
            if (this.cellStates.get(row.key)?.get(column.id)?.kind === 'rejected') {
              this.setCellState(row.key, column.id, null); // an authoritative DELTA clears a reject mark
            }
            if (column.flashOnChange) {
              this.flashCell(cell, prev, next);
            }
          }
        }
        entry.rendered[column.id] = next;
        entry.rendered[DEPTH_FIELD] = tree.depth;
        entry.rendered[HAS_CHILDREN_FIELD] = tree.hasChildren;
        return;
      }
      if (next === prev) {
        return;
      }
      // An authoritative DELTA on this cell supersedes an in-progress edit. Cancel an editor open on it
      // BEFORE rewriting textContent — replacing the text removes the input child, and that removal's
      // blur would otherwise commit; cancelling first (done-guarded) makes the trailing blur a no-op.
      if (this.activeEditor?.rowKey === row.key && this.activeEditor.columnId === column.id) {
        this.cancelEdit();
      }
      cell.textContent = this.formatterFor(column.id).text(next);
      if (
        this.keyboardNav &&
        this.focusCell?.rowKey === row.key &&
        this.focusCell.columnId === column.id
      ) {
        // Announce a streaming change to the *focused* cell (Q5): aria-activedescendant covers movement,
        // this covers the value updating under a stationary focus.
        this.announce(`${column.title}: ${this.formatterFor(column.id).text(next)}`);
      }
      if (this.cellStates.get(row.key)?.get(column.id)?.kind === 'rejected') {
        this.setCellState(row.key, column.id, null); // a DELTA clears a prior rejected mark
      }
      if (column.flashOnChange) {
        const dir = flashDirection(prev, next);
        if (dir) {
          cell.classList.remove('sc-flash-up', 'sc-flash-down');
          cell.classList.add(dir === 'up' ? 'sc-flash-up' : 'sc-flash-down');
          this.flashed.add(cell);
        }
      }
      // Keep `rendered` in sync with what's displayed, including fields that went absent — else a
      // field that disappears then returns with the same value would short-circuit and stay blank.
      entry.rendered[column.id] = next;
    });
  }

  /** Flash a cell up/down for a numeric change (shared by the tree expander + plain cell paths). */
  private flashCell(
    cell: HTMLElement,
    prev: FieldVal | undefined,
    next: FieldVal | undefined
  ): void {
    const dir = flashDirection(prev, next);
    if (dir) {
      cell.classList.remove('sc-flash-up', 'sc-flash-down');
      cell.classList.add(dir === 'up' ? 'sc-flash-up' : 'sc-flash-down');
      this.flashed.add(cell);
    }
  }

  private createRow(): BoundRow {
    const el = document.createElement('div');
    el.className = 'sc-row';
    el.setAttribute('role', 'row');
    el.style.height = `${String(this.rowHeight)}px`;
    if (this.pinned) {
      // Content-width row so it can overflow the body and scroll horizontally with the pinned cells.
      el.style.right = 'auto';
      el.style.width = `${String(this.contentWidth)}px`;
    }
    let actions: RowActionCellHandle | undefined;
    const cells: HTMLElement[] = this.columns.map((column) => {
      const cell = document.createElement('div');
      cell.className = 'sc-cell';
      cell.dataset['col'] = column.id; // for the edit double-click target + keyed cell-state lookups
      cell.setAttribute('role', 'gridcell');
      this.layoutCell(cell, column);
      if (column.id === ROW_ACTION_COLUMN_ID && this.rowActions) {
        cell.classList.add('sc-row-actions');
        // Every row gesture the grid binds would otherwise fire underneath a button press: `mousedown`
        // drives selection and drag-select, `click` drives row activation, `dblclick` opens the inline
        // editor, and `contextmenu` opens the row menu. The action cell suppresses all four — the same
        // carve-out the editor and the tree expander already have in the mousedown guard.
        for (const gesture of ['mousedown', 'click', 'dblclick', 'contextmenu'] as const) {
          cell.addEventListener(gesture, (event) => {
            event.stopPropagation();
          });
        }
        // A click focuses the button natively (mousedown is stopped, not prevented — the focus move is
        // wanted), and the design says the keyboard then continues from where the mouse left off. That
        // only holds if the MODE is entered too: without it `cellInteraction` stays unset, the root
        // keeps its tab stop, and arrows/Escape from the focused button do nothing.
        cell.addEventListener('focusin', (event) => {
          // The row element carries the live key; the cell outlives any one row, so it is read here
          // rather than captured.
          const key = cell.closest<HTMLElement>('.sc-row')?.dataset['key'];
          const target = event.target;
          if (key === undefined || !(target instanceof HTMLElement)) {
            return;
          }
          const affordance = this.bound
            .get(key)
            ?.actions?.controls()
            .find((candidate) => candidate.el === target);
          if (affordance && this.cellInteraction?.actionId !== affordance.id) {
            this.enterCellInteraction(key, affordance.id);
          }
        });
        actions = this.rowActions.create(cell);
      }
      el.appendChild(cell);
      return cell;
    });
    this.spacer.appendChild(el);
    return { el, cells, rendered: {}, ...(actions ? { actions } : {}) };
  }

  // ── Inline editing ──────────────────────────────────────────────────────────────────────────────

  private isColumnEditable(columnId: string): boolean {
    return this.columns[this.columnIndexById.get(columnId) ?? -1]?.editable === true;
  }

  /** Resolve one formatter per column. Called ONLY where the column set is assigned. */
  private resolveFormatters(): void {
    this.formatters.clear();
    for (const column of this.columns) {
      this.formatters.set(column.id, resolveFormatter(column.type, column.format));
    }
  }

  /** This column's formatter, or the string identity for one the grid was never told the type of. */
  private formatterFor(columnId: string): ColumnFormatter {
    return this.formatters.get(columnId) ?? UNTYPED;
  }

  /**
   * The caller's columns plus the framework's action column, when one is configured.
   *
   * Applied at BOTH assignment sites (construction and {@link setColumns}) so the column cannot be lost
   * by a caller re-resolving its own columns — the grid owns it, which is also why the column chooser,
   * built from the caller's `columnMenu`, never sees it.
   */
  private withActionColumn(columns: GridColumn[]): GridColumn[] {
    if (!this.rowActions) {
      return columns;
    }
    return [
      ...columns,
      {
        id: ROW_ACTION_COLUMN_ID,
        title: '',
        width: this.rowActions.width,
        pinned: this.rowActions.pinned ?? 'right',
      },
    ];
  }

  // ── Cell interaction (inline row affordances) ───────────────────────────────────────────────────

  /** The affordances of the currently bound cell for `rowKey`, or [] when it is not bound. */
  private affordancesFor(rowKey: string): RowAffordance[] {
    return this.bound.get(rowKey)?.actions?.controls() ?? [];
  }

  /**
   * Enter cell-interaction mode on the action cell of `rowKey`, focusing `actionId` (or the first
   * ENABLED affordance). Returns whether the mode was entered — a cell whose affordances are all
   * disabled has nothing to focus, and entering would strand the user in a mode with no way to act.
   */
  private enterCellInteraction(rowKey: string, actionId?: string): boolean {
    const affordances = this.affordancesFor(rowKey).filter((a) => a.enabled);
    const target = affordances.find((a) => a.id === actionId) ?? affordances[0];
    if (!target) {
      return false;
    }
    // Virtual focus follows the pointer into the cell: the action cell stops the root's `mousedown`
    // handler, so without this Escape would restore navigation to whatever cell was active BEFORE the
    // click — or to the first cell if none was. The mode and the cell it belongs to have to agree.
    if (this.keyboardNav) {
      this.setFocusCell({ rowKey, columnId: ROW_ACTION_COLUMN_ID }, { scroll: false });
    }
    this.cellInteraction = { rowKey, actionId: target.id };
    // The root stops describing where focus is, and stops being a tab stop: with both it and the
    // active affordance at 0, Shift+Tab would land back on the root instead of leaving the grid.
    this.root.removeAttribute('aria-activedescendant');
    this.root.tabIndex = -1;
    this.roveCellInteraction(target.id);
    return true;
  }

  /** Make `actionId` the cell's single tab stop and focus it. */
  private roveCellInteraction(actionId: string): void {
    const mode = this.cellInteraction;
    if (!mode) {
      return;
    }
    let focused: HTMLElement | undefined;
    for (const affordance of this.affordancesFor(mode.rowKey)) {
      const active = affordance.id === actionId && affordance.enabled;
      affordance.el.tabIndex = active ? 0 : -1;
      if (active) {
        focused = affordance.el;
      }
    }
    if (!focused) {
      this.exitCellInteraction({ focusRoot: true });
      return;
    }
    this.cellInteraction = { rowKey: mode.rowKey, actionId };
    focused.focus();
  }

  /**
   * Leave cell-interaction mode.
   *
   * Order matters: the mode is cleared and the root's attributes restored BEFORE `root.focus()`, or
   * the `focusout` that focus move itself provokes re-enters an exit that has not finished.
   *
   * `focusRoot: false` is the **Tab** path — the browser's default move must happen while the root is
   * still untabbable, so restoration is left to {@link handleGridFocusOut}.
   */
  private exitCellInteraction(opts: { focusRoot: boolean }): void {
    const mode = this.cellInteraction;
    if (!mode) {
      return;
    }
    for (const affordance of this.affordancesFor(mode.rowKey)) {
      affordance.el.tabIndex = -1;
    }
    this.cellInteraction = undefined;
    if (opts.focusRoot) {
      this.restoreRootTabStop();
      this.root.focus();
      this.applyFocusRing();
    }
  }

  /** Put the root back in the tab sequence and let it describe the active cell again. */
  private restoreRootTabStop(): void {
    // Mirrors the construction-time gate exactly: the root is only ever a tab stop when one of these
    // is on, so restoring unconditionally would make a grid tabbable that never was.
    if (this.keyboardNav || this.quickSearchEnabled || this.selectionMode !== 'none') {
      this.root.tabIndex = 0;
    }
    // And restore what the root SAYS, not only whether it is reachable. Tabbing back in re-focuses the
    // root, whose focus handler returns early when a `focusCell` already exists — so a missing
    // activedescendant would stay missing and the grid would announce nothing.
    this.applyFocusRing();
  }

  /**
   * Restore the root's tab stop once focus has genuinely left the action cell.
   *
   * The predicate is leaving the CELL, not the grid: Shift+Tab from an affordance lands in the filter,
   * search or quick-search controls, which are *inside* the root — "left the grid" would never fire and
   * the root would stay untabbable. Moves between affordances of the same cell are the roving mechanism
   * working, and `relatedTarget === root` means a forced exit already restored everything.
   */
  private handleGridFocusOut(event: FocusEvent): void {
    const mode = this.cellInteraction;
    if (!mode) {
      return;
    }
    const next = event.relatedTarget;
    const cell = this.cellElement(mode.rowKey, ROW_ACTION_COLUMN_ID);
    if (next instanceof Node && cell?.contains(next)) {
      return; // roving within the cell
    }
    this.exitCellInteraction({ focusRoot: false });
    this.restoreRootTabStop();
  }

  /** Arrow/Enter/Escape handling while DOM focus is on an affordance. */
  private handleCellInteractionKey(event: KeyboardEvent): void {
    const mode = this.cellInteraction;
    if (!mode) {
      return;
    }
    const enabled = this.affordancesFor(mode.rowKey).filter((a) => a.enabled);
    const at = enabled.findIndex((a) => a.id === mode.actionId);
    switch (event.key) {
      case 'ArrowRight':
      case 'ArrowDown': {
        event.preventDefault();
        const next = enabled[(at + 1) % Math.max(1, enabled.length)];
        if (next) {
          this.roveCellInteraction(next.id);
        }
        break;
      }
      case 'ArrowLeft':
      case 'ArrowUp': {
        event.preventDefault();
        const prev = enabled[(at - 1 + enabled.length) % Math.max(1, enabled.length)];
        if (prev) {
          this.roveCellInteraction(prev.id);
        }
        break;
      }
      case 'Escape':
        event.preventDefault();
        this.exitCellInteraction({ focusRoot: true });
        break;
      case 'Tab':
        // Deliberately does NOTHING here — not even clearing the mode. The browser's default move is
        // what takes focus out, it must happen while the root is still untabbable, and `focusout` then
        // performs the whole exit. Clearing synchronously left `handleGridFocusOut` with no mode to act
        // on, so the root stayed untabbable forever; the test for this caught it.
        break;
      default:
        break;
    }
  }

  /** The live cell element for (rowKey, columnId), or undefined when the row isn't currently bound. */
  private cellElement(rowKey: string, columnId: string): HTMLElement | undefined {
    const index = this.columnIndexById.get(columnId);
    if (index === undefined) {
      return undefined;
    }
    return this.bound.get(rowKey)?.cells[index];
  }

  /**
   * Open the inline editor over a cell. A pending cell does not reopen; any other open editor is
   * cancelled first. The editor overlays the cell (no optimistic mutation of the displayed value);
   * Enter/blur commits, Escape cancels, and forced closes (scroll/recycle/teardown) cancel.
   */
  private beginEdit(rowKey: string, columnId: string): void {
    if (this.cellStates.get(rowKey)?.get(columnId)?.kind === 'pending') {
      return; // an in-flight cell can't be re-edited until it settles
    }
    this.activeEditor?.close(false);
    const cell = this.cellElement(rowKey, columnId);
    if (!cell) {
      return;
    }
    const input = document.createElement('input');
    input.className = 'sc-cell-editor';
    // Seed from the value only. In a tree expander cell that's the `.sc-tree-label` span (so the caret
    // glyph + indent are never folded into the edited text); a plain cell's textContent is the value.
    const label = cell.querySelector<HTMLElement>(':scope > .sc-tree-label');
    input.value = label ? label.textContent : cell.textContent;
    // Anchor the absolutely-positioned overlay to the cell. A pinned cell is already positioned
    // (position:sticky) so leave it alone; only a static cell needs an explicit relative.
    const previousPosition = cell.style.position;
    if (previousPosition === '') {
      cell.style.position = 'relative';
    }
    cell.classList.add('sc-editing');

    let done = false;
    const close = (commit: boolean): void => {
      if (done) {
        return; // guard the blur that fires when we remove the input during an Enter/forced close
      }
      done = true;
      const value = input.value;
      input.remove();
      cell.classList.remove('sc-editing');
      cell.style.position = previousPosition;
      this.activeEditor = undefined;
      if (commit) {
        this.onCellEdit?.(rowKey, columnId, value);
      }
    };
    input.addEventListener('keydown', (event) => {
      if (event.key === 'Enter') {
        event.preventDefault();
        close(true);
        this.returnFocusToRoot(); // keyboard commit → keep keys flowing (not on a blur-driven close)
      } else if (event.key === 'Escape') {
        event.preventDefault();
        close(false);
        this.returnFocusToRoot();
      }
    });
    input.addEventListener('blur', () => {
      close(true);
    });
    cell.appendChild(input);
    // preventScroll: focusing the input must not scroll the body (which would fire onScroll and
    // immediately cancel the editor we're opening).
    input.focus({ preventScroll: true });
    input.select();
    this.activeEditor = { rowKey, columnId, close };
  }

  /** Force-cancel any open editor (scroll, recycle, column rebuild, teardown) without committing. */
  private cancelEdit(): void {
    this.activeEditor?.close(false);
  }

  /**
   * Set (or clear with {@code state === null}) a cell's presentation state, keyed by data so it
   * survives row recycling. The table view drives this: `pending` on submit, `null` on result,
   * `rejected` (with a message) on reject/timeout.
   */
  setCellState(
    rowKey: string,
    columnId: string,
    state: 'pending' | 'rejected' | null,
    message?: string
  ): void {
    let row = this.cellStates.get(rowKey);
    if (state === null) {
      row?.delete(columnId);
      if (row && row.size === 0) {
        this.cellStates.delete(rowKey);
      }
    } else {
      if (!row) {
        row = new Map();
        this.cellStates.set(rowKey, row);
      }
      row.set(columnId, message === undefined ? { kind: state } : { kind: state, message });
    }
    const cell = this.cellElement(rowKey, columnId);
    if (cell) {
      this.applyCellState(cell, this.cellStates.get(rowKey)?.get(columnId));
    }
  }

  private applyCellState(
    cell: HTMLElement,
    state: { kind: 'pending' | 'rejected'; message?: string } | undefined
  ): void {
    cell.classList.remove('sc-pending', 'sc-rejected');
    if (state) {
      cell.classList.add(state.kind === 'pending' ? 'sc-pending' : 'sc-rejected');
      if (state.message !== undefined) {
        cell.setAttribute('title', state.message);
      } else {
        cell.removeAttribute('title');
      }
    } else {
      cell.removeAttribute('title');
    }
  }

  private scheduleFlashClear(): void {
    if (this.flashed.size === 0 || this.flashTimer !== undefined) {
      return;
    }
    // One shared timer clears the whole flash batch — no per-cell timers.
    this.flashTimer = setTimeout(() => {
      for (const cell of this.flashed) {
        cell.classList.remove('sc-flash-up', 'sc-flash-down');
      }
      this.flashed.clear();
      this.flashTimer = undefined;
    }, this.flashDurationMs);
  }
}
