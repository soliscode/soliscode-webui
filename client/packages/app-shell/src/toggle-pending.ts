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

/** One in-flight set: what it asked for, and WHICH attempt asked. */
interface PendingEntry {
  requested: boolean;
  token: number;
}

export class TogglePendingStore {
  private readonly pending = new Map<string, PendingEntry>();

  private readonly listeners = new Set<() => void>();

  /**
   * Every attempt ever begun, numbered. Monotonic and never reused, so a token identifies ONE
   * submission for the life of the store.
   */
  private sequence = 0;

  /**
   * Enter pending on `requested` and return this attempt's token, or `undefined` to say "do not
   * submit".
   *
   * Two refusals, for two different reasons:
   *  - `observed === requested` — a no-op set, whose confirmation could never arrive as a change;
   *  - the key is ALREADY pending — a second set for the same toggle while the first is in flight.
   *
   * The surfaces disable a pending control, so the second refusal looks unreachable from the UI. It
   * is not: `submitToggle` is callable directly, a fast double-activation can beat a re-render, and
   * (found in review) the damage is not the duplicate command but the SETTLEMENT — the loser's bind
   * failure or timeout would clear the winner's pending and re-enable a control still in flight.
   */
  begin(key: string, requested: boolean, observed: boolean | undefined): number | undefined {
    if (observed === requested) {
      return undefined; // already there — nothing to ask for, and nothing to wait on
    }
    if (this.pending.has(key)) {
      return undefined; // one set at a time per toggle
    }
    this.sequence += 1;
    const token = this.sequence;
    this.pending.set(key, { requested, token });
    this.notify();
    return token;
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
    const entry = this.pending.get(key);
    if (entry === undefined) {
      return false;
    }
    if (entry.requested === observed) {
      this.pending.delete(key);
      return false;
    }
    return true;
  }

  /**
   * Clear pending because THIS attempt failed or timed out. Distinct from the equality rule: the state
   * never arrived, so there is nothing to compare — the control returns to whatever it now reads.
   *
   * The token is the point. A key-only clear made failure the property of a *toggle* rather than of a
   * *submission*, so a slow timeout from an attempt the data had already settled would clear whatever
   * was pending now — re-enabling a control mid-flight and reporting a failure that belonged to a
   * command two clicks ago. A stale token clears nothing and says nothing.
   */
  fail(key: string, token: number): boolean {
    if (this.pending.get(key)?.token !== token) {
      return false;
    }
    this.pending.delete(key);
    this.notify();
    return true;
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
