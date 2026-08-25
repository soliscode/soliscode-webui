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
 * **A subject NEW to the set is unreadable until the server has answered for it.** `updateFilter`
 * does not resnapshot and does not empty the store, so nothing marks the boundary between the old
 * filter's rows and the new one's — a widened set would otherwise resolve a brand-new subject from
 * whatever happened to be sitting there.
 *
 * The guard is **per subject**, not per set, and that distinction is the whole of it. A blanket
 * "every set change invalidates every read" is wrong in the ordinary direction: narrowing the set to
 * rows the store already holds produces no upserts — the rows were already members and have not
 * changed — so nothing ever arrives to lift the invalidation, and the control sits unknown forever.
 * Deselecting a row is enough to reach it.
 *
 * A row already in the store is a real row carrying its real current value, whichever filter fetched
 * it; membership decides which rows arrive, never how stale their fields are. So the only thing that
 * genuinely needs waiting for is a subject the store has never held.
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

/**
 * A field value as the filter spells it. `serializeFilter` sends `values: string[]`, so a subject key
 * and the column it is matched against have to agree on one rendering — and this is it, for both.
 */
function stringifyKey(value: unknown): string | undefined {
  if (typeof value === 'string') {
    return value;
  }
  if (typeof value === 'number' || typeof value === 'boolean' || typeof value === 'bigint') {
    return String(value);
  }
  return undefined;
}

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
  let channel: SubscriptionChannel | undefined;
  let disposed = false;

  const notify = (): void => {
    for (const listener of [...listeners]) {
      listener();
    }
  };

  const offStore = store.onChange(notify);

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
      // CANONICAL: de-duplicated and sorted. An `in` filter's value order carries no meaning, so
      // `[a,b]` and `[b,a]` ask the same question — comparing them positionally would rewrite the
      // filter and re-scope the store every time a selection was re-ordered, for nothing.
      const next = [...new Set(keys)].sort();
      if (next.length === subjects.length && next.every((k, i) => k === subjects[i])) {
        return; // the same question — no filter rewrite, no re-scope
      }
      subjects = next;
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
        // Drop the previous scope's rows atomically; the new filter's deltas repopulate. Without it
        // a narrowed set keeps reading rows the server has stopped sending.
        store.repoint();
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
        // Gap recovery, as every other PanelStore consumer wires it: `onResnapshot` ARMS the atomic
        // swap (keeping current rows rendered) and the re-SUBSCRIBED echo COMMITS it — including when
        // the new epoch is empty, which would otherwise strand stale rows forever.
        channel.onResnapshot(() => {
          store.beginResnapshot();
        });
        channel.onSubscribed(() => {
          store.commitResnapshot();
        });
      }
      notify();
    },

    stateOf(key) {
      // Matched on the KEY COLUMN, not on `row.key`. The filter is a predicate over that column, so
      // the lookup has to be the same predicate: the record key is a different representation and
      // coincides only for a plain single-column source table (a virtual aggregate's is type-tag
      // encoded, while its key column holds the group value). Matching on `row.key` would deliver
      // exactly the right row and then report unknown.
      const row = store
        .rows()
        .find((r: PanelRow) => stringifyKey(r.fields[deps.keyColumn]) === key);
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
