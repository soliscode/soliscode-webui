/**
 * Topbar pin-list policy (ADR-0023 §1/§4): the SINGLE reader/writer for `chrome.topbar.pins`.
 * The generic settings resolver treats the value as an opaque string; all structural rules live
 * here — parse-or-default, normalization (first-wins dedupe, 32-entry cap), copy-on-write for a
 * first App-tab toggle, and the scope-aware stale prune on write. Render never writes.
 */
import type { Scope, SettingsAccessor } from '@soliscode/settings';

export const TOPBAR_PINS_ID = 'chrome.topbar.pins';

/** The normalization cap: entries beyond it drop on read (ADR-0023 stored-value contract). */
export const MAX_PINS = 32;

/** First-wins dedupe + cap. */
function normalize(ids: string[]): string[] {
  return [...new Set(ids)].slice(0, MAX_PINS);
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
export function readPins(accessor: SettingsAccessor, defaultList: string[]): string[] {
  return parsePins(accessor.get<string | undefined>(TOPBAR_PINS_ID)) ?? normalize(defaultList);
}

export interface PinWriteContext {
  accessor: SettingsAccessor;
  /** The emitted declaration's default list (the copy-on-write seed when no override exists). */
  defaultList: string[];
  /**
   * The scope-aware prune predicate (ADR-0023 §1): whether `id` currently resolves to a
   * pinnable item IN THIS APP. On an `app`-scope write, anything failing it prunes; on a
   * `global`-scope write only stale FRAMEWORK ids prune — app-declared ids unknown here are
   * PRESERVED (they may be a valid pin in another app).
   */
  resolvesHere: (id: string) => boolean;
  /** Framework ids are app-invariant: stale ones prune at EITHER scope. */
  frameworkIds: readonly string[];
}

/** The prune rule for one write (see {@link PinWriteContext.resolvesHere}). */
function prune(ids: string[], scope: Scope, ctx: PinWriteContext): string[] {
  return ids.filter((id) => {
    if (ctx.resolvesHere(id)) {
      return true;
    }
    const isFramework = ctx.frameworkIds.includes(id);
    return scope === 'global' && !isFramework;
  });
}

/**
 * Toggle `id`'s membership at `scope` (the Settings dialog's active tab). Copy-on-write: a
 * toggle at a scope with no valid stored list starts from the EFFECTIVE list (so an App-tab pin
 * over global pins diverges naturally, ADR-0023 §1). Every write persists the normalized,
 * scope-aware-pruned form.
 */
export function togglePin(id: string, scope: Scope, ctx: PinWriteContext): Promise<void> {
  const current = readPins(ctx.accessor, ctx.defaultList);
  const next = current.includes(id) ? current.filter((p) => p !== id) : [...current, id];
  return ctx.accessor.set(
    TOPBAR_PINS_ID,
    JSON.stringify(prune(normalize(next), scope, ctx)),
    scope
  );
}
