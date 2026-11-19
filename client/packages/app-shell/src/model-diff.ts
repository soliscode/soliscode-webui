/**
 * Live re-adoption diff (O8, ADR-0021 / dynamic-loading.md, app-shell.md): classify how an open
 * panel's definition changed between the previous and the newly-published {@link AppModel}, so the
 * shell can re-adopt **additive** presentation changes in an already-open panel in place, and **badge**
 * a **breaking** change for reload while the panel keeps running on its prior definition.
 *
 * The line between the two follows doc 07's versioning rule: a **data-contract** change is breaking
 * (a panel/view removed, a view's type or table/command binding changed, its layout rearranged, a
 * bound table lost/retyped a column, or a bound command's parameters changed in a non-additive way);
 * a **presentation** change is additive (new/reordered columns, new chart series, formats, or a command
 * gaining an optional parameter).
 */
import type { CommandDefinition, FieldDeclaration } from '@soliscode/components';

import {
  panelViews,
  type AppModel,
  type LayoutNode,
  type LinkBinding,
  type PanelModel,
  type ViewModel,
} from './interpreter.js';

/** How an open panel's definition changed across a metadata update. */
export type PanelChange = 'unchanged' | 'additive' | 'breaking';

/**
 * The structural shape of a panel's layout, excluding per-view presentation config: the view ids +
 * types, the split arrangement, and the split proportions. Two panels with the same shape host the same
 * views in the same DOM arrangement, so a config-only change can be re-adopted into the mounted views; a
 * shape change (a view added/removed, splits rearranged, or split sizes changed) needs a remount and is
 * therefore breaking.
 */
function layoutShape(node: LayoutNode): unknown {
  return node.kind === 'view'
    ? { v: node.view.id, t: node.view.type }
    : {
        d: node.direction,
        c: node.children.map((child) => ({ s: child.size, n: layoutShape(child.node) })),
      };
}

/** A bound table lost or retyped a column between models — a data-contract break (doc 07). */
function tableColumnsBroke(tableId: string, oldModel: AppModel, newModel: AppModel): boolean {
  const before = oldModel.tables.get(tableId);
  if (!before) {
    return false; // not known before → nothing to break (any new binding is caught as breaking below)
  }
  const after = newModel.tables.get(tableId);
  if (!after) {
    return true; // the bound table is gone
  }
  const afterType = new Map(after.columns.map((c) => [c.id, c.type]));
  // Removed or retyped a previously-present column. Added columns are additive (not a break).
  return before.columns.some((c) => afterType.get(c.id) !== c.type);
}

/** A numeric bound was tightened (raised minimum / lowered maximum) or newly added — a validation break. */
function boundTightened(
  before: number | string | undefined,
  after: number | string | undefined,
  kind: 'min' | 'max'
): boolean {
  if (after === undefined) {
    return false; // bound removed (relaxed)
  }
  if (before === undefined) {
    return true; // bound added (tightened)
  }
  // Bounds may be numbers or numeric strings (int64/decimal are carried as strings to preserve precision
  // beyond IEEE-754). Use Number() only when it yields a CLEAR ordering, so widening ("100" → "200")
  // stays additive; when it collapses two different strings to equal (precision loss) or a bound is
  // non-numeric, we can't prove a widening, so conservatively treat any raw change as a break.
  const b = typeof before === 'number' ? before : Number(before);
  const a = typeof after === 'number' ? after : Number(after);
  if (Number.isFinite(b) && Number.isFinite(a) && a !== b) {
    return kind === 'min' ? a > b : a < b;
  }
  return before !== after;
}

/**
 * An existing parameter's validation contract tightened: retyped, newly required, an allowed enum value
 * removed, or a numeric bound tightened. Relaxing — adding an enum value, widening/removing a bound,
 * dropping `required` — and cosmetic changes (title/help/default) are not breaking.
 */
function paramBroke(before: FieldDeclaration, after: FieldDeclaration): boolean {
  return (
    after.type !== before.type ||
    (after.required && !before.required) ||
    (before.values ?? []).some((v) => !(after.values ?? []).includes(v)) || // an enum value was removed
    boundTightened(before.minimum, after.minimum, 'min') ||
    boundTightened(before.maximum, after.maximum, 'max')
  );
}

/**
 * A command's contract changed in a way a mounted form/edit binding can't safely adopt in place: the
 * command was removed, an existing parameter's contract tightened ({@link paramBroke}), or a brand-new
 * **required** parameter appeared. Adding an **optional** parameter (or cosmetic changes) is additive.
 */
function commandBroke(
  oldCmd: CommandDefinition | undefined,
  newCmd: CommandDefinition | undefined
): boolean {
  if (!oldCmd) {
    return false; // wasn't bound/known before → nothing to break
  }
  if (!newCmd) {
    return true; // command removed
  }
  const beforeById = new Map(oldCmd.params.map((p) => [p.id, p]));
  for (const [id, before] of beforeById) {
    const after = newCmd.params.find((p) => p.id === id);
    if (!after || paramBroke(before, after)) {
      return true; // param removed, or its contract tightened
    }
  }
  return newCmd.params.some((p) => !beforeById.has(p.id) && p.required); // a new required param
}

/** A view's own change is breaking: its type, its table/command binding, or its data contract changed. */
function viewBroke(
  before: ViewModel,
  after: ViewModel,
  oldModel: AppModel,
  newModel: AppModel
): boolean {
  if (before.type !== after.type) {
    return true; // e.g. table → chart: a different component entirely
  }
  if (before.table !== after.table || before.command !== after.command) {
    return true; // rebound to a different table/command
  }
  if (after.table !== undefined && tableColumnsBroke(after.table, oldModel, newModel)) {
    return true;
  }
  if (after.type === 'form') {
    if (
      after.command !== undefined &&
      commandBroke(oldModel.commands.get(after.command), newModel.commands.get(after.command))
    ) {
      return true;
    }
    // Which row a form edits (ADR-0055 D9): its `load` and whether its binding is valid. Its `table` and
    // view `params` are checked with every view's above and below. A breaking change badges the panel,
    // whose stale form refuses to submit until the user reloads it.
    if (
      JSON.stringify(before.form?.load ?? null) !== JSON.stringify(after.form?.load ?? null) ||
      before.form?.invalidRowBinding !== after.form?.invalidRowBinding ||
      // The scope the mounted subscription sends (record-view scopeOf reads the mount-time sourceParams):
      // a renamed source param would be sent under its old name until the form remounts.
      (after.form?.load !== undefined &&
        JSON.stringify(before.sourceParams ?? null) !== JSON.stringify(after.sourceParams ?? null))
    ) {
      return true;
    }
  }
  // A pack view's mapped commands (ADR-0048): the mount checks its key on every send, so any change
  // fences it; classifying the change as breaking also badges the panel, so the user is told why.
  for (const mapping of Object.values(after.commands ?? {})) {
    if (
      JSON.stringify(oldModel.commands.get(mapping.command) ?? null) !==
      JSON.stringify(newModel.commands.get(mapping.command) ?? null)
    ) {
      return true;
    }
  }
  if (after.type === 'table') {
    // A contract change to a command an editable column binds is breaking — the binding was preflighted
    // at mount and the mounted grid keeps running against it, so it must reload to re-preflight.
    for (const bind of after.tableConfig?.editable ?? []) {
      if (commandBroke(oldModel.commands.get(bind.command), newModel.commands.get(bind.command))) {
        return true;
      }
    }
  }
  if (linkingBroke(before.linking, after.linking)) {
    return true; // emit/consume wiring is captured at mount (wireViewLinking) and isn't readopted (#75)
  }
  if (JSON.stringify(before.params ?? null) !== JSON.stringify(after.params ?? null)) {
    // Same rule, same reason as `keyColumns` below (ADR-0033): a record view's params are captured at
    // MOUNT — the sink handed to `wireViewLinking`, the scope its subscription was opened with, the
    // set `viewState` is persisted under. Re-scoping a live view without a remount would leave the
    // reaction writing a param the subscription no longer reads, which is precisely the two-state
    // failure the ADR is built to prevent, arriving through the back door of a metadata update.
    return true;
  }
  if (JSON.stringify(before.keyColumns ?? null) !== JSON.stringify(after.keyColumns ?? null)) {
    // The panel-event origin (ADR-0032) rides the SAME `wireViewLinking` call and is captured
    // identically, so it needs the same rule. Without this, re-keying a table while leaving its
    // columns alone slips through: `tableColumnsBroke` does not look at the key, so the change
    // classifies as additive, the view is adopted rather than remounted, and it reports the OLD key
    // columns in every event for the rest of its life.
    return true;
  }
  return false;
}

/**
 * Whether a view's panel-linking wiring changed (ADR-0016). `wireViewLinking` runs only at mount, so an
 * additive re-adoption would keep the OLD emit/consume rules — including still broadcasting after linking
 * was removed. Treating any add / change / removal as breaking gives the panel the reload badge, which
 * rebuilds the wiring, matching how other runtime contracts (command/table) are handled. The compare is
 * over the interpreter's deterministically-parsed {@link LinkBinding} (fixed key order, arrays preserve
 * declaration order); a cosmetic key-reorder at most yields a conservative (never a missed) reload.
 */
function linkingBroke(before: LinkBinding | undefined, after: LinkBinding | undefined): boolean {
  return JSON.stringify(before ?? null) !== JSON.stringify(after ?? null);
}

/**
 * JSON of the command definitions a view binds, for change detection: a form's command, and every
 * command a pack view's `commands` maps (ADR-0048 D2), so a republish that changes one reaches the view.
 */
function commandJson(view: ViewModel, model: AppModel): string {
  if (view.type === 'form' && view.command !== undefined) {
    return JSON.stringify(model.commands.get(view.command));
  }
  if (view.commands !== undefined) {
    return JSON.stringify(
      Object.values(view.commands).map((m) => [m.command, model.commands.get(m.command) ?? null])
    );
  }
  return '';
}

/**
 * Classify how an open panel changed between two interpreted models.
 *
 * - **breaking** — the panel or a view was removed, the layout shape changed, a view's type or
 *   table/command binding changed, a bound table lost/retyped a column, or a bound command's contract
 *   changed non-additively. The caller keeps the panel on its old definition and badges it for reload.
 * - **additive** — only presentation changed (view columns/format/chart series, or a command gained an
 *   optional parameter). The caller asks each changed view to re-adopt it in place; a view that can't
 *   adopt a given change returns `needs-reload` and the caller badges the panel.
 * - **unchanged** — nothing differs.
 */
export function classifyPanelChange(
  oldPanel: PanelModel | undefined,
  newPanel: PanelModel | undefined,
  oldModel: AppModel,
  newModel: AppModel
): PanelChange {
  if (!oldPanel || !newPanel) {
    return 'breaking'; // the panel's definition was removed (or is new — the caller filters open panels)
  }
  if (
    JSON.stringify(layoutShape(oldPanel.layout)) !== JSON.stringify(layoutShape(newPanel.layout))
  ) {
    return 'breaking'; // views added/removed, splits rearranged/resized → the mounted DOM must be rebuilt
  }
  // Same shape ⇒ the same leaves in the same depth-first order; pair by index.
  const before = panelViews(oldPanel);
  const after = panelViews(newPanel);
  let additive = false;
  for (let i = 0; i < before.length; i += 1) {
    const b = before[i];
    const a = after[i];
    if (!b || !a) {
      return 'breaking'; // unreachable given equal shapes, but keeps the pairing total for the checker
    }
    if (viewBroke(b, a, oldModel, newModel)) {
      return 'breaking';
    }
    if (
      viewContentJson(b) !== viewContentJson(a) ||
      commandJson(b, oldModel) !== commandJson(a, newModel)
    ) {
      additive = true; // presentation (view config) or a form's command params changed additively
    }
  }
  return additive ? 'additive' : 'unchanged';
}

/**
 * A view's comparable shape: everything EXCEPT `title` (#131). The title is panel CHROME — the
 * caption band, repainted from the live model on every model change like the view toolbar beside
 * it — so a rename must not mark the view's CONTENT changed. Left in, a title-only edit would run
 * the leaf through `readopt`, and a view that can't adopt it (the table view re-adopts only
 * specific config deltas) would badge the whole panel for reload over a word in its caption.
 */
function viewContentJson(view: ViewModel): string {
  return JSON.stringify({ ...view, title: undefined });
}

/**
 * The ids of the views whose presentation actually changed between two **same-shaped** panels — only
 * meaningful after {@link classifyPanelChange} returned `'additive'`. Lets the shell re-adopt just the
 * changed views (so an unrelated update doesn't clobber, e.g., a form the user is mid-edit).
 */
export function changedViewIds(
  oldPanel: PanelModel,
  newPanel: PanelModel,
  oldModel: AppModel,
  newModel: AppModel
): Set<string> {
  const before = panelViews(oldPanel);
  const after = panelViews(newPanel);
  const ids = new Set<string>();
  for (let i = 0; i < after.length; i += 1) {
    const a = after[i];
    if (!a) {
      continue;
    }
    const b = before[i];
    if (
      !b ||
      viewContentJson(b) !== viewContentJson(a) ||
      commandJson(b, oldModel) !== commandJson(a, newModel)
    ) {
      ids.add(a.id);
    }
  }
  return ids;
}
