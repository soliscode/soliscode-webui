/**
 * The in-flight state of data-backed toggles (ADR-0029 §2, #148 slice 1b).
 *
 * A settings-backed toggle needs none of this: its write is local and immediate. A data-backed one has
 * a window between the click and the authoritative value, and the ADR is specific about what happens
 * in it — because two simpler rules were tried during the design gate and both were wrong.
 *
 * **Pending, never optimistic.** The control does not flip early. An optimistic flip that silently
 * reverts is indistinguishable from success until the revert, which is the wrong failure for an
 * operations UI.
 *
 * **Pending ends when the observed state EQUALS the requested value** — not when it *changes*, and not
 * on command success:
 *
 * - clearing on success re-enables a control still showing the old value, because a command can reach
 *   terminal success before its delta arrives — admitting a duplicate set;
 * - clearing on *change* deadlocks on a **no-op set**: if the authoritative state already holds the
 *   requested value (a stale render, or another user got there first), no delta ever arrives and the
 *   control stays pending forever.
 *
 * Equality answers both, and is why {@link TogglePendingStore.begin} takes the currently observed
 * value: the predicate is evaluated once on entering pending, so a no-op set never enters it at all.
 */

/**
 * The key separator: a NUL, because it is the one character an action id, a view key and a row key
 * can never contain — the same reasoning (and the same character) `SettingsService` uses for its
 * value keys. Named rather than written inline: as a literal it is INVISIBLE in the source, which is
 * how it first arrived here by accident and defeated every text search for it.
 */
const SEP = '\u0000';

/** Unsubscribe from {@link TogglePendingStore.subscribe}. */
export type Unsubscribe = () => void;

/**
 * The identity of one toggle instance. The same action over two rows is two toggles, so the row key
 * is part of it; a view-scope toggle has no row and uses the view key alone.
 */
export function toggleKey(actionId: string, viewKey: string, rowKey?: string): string {
  return rowKey === undefined
    ? `${viewKey}${SEP}${actionId}`
    : `${viewKey}${SEP}${actionId}${SEP}${rowKey}`;
}

/**
 * The view key inside an evaluation context (`panelId/viewId`), matching the key `mountPanel` builds
 * per leaf and `viewState` persists under. Falls back to the panel alone, then to a constant, so a
 * toggle always has *some* stable identity rather than colliding with every other one.
 */
export function toggleViewKey(ctx: Record<string, unknown>): string {
  const idOf = (key: string): string | undefined => {
    const node = ctx[key];
    return typeof node === 'object' && node !== null ? (node as { id?: string }).id : undefined;
  };
  const panelId = idOf('panel');
  const viewId = idOf('view');
  if (panelId !== undefined && viewId !== undefined) {
    return `${panelId}/${viewId}`;
  }
  return panelId ?? '';
}

/** The acted row's key, when the context carries one — a row toggle is per row, not per view. */
export function toggleRowKey(ctx: Record<string, unknown>): string | undefined {
  const row = ctx['row'];
  if (typeof row !== 'object' || row === null) {
    return undefined;
  }
  const key = (row as { key?: unknown }).key;
  return typeof key === 'string' ? key : undefined;
}

export class TogglePendingStore {
  private readonly pending = new Map<string, boolean>();

  private readonly listeners = new Set<() => void>();

  /**
   * Enter pending on `requested`, unless the authoritative value already equals it.
   *
   * Returns whether the caller should submit: `false` when `observed === requested`, because the
   * command would be a no-op set whose confirmation could never arrive as a change.
   */
  begin(key: string, requested: boolean, observed: boolean | undefined): boolean {
    if (observed === requested) {
      return false; // already there — nothing to ask for, and nothing to wait on
    }
    this.pending.set(key, requested);
    this.notify();
    return true;
  }

  /** The value awaited on this toggle, or `undefined` when it is not pending. */
  requested(key: string): boolean | undefined {
    return this.pending.get(key);
  }

  /**
   * Whether this toggle is still awaiting its value, given what the data currently says.
   *
   * The equality rule is applied *here*, at read time, rather than through an `observe()` the surfaces
   * would have to call: the authoritative value arrives as a delta, so the only place that reliably
   * sees it is the render that reads it. An `observe()` called from render would be a store mutation
   * during render — and if it notified, a re-render loop.
   *
   * It does drop the settled entry, which is safe precisely because it does NOT notify: the answer is
   * `false` either way, so no subscriber's view of the world changes. The clear is bookkeeping, not a
   * state transition.
   */
  isPending(key: string, observed: boolean | undefined): boolean {
    const requested = this.pending.get(key);
    if (requested === undefined) {
      return false;
    }
    if (requested === observed) {
      this.pending.delete(key);
      return false;
    }
    return true;
  }

  /**
   * Clear pending because the command failed or timed out. Distinct from {@link observe}: the state
   * never arrived, so there is nothing to compare — the control returns to whatever it now reads.
   */
  fail(key: string): void {
    if (this.pending.delete(key)) {
      this.notify();
    }
  }

  /** Drop every entry for a disposed surface — a pending toggle must not outlive its view. */
  clearPrefix(viewKey: string): void {
    const prefix = `${viewKey}${SEP}`;
    let changed = false;
    for (const key of [...this.pending.keys()]) {
      if (key.startsWith(prefix)) {
        this.pending.delete(key);
        changed = true;
      }
    }
    if (changed) {
      this.notify();
    }
  }

  subscribe(listener: () => void): Unsubscribe {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  }

  private notify(): void {
    for (const listener of [...this.listeners]) {
      listener();
    }
  }
}
