/**
 * GridViewState — a table panel's persisted USER overlay (grid.md), distinct from the metadata
 * {@link TableViewConfig} default. It rides in the workspace envelope via the panel host and is
 * reconciled against the live schema by {@link resolveColumnModel}. Every field is optional at the
 * persistence boundary (a document may predate a field, or omit untouched ones); the column-state
 * owner writes the whole object back, since the host's setViewState replaces rather than merges.
 */
import { parseGridFilter, type GridFilter } from './grid-filter.js';
import type { GridSortSpec } from './table-config.js';

export interface GridViewState {
  /** User column order (ids). Hidden columns stay in this list so unhiding restores their position. */
  columnOrder?: string[];
  /** User column widths in px, by id. */
  columnWidths?: Record<string, number>;
  /**
   * Visibility OVERRIDES by id — `true` the user hid it, `false` the user explicitly showed it, an
   * absent id falls back to the column's metadata default (#230). The same shape as {@link pinned},
   * for the same reason: once a column can be declared `hidden` there has to be a state meaning "the
   * user chose to show this", and a flat list of hidden ids cannot express it — absence would mean
   * both "untouched" and "explicitly shown", so a republish that newly hides a column could never
   * reach a panel that already had state.
   *
   * A legacy `string[]` still parses (view state is unversioned and persisted documents carry it);
   * {@link parseGridViewState} reads it as "these ids hidden, everything else untouched", which is
   * exactly what it meant.
   */
  hidden?: Record<string, boolean>;
  /**
   * Pin overrides by id. `'left'`/`'right'` pin; `null` explicitly unpins a metadata-pinned column;
   * an absent id falls back to the column's metadata default.
   */
  pinned?: Record<string, 'left' | 'right' | null>;
  /** The active sort (server-evaluated). */
  sort?: GridSortSpec[];
  /** Expanded row keys for a tree (hierarchical) view; absent/empty ⇒ all collapsed. */
  expandedKeys?: string[];
  /** The active user filter (server-evaluated, tables.md T8); absent ⇒ no filter. */
  filter?: GridFilter;
  /** The active full-text search query (tables.md T9); absent/empty ⇒ no search. */
  search?: string;
}

/** The minimum width (px) a column resize can shrink to; the grid clamps live drag to it too. */
export const MIN_COLUMN_WIDTH = 40;

/**
 * Set a column's persisted width (a client-only column-layout op — no server round-trip), clamped to
 * {@link MIN_COLUMN_WIDTH} and rounded. Returns a new state; the width record is null-prototype so a
 * column id like `__proto__` is stored as data, not as a prototype mutation (cf. parseGridViewState).
 */
export function resizeColumn(state: GridViewState, id: string, width: number): GridViewState {
  const columnWidths = Object.assign(
    Object.create(null) as Record<string, number>,
    state.columnWidths
  );
  columnWidths[id] = Math.max(MIN_COLUMN_WIDTH, Math.round(width));
  return { ...state, columnWidths };
}

/**
 * Persist a new column order from the grid's visible-leaf order (a client-only layout op — no server
 * round-trip). Ids in the previous {@link GridViewState.columnOrder} that aren't currently visible
 * (hidden columns) are re-inserted after the visible id they previously followed, so unhiding restores
 * their place rather than dropping them. Returns a new state.
 *
 * Precondition for that preservation: {@code columnOrder}, when set, is the FULL order (all columns,
 * incl. hidden). The hide op (slice 2c) is responsible for normalizing {@code columnOrder} to the full
 * resolved order when it first hides a column; until hide exists there are no hidden columns, so the
 * reducer degenerates to `columnOrder = visibleOrder`.
 */
/**
 * Hide a column (client-only layout op). Normalizes {@link GridViewState.columnOrder} to the supplied
 * full order (all columns incl. the one being hidden — from {@code resolveColumnModel(...).allColumns}),
 * so the hidden column keeps its position and unhiding restores it (resolves the deferred reorder gap).
 */
export function hideColumn(state: GridViewState, id: string, fullOrder: string[]): GridViewState {
  return { ...state, columnOrder: [...fullOrder], hidden: withVisibility(state.hidden, id, true) };
}

/**
 * Show a column; its position is restored from the (full) columnOrder.
 *
 * Writes `false` rather than deleting the entry (#230): deleting would mean "untouched", which falls
 * back to the metadata default — so showing a column the author declared `hidden` would not survive a
 * remount. The override has to record the choice, not the absence of one.
 */
export function showColumn(state: GridViewState, id: string): GridViewState {
  return { ...state, hidden: withVisibility(state.hidden, id, false) };
}

/** One override write, null-prototype like {@link setColumnPin}'s, so an id like `__proto__` is data. */
function withVisibility(
  current: GridViewState['hidden'],
  id: string,
  isHidden: boolean
): Record<string, boolean> {
  const hidden = Object.assign(Object.create(null) as Record<string, boolean>, current);
  hidden[id] = isHidden;
  return hidden;
}

/**
 * Drop every column-layout override, restoring the view's metadata-declared layout (tables.md T12,
 * #230).
 *
 * <p>Exactly four fields — order, widths, visibility, pins — and the whole of each. `sort`, `filter`,
 * `search` and `expandedKeys` are QUERY and NAVIGATION state, not column layout: a user who resets
 * their columns has said nothing about what they were looking at, and clearing their filter would be
 * a second, unasked-for action under one label.
 *
 * <p>The maps are REMOVED, not reset to the declared values. Materialising the defaults would write
 * them as if the user had chosen them — and a written choice is exactly what the override maps mean,
 * so the next republish could never move a column the reset had touched. "Reset" has to mean
 * "untouched", or it is just another edit.
 */
export function resetColumns(state: GridViewState): GridViewState {
  const { columnOrder, columnWidths, hidden, pinned, ...rest } = state;
  void columnOrder;
  void columnWidths;
  void hidden;
  void pinned;
  return rest;
}

/**
 * Pin a column left/right, or unpin it (a client-only column-layout op — no server round-trip). `null`
 * explicitly unpins (overriding a metadata-pinned column); `'left'`/`'right'` pin to that side. Returns a
 * new state; the override map is null-prototype so an id like `__proto__` is stored as data (cf.
 * {@link parseGridViewState}). Render order (left → centre → right) is re-derived by resolveColumnModel.
 */
export function setColumnPin(
  state: GridViewState,
  id: string,
  pin: 'left' | 'right' | null
): GridViewState {
  const pinned = Object.assign(
    Object.create(null) as Record<string, 'left' | 'right' | null>,
    state.pinned
  );
  pinned[id] = pin;
  return { ...state, pinned };
}

/**
 * Move a column within the LOGICAL order (a client-only layout op). The grid emits a semantic move
 * (dragged id, target id, before/after) and the caller supplies the current full logical order (from
 * {@code resolveColumnModel(...).allColumns} — all columns incl. hidden); we relocate the dragged id
 * relative to the target and persist the whole order. Because render order moves pinned columns to the
 * edges, the grid's rendered order is NOT the logical order — so reorder must be expressed this way,
 * not as a visible-order array. Hidden columns ride along untouched (so their positions are kept).
 * A no-op (dragged/target absent, or equal) returns the state unchanged.
 */
export function moveColumn(
  state: GridViewState,
  logicalOrder: string[],
  draggedId: string,
  targetId: string,
  position: 'before' | 'after'
): GridViewState {
  if (
    draggedId === targetId ||
    !logicalOrder.includes(draggedId) ||
    !logicalOrder.includes(targetId)
  ) {
    return state;
  }
  const order = logicalOrder.filter((id) => id !== draggedId);
  const targetIndex = order.indexOf(targetId);
  order.splice(position === 'after' ? targetIndex + 1 : targetIndex, 0, draggedId);
  return { ...state, columnOrder: order };
}

/** Defensively parse a persisted GridViewState from untrusted JSON (the workspace document). */
export function parseGridViewState(value: unknown): GridViewState {
  if (typeof value !== 'object' || value === null) {
    return {};
  }
  const record = value as Record<string, unknown>;
  const state: GridViewState = {};

  const columnOrder = stringArray(record['columnOrder']);
  if (columnOrder) {
    state.columnOrder = columnOrder;
  }
  const hidden = hiddenRecord(record['hidden']);
  if (hidden) {
    state.hidden = hidden;
  }
  const columnWidths = numberRecord(record['columnWidths']);
  if (columnWidths) {
    state.columnWidths = columnWidths;
  }
  const pinned = pinnedRecord(record['pinned']);
  if (pinned) {
    state.pinned = pinned;
  }
  // Distinguish an explicit empty sort (the user cleared it) from an absent sort field: the former is
  // preserved as [] so it overrides the view's defaultSort on reload; the latter stays undefined.
  const sort = parseSort(record['sort']);
  if (sort) {
    state.sort = sort;
  }
  // Expanded tree keys: an empty/absent list ⇒ collapsed (the default), so we only carry a non-empty one.
  const expandedKeys = stringArray(record['expandedKeys']);
  if (expandedKeys) {
    state.expandedKeys = expandedKeys;
  }
  // User filter: defensively parsed; a corrupt/schema-stale persisted filter degrades to undefined.
  const filter = parseGridFilter(record['filter']);
  if (filter) {
    state.filter = filter;
  }
  const search = record['search'];
  if (typeof search === 'string' && search !== '') {
    state.search = search;
  }
  return state;
}

function stringArray(value: unknown): string[] | undefined {
  if (!Array.isArray(value)) {
    return undefined;
  }
  const out = value.filter((v): v is string => typeof v === 'string' && v !== '');
  return out.length > 0 ? out : undefined;
}

function numberRecord(value: unknown): Record<string, number> | undefined {
  if (typeof value !== 'object' || value === null) {
    return undefined;
  }
  // A null-prototype map so a column id like `constructor`/`__proto__` is stored + read as plain data,
  // not as a prototype member (which would corrupt lookups or be silently dropped).
  const out: Record<string, number> = Object.create(null) as Record<string, number>;
  for (const [key, v] of Object.entries(value as Record<string, unknown>)) {
    if (typeof v === 'number' && Number.isFinite(v)) {
      out[key] = v;
    }
  }
  return Object.keys(out).length > 0 ? out : undefined;
}

/**
 * Parse the visibility overrides, accepting BOTH shapes (#230).
 *
 * The current shape is a record of overrides, like `pinned`. The legacy shape — a flat array of hidden
 * ids — is still in persisted workspaces, and view state carries no version to migrate on, so it is
 * read here as "these ids hidden, everything else untouched", which is precisely what it meant when
 * there was no metadata default to fall back to.
 */
function hiddenRecord(value: unknown): Record<string, boolean> | undefined {
  const out: Record<string, boolean> = Object.create(null) as Record<string, boolean>;
  if (Array.isArray(value)) {
    for (const id of value) {
      if (typeof id === 'string' && id !== '') {
        out[id] = true;
      }
    }
  } else if (typeof value === 'object' && value !== null) {
    for (const [key, v] of Object.entries(value as Record<string, unknown>)) {
      if (typeof v === 'boolean') {
        out[key] = v;
      }
    }
  }
  return Object.keys(out).length > 0 ? out : undefined;
}

function pinnedRecord(value: unknown): Record<string, 'left' | 'right' | null> | undefined {
  if (typeof value !== 'object' || value === null) {
    return undefined;
  }
  const out: Record<string, 'left' | 'right' | null> = Object.create(null) as Record<
    string,
    'left' | 'right' | null
  >;
  for (const [key, v] of Object.entries(value as Record<string, unknown>)) {
    if (v === 'left' || v === 'right' || v === null) {
      out[key] = v;
    }
  }
  return Object.keys(out).length > 0 ? out : undefined;
}

function parseSort(value: unknown): GridSortSpec[] | undefined {
  if (!Array.isArray(value)) {
    return undefined;
  }
  const sort: GridSortSpec[] = [];
  for (const entry of value) {
    if (typeof entry !== 'object' || entry === null) {
      continue;
    }
    const column = (entry as { column?: unknown }).column;
    const dir = (entry as { dir?: unknown }).dir;
    if (typeof column === 'string' && column !== '') {
      sort.push({ column, dir: dir === 'desc' ? 'desc' : 'asc' });
    }
  }
  // Any array (even empty) is a present, explicit sort; only a non-array field is "absent".
  return sort;
}
