/**
 * The live observer behind a **bound** toggle — `state: { table, key, column }` (ADR-0029 §2,
 * #148 slice 1b-2).
 *
 * `state.when` reads the row the grid is already drawing, so it observes for free and only where a row
 * is being drawn. This form brings its own data, and therefore reaches every scope — a view toolbar, a
 * panel header, the app menu bar — which is the whole reason both exist.
 *
 * **One subscription per observer, never one per subject.** The key set becomes a server-side
 * membership filter (`in`, or `eq` for a single key), exactly as the gauge binds its one row: a
 * client-side key filter is not sufficient, because an unfiltered window is "the first rows in
 * record-key order", not the rows asked for. Fifty visible rows would otherwise open fifty of a
 * 200-per-session budget from one grid.
 *
 * **Every observation carries the generation of the subject set it belongs to.** `updateFilter` does
 * not empty the store, so rows delivered for the *previous* filter are still there the instant after
 * the set changes — and resolving a current subject from them is a stale read wearing a live one's
 * clothes. The generation is the whole defence, and it is why `setSubjects` is not simply a filter
 * call.
 */
import type { ConnectionClient, PanelRow, SubscriptionChannel } from '@soliscode/connection';
import { PanelStore } from '@soliscode/connection';
import { serializeFilter } from '@soliscode/components';

import type { Unsubscribe } from './toggle-pending.js';

/**
 * The most subjects one observer will bind.
 *
 * This is the server's own `RowFilters.MAX_IN_VALUES`, not an independent limit: an `in` filter above
 * it is rejected when the frame is compiled, so a client cap of anything else would either discover
 * the ceiling as a `SUBSCRIBE_REJECT` or impose a second, unexplained one. `bound-toggle.test.ts`
 * pins the two equal.
 */
export const MAX_SUBJECT_KEYS = 256;

/** The aggregate state of a bound toggle's subjects. `undefined` = unknown, never "false". */
export type BoundState = boolean | 'mixed' | undefined;

export interface BoundToggleObserver {
  /**
   * Point the observer at a subject set. A set equal to the current one is a no-op — the filter is
   * not rewritten and no generation is burned, so an idle re-render costs nothing.
   */
  setSubjects(keys: readonly string[]): void;
  /**
   * The observed value for one subject, or `undefined` when it has not been read.
   *
   * Deliberately not `valueOf` — that name overrides `Object.prototype.valueOf` and would change how
   * the observer coerces in any `==`, template or arithmetic context that ever touched it.
   */
  stateOf(key: string): boolean | undefined;
  /** All subjects agree ⇒ that value; they disagree ⇒ `'mixed'`; any unread ⇒ `undefined`. */
  aggregate(): BoundState;
  /** Fires when an observation may have changed — a delta, or a subject-set change. */
  subscribe(listener: () => void): Unsubscribe;
  dispose(): void;
}

export interface BoundToggleDeps {
  connection: Pick<ConnectionClient, 'subscribe'>;
  /** The table the state lives in, and the single key column publish has already required it to have. */
  table: string;
  keyColumn: string;
  /** The boolean column the toggle reflects. */
  column: string;
  /** Injectable for tests; defaults to a real `PanelStore` with an immediate flush. */
  makeStore?: () => PanelStore;
}

export function createBoundToggleObserver(deps: BoundToggleDeps): BoundToggleObserver {
  const store =
    deps.makeStore?.() ??
    new PanelStore((fn) => {
      fn(); // no frame scheduler: a toggle is not a data plane, and a deferred flush would only add lag
    });
  const listeners = new Set<() => void>();
  let subjects: readonly string[] = [];
  /**
   * Which subject set the store's contents belong to. Bumped on every filter rewrite; an observation
   * is only trusted when the store has since reported for the CURRENT generation.
   */
  let generation = 0;
  let observedGeneration = -1;
  let channel: SubscriptionChannel | undefined;
  let disposed = false;

  const notify = (): void => {
    for (const listener of [...listeners]) {
      listener();
    }
  };

  const offStore = store.onChange(() => {
    // The store has now applied a delta for the filter in force, so its contents describe the current
    // subject set. Before this, they describe the previous one.
    observedGeneration = generation;
    notify();
  });

  const filterFor = (keys: readonly string[]): string =>
    serializeFilter({
      clauses: [
        {
          column: deps.keyColumn,
          // `eq` for one, matching the gauge exactly; `in` for many. Not `in` for both — a single-key
          // `in` is the same query, but the gauge's shape is the one the server path is exercised on.
          op: keys.length === 1 ? 'eq' : 'in',
          values: [...keys],
        },
      ],
    });

  return {
    setSubjects(keys) {
      if (disposed) {
        return;
      }
      const next = [...keys];
      if (next.length === subjects.length && next.every((k, i) => k === subjects[i])) {
        return; // unchanged — do not burn a generation on an idle re-render
      }
      subjects = next;
      generation += 1;
      observedGeneration = -1; // nothing in the store describes this set yet
      if (next.length === 0 || next.length > MAX_SUBJECT_KEYS) {
        // Over the cap the toggle is UNKNOWN, and opens nothing. Truncating would answer a question
        // about a set the user did not ask about — a determinate-looking answer over a sample.
        channel?.unsubscribe();
        channel = undefined;
        notify();
        return;
      }
      const filter = filterFor(next);
      if (channel) {
        channel.updateFilter(filter);
        channel.setViewport(0, next.length - 1);
      } else {
        channel = deps.connection.subscribe({
          tableRef: deps.table,
          first: 0,
          // The viewport is derived from the SUBJECT SET, never from the grid's window: this
          // subscription's membership is already exactly the subjects, so anything else would window
          // a subset of them.
          last: next.length - 1,
          filter,
        });
        channel.onDelta((delta) => {
          store.applyDelta(delta);
        });
      }
      notify();
    },

    stateOf(key) {
      if (observedGeneration !== generation) {
        return undefined; // the store still describes the previous subject set
      }
      const row = store.rows().find((r: PanelRow) => r.key === key);
      if (!row) {
        return undefined;
      }
      const value = row.fields[deps.column];
      // An ABSENT column is UNKNOWN, not false — the same rule `resolveToggleState` applies to the
      // expression form, and for the same reason: a toggle's `false` is a claim about the data, and
      // a column the row does not carry is not a claim at all. (`FieldVal` admits no `null`, so
      // absence is the only unknown a row can express here.)
      return value === undefined ? undefined : Boolean(value);
    },

    aggregate() {
      if (subjects.length === 0 || subjects.length > MAX_SUBJECT_KEYS) {
        return undefined;
      }
      let seen: boolean | undefined;
      for (const key of subjects) {
        const value = this.stateOf(key);
        if (value === undefined) {
          return undefined; // one unread subject makes the whole verdict unknown
        }
        if (seen === undefined) {
          seen = value;
        } else if (seen !== value) {
          return 'mixed';
        }
      }
      return seen;
    },

    subscribe(listener) {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },

    dispose() {
      disposed = true;
      offStore();
      channel?.unsubscribe();
      channel = undefined;
      listeners.clear();
    },
  };
}
