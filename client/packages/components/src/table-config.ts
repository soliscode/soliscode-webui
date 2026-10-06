/**
 * The normalized table-panel configuration the grid (SolisGrid v2) consumes, built from view
 * metadata (doc 07 view `config` block). It lives in `@soliscode/components` — below the shell's
 * interpreter — so the grid depends on no shell types; the shell parses metadata into this shape.
 *
 * This is the structural contract; presentation defaults (a missing `header` shows the `ref`, a
 * missing `width` uses the density token) are applied by the grid, not baked in here.
 */
import type { ColumnFormat } from './value-format.js';

/** A server-side sort directive (the grid sorts on the server via SUBSCRIBE_UPDATE). */
export interface GridSortSpec {
  column: string;
  dir: 'asc' | 'desc';
}

/**
 * How committing an edit on a column maps to a command (grid.md editing flow): the command to
 * submit, the parameter that receives the edited cell value, and any other parameters bound from
 * the row (command param ← row field or key component). The server validates the mapping against
 * the command catalog at metadata-publish time; the grid mirrors the param schema for client-side
 * validation before submit.
 */
export interface EditBinding {
  /** The editable column's ref. */
  column: string;
  /** The command id submitted on commit. */
  command: string;
  /** The command parameter that receives the edited cell value. */
  valueParam: string;
  /** Other command parameters bound from the row: command-param → row field (or key component). */
  params?: Record<string, string>;
}

/** A view column: a ref into the bound table's schema plus presentation. */
export interface TableColumnConfig {
  /** The column id in the bound table's schema. */
  ref: string;
  /** Display label for the header; the grid falls back to `ref` when absent. */
  title?: string;
  /**
   * How this column's values render (ADR-0034, metadataVersion 1.13): an ICU decimal pattern such as
   * `"0.0'%'"`, or the object form carrying the knobs a pattern cannot — `roundingMode`, `currency`.
   */
  format?: ColumnFormat;
  /** Initial width in px; the grid falls back to a default when absent. */
  width?: number;
  /** Cell/text alignment; defaults per the value type when absent. */
  align?: 'left' | 'right' | 'center';
  /** Flash the cell on value change (paired with the grid's flash batch). */
  flashOnChange: boolean;
  /** Pin the column to a body strip. */
  pinned?: 'left' | 'right';
  /** Include this column in full-text search (tables.md T9); applies to text columns. */
  searchable?: boolean;
  /**
   * Declare the column AVAILABLE but off by default (tables.md T11, metadataVersion 1.20, #230).
   *
   * It is listed in the chooser and can be shown by the user; it just does not start on screen. This
   * is what makes "add a column" mean something — the alternative, opening the chooser to the table's
   * whole schema, would offer columns with no title, format, width or editable binding declared.
   *
   * A DEFAULT, not a state: the user's own show/hide overrides it, and `GridViewState.hidden` records
   * which way they chose so the two can be told apart.
   */
  hidden?: boolean;
}

/** A header group spanning columns (grid.md header groups; doc 07 `columnGroups`). */
export interface ColumnGroup {
  title: string;
  /** Column refs in this group, in order. */
  children: string[];
}

/** Server-flattened tree over a self-referencing key (grid.md hierarchical rows). */
export interface HierarchyConfig {
  parentKey: string;
}

/** The normalized table-panel configuration (built from a view's `config` block). */
export interface TableViewConfig {
  columns: TableColumnConfig[];
  columnGroups: ColumnGroup[];
  hierarchy?: HierarchyConfig;
  /** Per-column edit bindings; empty when the table is read-only. */
  editable: EditBinding[];
  /**
   * A signature of the view's declared `rowActions[]` (ADR-0029 §2 amendment).
   *
   * The actions themselves are registered into the `ActionRegistry`, not carried here — but the inline
   * affordance column builds its controls ONCE per pooled cell from whatever the registry held at
   * mount, so a live metadata change to the row actions cannot be adopted in place. `readopt` needs
   * something comparable to see that, and this is the smallest thing that is: one string per view,
   * compared like `hierarchy` and `editable` already are.
   */
  rowActionsSignature?: string;
  /** Whether the user may apply an ad-hoc row filter (server-evaluated). */
  userFilter: boolean;
  /** Whether the view offers server-side search. */
  search: boolean;
  /** View-declared update cadence hint (ms); the store's scheduler owns the actual cadence. */
  updateCadenceMs?: number;
  defaultSort: GridSortSpec[];
}
