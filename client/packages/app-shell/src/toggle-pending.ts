/**
 * The in-flight state of data-backed toggles (ADR-0029 §2, #148 slice 1b-1b).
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

/** Unsubscribe from {@link TogglePendingStore.subscribe}. */
export type Unsubscribe = () => void;

/**
 * The key separator: a NUL, the one character an action id, a view key and a row key can never
 * contain — the same reasoning (and the same character) `SettingsService` uses for its value keys.
 * Named rather than written inline, because as a literal it is INVISIBLE in the source.
 */
const SEP = '\u0000';

/**
 * The identity of one toggle instance. The same action over two rows is two toggles, so the row key is
 * part of it — an identity reused across rows is the recycling defect this whole surface guards.
 */
export function toggleKey(viewKey: string, actionId: string, rowKey: string): string {
  return `${viewKey}${SEP}${actionId}${SEP}${rowKey}`;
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
   * Clear pending because the command failed or timed out. Distinct from the equality rule: the state
   * never arrived, so there is nothing to compare — the control returns to whatever it now reads.
   */
  fail(key: string): void {
    if (this.pending.delete(key)) {
      this.notify();
    }
  }

  /** Drop every entry for a disposed view — a pending toggle must not outlive the grid showing it. */
  clearView(viewKey: string): void {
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
