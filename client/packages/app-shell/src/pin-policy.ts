/**
 * Pin-list policy (ADR-0023 §1/§4, generalised per container by ADR-0029 §6): the SINGLE reader/writer
 * for every `chrome.<container>.pins`. The generic settings resolver treats the value as an opaque
 * string; all structural rules live here — parse-or-default, normalization, copy-on-write for a first
 * App-tab toggle, reorder, reset, and the scope-aware stale prune on write. Render never writes.
 *
 * One list per container holds TWO kinds of entry: bare settings ids (ADR-0023) and `action:`-prefixed
 * scope-qualified action ids (ADR-0029 §6), which is why `action:` is a reserved settings namespace from
 * metadataVersion 1.9.
 */
import type { Scope, SettingsAccessor, SettingsService } from '@soliscode/settings';

import {
  ACTION_PIN_PREFIX,
  containerInScope,
  type ActionRegistry,
  type ToolbarContainer,
} from './interpreter.js';

/** The setting each container's pin list is stored in. */
export function pinsSettingId(container: ToolbarContainer): string {
  return `chrome.${container}.pins`;
}

/** ADR-0023's id, unchanged — the topbar list is still the one settings items may join. */
export const TOPBAR_PINS_ID = pinsSettingId('topbar');

/**
 * The scopes each container's list may be written at.
 *
 * `topbar` keeps ADR-0023's `[global, app]`. The other two are **app-scope only**, and that is a
 * decision rather than an omission: a global-scope list is shared by every app, and ADR-0023 could
 * store one safely only because its entries were the three app-invariant framework ids. A
 * `view-toolbar` list contains nothing app-invariant, and the cascade finds a global value before a
 * declaration default — so a global copy written in app A would shadow app B's emitted default with
 * ids that do not resolve in B, and B's toolbars would render empty.
 */
export const PIN_SCOPES: Readonly<Record<ToolbarContainer, readonly Scope[]>> = {
  topbar: ['global', 'app'],
  'panel-header': ['app'],
  'view-toolbar': ['app'],
};

/**
 * How many pins one RENDERED SURFACE shows. ADR-0023 capped the stored list, which meant the same
 * thing while every entry rendered in one place. A `view-toolbar` list is now the union of every pinned
 * action across every view in the app, so capping the list would silently drop the tail of a document
 * that publishes clean — and under specificity-first ordering the entries cut would be the *global*
 * ones, which are exactly those appearing on every toolbar. Capping what a surface renders keeps the
 * number's original meaning: how many affordances fit in one strip.
 */
export const MAX_PINS = 32;

/** First-wins dedupe. Ordering is the user's; only duplicates are removed. */
function normalize(ids: readonly string[]): string[] {
  return [...new Set(ids)];
}

/**
 * What one surface renders, after it has filtered the list to entries it can resolve. Generic because
 * the topbar caps ids and a toolbar caps resolved members — the cap belongs to the SURFACE either way.
 */
export function capSurface<T>(entries: readonly T[]): T[] {
  return entries.slice(0, MAX_PINS);
}

/** Parse a stored pin-list string; null when structurally invalid (→ caller falls back). */
function parsePins(raw: unknown): string[] | null {
  if (typeof raw !== 'string') {
    return null;
  }
  try {
    const parsed: unknown = JSON.parse(raw);
    if (!Array.isArray(parsed) || parsed.some((entry) => typeof entry !== 'string')) {
      return null;
    }
    return normalize(parsed as string[]);
  } catch {
    return null;
  }
}

/**
 * The effective pin list: the cascade-effective stored string when structurally valid, else the
 * emitted DEFAULT list (an invalid scoped value masks lower scopes — accepted, ADR-0023 — and
 * self-heals on the next write). The default comes from the emitted declaration.
 */
export function readPins(
  accessor: SettingsAccessor,
  defaultList: readonly string[],
  id: string = TOPBAR_PINS_ID
): string[] {
  return parsePins(accessor.get<string | undefined>(id)) ?? normalize(defaultList);
}

/**
 * The ONE write-time pinnability predicate, shared by every writer of a pin list.
 *
 * There are two writers — the Settings dialog's per-row pin toggle and the pin editor — and they write
 * the SAME list. The first kept a settings-only predicate after actions joined the list, so toggling
 * any settings row at app scope pruned every `action:` entry the document had seeded: a user who never
 * opened the pin editor watched their toolbar actions disappear on an unrelated click. That is the
 * defect the two-predicate rule was written to prevent, in the writer nobody re-read. One function now,
 * so a third writer cannot reintroduce it.
 *
 * Instance-agnostic (a write rewrites the whole list, so "resolves on the surface I am looking at"
 * would delete other panels' entries) and container-aware (a view-only action must not survive in the
 * topbar list forever).
 */
export function pinnableIn(
  container: ToolbarContainer,
  deps: { settingPinnable: (id: string) => boolean; actions: ActionRegistry }
): (id: string) => boolean {
  return (id: string): boolean => {
    // The SETTINGS namespace resolves first, and the order is the rule rather than a preference.
    // `action:` is reserved only from 1.9; below it an app may legally declare a setting spelled
    // `action:mine`, and `toolbars` is not interpreted there at all — so every `action:`-prefixed
    // entry in a =<1.8 list is necessarily a settings id. Branching on the PREFIX first misrouted it
    // into the action arm, where it resolves to no action and is pruned: the blocker's own shape,
    // reintroduced one version down. At 1.9 this costs nothing, because a declaration with that
    // prefix cannot exist (publish rejects it and the interpreter drops it).
    if (deps.settingPinnable(id)) {
      // Settings items are pinnable in the topbar only: that is the surface ADR-0023 built the
      // compact rendition for, so a bare id in another container's list renders nowhere.
      return container === 'topbar';
    }
    if (!id.startsWith(ACTION_PIN_PREFIX)) {
      return false;
    }
    const found = deps.actions.getScoped(id.slice(ACTION_PIN_PREFIX.length));
    return (
      found !== undefined &&
      found.action.toolbars?.[container] !== undefined &&
      containerInScope(container, found.scope.kind)
    );
  };
}

export interface PinWriteContext {
  accessor: SettingsAccessor;
  /** Which container's list is being written — the prune predicate is container-specific. */
  container: ToolbarContainer;
  /** The emitted declaration's default list (the copy-on-write seed when no override exists). */
  defaultList: readonly string[];
  /**
   * Whether `id` is pinnable in THIS CONTAINER anywhere in this app — **instance-agnostic**.
   *
   * This is deliberately NOT the render-time predicate, and conflating the two is a data-loss bug
   * rather than an untidiness: a write rewrites the whole list, so if "resolves" meant "resolves on the
   * surface I am looking at", one reorder performed on `panel.prices`'s toolbar would silently delete
   * every `panel.blotter` entry from the app-scoped list. It is also container-AWARE, or a view-only
   * action would survive in the topbar list forever.
   */
  pinnableHere: (id: string) => boolean;
  /** Framework ids are app-invariant: stale ones prune at EITHER scope. */
  frameworkIds: readonly string[];
}

/** The prune rule for one write (see {@link PinWriteContext.pinnableHere}). */
function prune(ids: string[], scope: Scope, ctx: PinWriteContext): string[] {
  return ids.filter((id) => {
    if (ctx.pinnableHere(id)) {
      return true;
    }
    const isFramework = ctx.frameworkIds.includes(id);
    return scope === 'global' && !isFramework;
  });
}

/** Persist `next` at `scope`, normalized and pruned — the one place a pin list is written. */
function write(next: string[], scope: Scope, ctx: PinWriteContext): Promise<void> {
  return ctx.accessor.set(
    pinsSettingId(ctx.container),
    JSON.stringify(prune(normalize(next), scope, ctx)),
    scope
  );
}

/**
 * Toggle `id`'s membership at `scope` (the Settings dialog's active tab). Copy-on-write: a
 * toggle at a scope with no valid stored list starts from the EFFECTIVE list (so an App-tab pin
 * over global pins diverges naturally, ADR-0023 §1). Every write persists the normalized,
 * scope-aware-pruned form.
 */
export function togglePin(id: string, scope: Scope, ctx: PinWriteContext): Promise<void> {
  const current = readPins(ctx.accessor, ctx.defaultList, pinsSettingId(ctx.container));
  const next = current.includes(id) ? current.filter((p) => p !== id) : [...current, id];
  return write(next, scope, ctx);
}

/**
 * Move `id` one place earlier (`-1`) or later (`+1`) in the list. A no-op at either end, and a no-op
 * for an id that is not pinned — both return a resolved promise rather than writing, so a reorder
 * control held down at the top of the list cannot churn the settings store.
 */
export function movePin(
  id: string,
  delta: -1 | 1,
  scope: Scope,
  ctx: PinWriteContext
): Promise<void> {
  const current = readPins(ctx.accessor, ctx.defaultList, pinsSettingId(ctx.container));
  const from = current.indexOf(id);
  const to = from + delta;
  if (from < 0 || to < 0 || to >= current.length) {
    return Promise.resolve();
  }
  const next = [...current];
  const moved = next[from];
  const displaced = next[to];
  if (moved === undefined || displaced === undefined) {
    return Promise.resolve();
  }
  next[to] = moved;
  next[from] = displaced;
  return write(next, scope, ctx);
}

/**
 * Clear the override at `scope`, so the list falls back through the cascade.
 *
 * This is reset-to-**inherited**, not reset-to-app-default: clearing the App-scope override with a
 * global override present falls back to the user's GLOBAL list, and only then to the emitted default.
 * The editor labels it accordingly — a control named for an outcome it does not always produce is
 * worse than one named for the mechanism.
 */
export function resetPins(scope: Scope, ctx: PinWriteContext): Promise<void> {
  return ctx.accessor.reset(pinsSettingId(ctx.container), scope);
}

/** Parse an emitted pin declaration's `default` (a JSON array in a string), or an empty list. */
function parsePinDefault(raw: unknown): string[] {
  if (typeof raw !== 'string') {
    return [];
  }
  try {
    const parsed: unknown = JSON.parse(raw);
    return Array.isArray(parsed) ? (parsed as string[]).filter((e) => typeof e === 'string') : [];
  } catch {
    return [];
  }
}

/**
 * The effective list for one container: the user's stored value if any, else the emitted default.
 *
 * The default is read from the registered DECLARATION rather than recomputed, so the surface and the
 * pin editor cannot disagree about what "unset" means.
 */
export function effectivePins(
  service: SettingsService,
  accessor: SettingsAccessor,
  container: ToolbarContainer
): string[] {
  const id = pinsSettingId(container);
  const declared = service.declarations().find((d) => d.id === id);
  return readPins(accessor, parsePinDefault(declared?.default), id);
}
