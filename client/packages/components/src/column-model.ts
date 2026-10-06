/**
 * resolveColumnModel — the pure, renderer-neutral column normalization for SolisGrid v2 (grid.md).
 * It folds the metadata {@link TableViewConfig} default, the live SUBSCRIBED schema (authoritative for
 * which columns exist), and the user's persisted {@link GridViewState} overlay into the ordered,
 * visible leaf columns plus the header rows the grid renders. No DOM, no framework, no row data — so
 * the normalization policy is unit-testable in isolation and independent of any future table engine.
 *
 * Policy (Codex review of #21): schema ids are authoritative (dedupe, drop unknown, append schema
 * columns absent from config in schema order); persisted column order is applied then PROJECTED so a
 * group's members stay contiguous (header spans require it); hidden columns are excluded from the
 * leaves but KEPT in the order so unhiding restores their position; widths are taken from the overlay
 * then the config; a pin override of `null` unpins a metadata-pinned column, an absent id uses the
 * metadata default.
 */
import type { GridViewState } from './grid-view-state.js';
import type { EditBinding, TableColumnConfig, TableViewConfig } from './table-config.js';
import type { ColumnFormat } from './value-format.js';

export interface ResolvedLeafColumn {
  id: string;
  title: string;
  format?: ColumnFormat;
  align?: 'left' | 'right' | 'center';
  flashOnChange: boolean;
  width?: number;
  pinned?: 'left' | 'right';
  editable?: EditBinding;
}

export interface HeaderCell {
  /** Stable id: the leaf id for a leaf cell, or `group:<title>` for a group cell. */
  id: string;
  title: string;
  /** The leaf column ids this cell spans, in order. */
  leafIds: string[];
  colSpan: number;
  rowSpan: number;
}

export type HeaderRow = HeaderCell[];

/** A column in the full resolved set (visible + hidden) — drives the column chooser + order normalization. */
export interface ColumnDescriptor {
  id: string;
  title: string;
  hidden: boolean;
  /** The column's resolved pin side (overlay override or metadata default); absent ⇒ unpinned. */
  pinned?: 'left' | 'right';
}

export interface ColumnModel {
  /** Visible leaf columns in resolved order (hidden excluded; the order overlay still records them). */
  leaves: ResolvedLeafColumn[];
  /** Header rows top-to-bottom: one row with no groups, two when any column is grouped. */
  headerRows: HeaderRow[];
  /** Every resolved column in order, including hidden ones — the chooser list + the full column order. */
  allColumns: ColumnDescriptor[];
}

/** Turns `bidSize` → `Bid Size`, `price` → `Price`: column refs/ids carry no title in metadata. */
export function humanizeColumnTitle(ref: string): string {
  const spaced = ref
    .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
    .replace(/[_-]+/g, ' ')
    .trim();
  return spaced.charAt(0).toUpperCase() + spaced.slice(1);
}

export function resolveColumnModel(
  config: TableViewConfig,
  schemaColumnIds: string[],
  state: GridViewState
): ColumnModel {
  const schema = [...new Set(schemaColumnIds.filter((id) => id !== ''))];
  const schemaSet = new Set(schema);

  const configByRef = new Map<string, TableColumnConfig>();
  for (const column of config.columns) {
    if (schemaSet.has(column.ref) && !configByRef.has(column.ref)) {
      configByRef.set(column.ref, column);
    }
  }

  // Base order. A configured (curated) column set is authoritative for WHICH columns show: configured
  // columns in config order, dropping any no longer in the schema. Columns the table gained later are
  // NOT auto-appended to a curated view. Only when the view configures no columns do we fall back to
  // the full schema (the "show every column" default, the one correct choice for virtual tables).
  const baseOrder: string[] = [];
  const seen = new Set<string>();
  for (const column of config.columns) {
    if (schemaSet.has(column.ref) && !seen.has(column.ref)) {
      baseOrder.push(column.ref);
      seen.add(column.ref);
    }
  }
  if (baseOrder.length === 0) {
    for (const id of schema) {
      if (!seen.has(id)) {
        baseOrder.push(id);
        seen.add(id);
      }
    }
  }

  const desired = applyOrder(baseOrder, state.columnOrder);

  // Group membership keyed by a stable per-group key, NOT the title: two groups may share a title, and
  // a group header cell's id derives from this key, so titles must not collapse distinct groups.
  const groupOf = new Map<string, string>();
  const groupTitle = new Map<string, string>();
  config.columnGroups.forEach((group, index) => {
    if (group.title === '' || group.children.length === 0) {
      return;
    }
    const key = `g${String(index)}`;
    groupTitle.set(key, group.title);
    for (const child of group.children) {
      if (schemaSet.has(child)) {
        groupOf.set(child, key);
      }
    }
  });
  const ordered = projectGroupsContiguous(desired, groupOf);

  const hiddenOverrides = state.hidden ?? {};
  const widths = state.columnWidths ?? {};
  const pins = state.pinned ?? {};
  const editableByColumn = new Map<string, EditBinding>();
  for (const binding of config.editable) {
    if (!editableByColumn.has(binding.column)) {
      editableByColumn.set(binding.column, binding);
    }
  }

  const leaves: ResolvedLeafColumn[] = [];
  const allColumns: ColumnDescriptor[] = [];
  for (const id of ordered) {
    const cfg = configByRef.get(id);
    const title = cfg?.title ?? humanizeColumnTitle(id);
    const pin = effectivePin(id, cfg?.pinned, pins);
    const isHidden = effectiveHidden(id, cfg?.hidden, hiddenOverrides);
    const descriptor: ColumnDescriptor = { id, title, hidden: isHidden };
    if (pin !== undefined) {
      descriptor.pinned = pin; // surfaced to the column chooser so its pin toggle shows the current side
    }
    allColumns.push(descriptor);
    if (isHidden) {
      continue;
    }
    const leaf: ResolvedLeafColumn = {
      id,
      title,
      flashOnChange: cfg?.flashOnChange ?? false,
    };
    if (cfg?.format !== undefined) {
      leaf.format = cfg.format;
    }
    if (cfg?.align !== undefined) {
      leaf.align = cfg.align;
    }
    const width = (Object.hasOwn(widths, id) ? widths[id] : undefined) ?? cfg?.width;
    if (width !== undefined) {
      leaf.width = width;
    }
    if (pin !== undefined) {
      leaf.pinned = pin;
    }
    const editable = editableByColumn.get(id);
    if (editable !== undefined) {
      leaf.editable = editable;
    }
    leaves.push(leaf);
  }

  // Render order: left-pinned, then unpinned (centre), then right-pinned — each region keeping its
  // relative logical order (a stable partition). The header is built from this render order; the
  // LOGICAL order lives in allColumns (the chooser + reorder/persistence operate on that).
  const renderLeaves = [
    ...leaves.filter((leaf) => leaf.pinned === 'left'),
    ...leaves.filter((leaf) => leaf.pinned === undefined),
    ...leaves.filter((leaf) => leaf.pinned === 'right'),
  ];

  return {
    leaves: renderLeaves,
    headerRows: buildHeaderRows(renderLeaves, groupOf, groupTitle),
    allColumns,
  };
}

/**
 * Reorder `base` by the persisted overlay order: listed ids first (in overlay order, deduped), then
 * the rest in base order. The overlay is filtered against `base` — NOT the full schema — so a stale
 * persisted order can only reorder columns the curated view already shows, never reintroduce one the
 * view's column set excludes.
 */
function applyOrder(base: string[], order: string[] | undefined): string[] {
  if (!order) {
    return base;
  }
  const baseSet = new Set(base);
  const result: string[] = [];
  const placed = new Set<string>();
  for (const id of order) {
    if (baseSet.has(id) && !placed.has(id)) {
      result.push(id);
      placed.add(id);
    }
  }
  for (const id of base) {
    if (!placed.has(id)) {
      result.push(id);
      placed.add(id);
    }
  }
  return result;
}

/**
 * Reorder so every group's columns are contiguous: walk the desired order and, at the first member of
 * a group, emit all of that group's members (in their desired relative order) before continuing. A
 * persisted order that interleaves groups is thus projected back to valid (header spans need it).
 */
function projectGroupsContiguous(desired: string[], groupOf: Map<string, string>): string[] {
  const result: string[] = [];
  const emitted = new Set<string>();
  for (const id of desired) {
    if (emitted.has(id)) {
      continue;
    }
    const group = groupOf.get(id);
    if (group === undefined) {
      result.push(id);
      emitted.add(id);
      continue;
    }
    for (const member of desired) {
      if (!emitted.has(member) && groupOf.get(member) === group) {
        result.push(member);
        emitted.add(member);
      }
    }
  }
  return result;
}

/**
 * Is this column hidden — the user's override if they have one, else the metadata default (#230).
 *
 * The twin of {@link effectivePin}, deliberately: both answer "declared default, overridable per
 * panel", and `Object.hasOwn` is what separates an explicit choice from an untouched column. A column
 * the author declares hidden and the user shows reads `false` here; one nobody has touched reads the
 * declaration.
 */
function effectiveHidden(
  id: string,
  metadataHidden: boolean | undefined,
  overrides: Record<string, boolean>
): boolean {
  if (Object.hasOwn(overrides, id)) {
    return overrides[id] ?? false;
  }
  return metadataHidden ?? false;
}

function effectivePin(
  id: string,
  metadataPin: 'left' | 'right' | undefined,
  pins: Record<string, 'left' | 'right' | null>
): 'left' | 'right' | undefined {
  if (Object.hasOwn(pins, id)) {
    return pins[id] ?? undefined; // null → explicitly unpinned
  }
  return metadataPin;
}

function buildHeaderRows(
  leaves: ResolvedLeafColumn[],
  groupOf: Map<string, string>,
  groupTitle: Map<string, string>
): HeaderRow[] {
  const anyGrouped = leaves.some((leaf) => groupOf.has(leaf.id));
  if (!anyGrouped) {
    return [
      leaves.map((leaf) => ({
        id: leaf.id,
        title: leaf.title,
        leafIds: [leaf.id],
        colSpan: 1,
        rowSpan: 1,
      })),
    ];
  }

  const top: HeaderRow = [];
  const bottom: HeaderRow = [];
  let index = 0;
  while (index < leaves.length) {
    const leaf = leaves[index];
    if (!leaf) {
      break;
    }
    const group = groupOf.get(leaf.id);
    if (group === undefined) {
      // Ungrouped column spans both header rows.
      top.push({ id: leaf.id, title: leaf.title, leafIds: [leaf.id], colSpan: 1, rowSpan: 2 });
      index += 1;
      continue;
    }
    // A contiguous run of leaves in the same group AND the same pin region — a group header cell can't
    // span the left/centre/right boundary (each region is its own sticky context), so split there.
    const run: ResolvedLeafColumn[] = [];
    while (index < leaves.length) {
      const next = leaves[index];
      if (!next || groupOf.get(next.id) !== group || next.pinned !== leaf.pinned) {
        break;
      }
      run.push(next);
      index += 1;
    }
    top.push({
      id: `group:${group}`,
      title: groupTitle.get(group) ?? group,
      leafIds: run.map((r) => r.id),
      colSpan: run.length,
      rowSpan: 1,
    });
    for (const member of run) {
      bottom.push({
        id: member.id,
        title: member.title,
        leafIds: [member.id],
        colSpan: 1,
        rowSpan: 1,
      });
    }
  }
  return [top, bottom];
}
