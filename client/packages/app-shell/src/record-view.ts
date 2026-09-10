/**
 * The `record` view (ADR-0033, metadataVersion 1.11): ONE row of a table, rendered as label/value
 * pairs.
 *
 * A one-row table would have done the job badly — its columns run sideways and get worse as the
 * field count grows — but the reason this is a view TYPE rather than a table option is the rest of
 * ADR-0033: a record view scopes its subscription by declared {@link ViewParam}s, and the rules that
 * make "one row" true by construction (every key column scoped by exactly one param) only make sense
 * for a view that shows exactly one.
 *
 * Its four states are the substance. Streaming makes "no rows" ambiguous — a subscription that has
 * not answered yet looks exactly like one that answered "nothing" — so `loading` and `not-found` are
 * different renderings, and a param change clears the previous row rather than holding it under the
 * new value. Showing the old process labelled as the new one is a wrong answer that looks right,
 * which is worse than a spinner.
 */
import {
  resolveColumnModel,
  serializeFilter,
  type GridFilterClause,
  type TableViewConfig,
} from '@soliscode/components';
import {
  PanelStore,
  type ConnectionClient,
  type FrameScheduler,
  type PanelRow,
  type SubscribeSpec,
} from '@soliscode/connection';

import type { ViewModel, ViewParam } from './interpreter.js';
import type { ParamSink } from './link-coordinator.js';
import type { MountedView, PanelHost } from './panel-host.js';

/** What the view is showing, which is not the same question as what its store holds. */
type RecordState = 'unset' | 'loading' | 'found' | 'not-found';

/** A record view's persisted state (ADR-0033 §1): the param values, so a reload comes back where it was. */
interface RecordViewState {
  params?: Record<string, string>;
}

const EMPTY_CONFIG: TableViewConfig = {
  columns: [],
  columnGroups: [],
  editable: [],
  userFilter: false,
  search: false,
  defaultSort: [],
};

/**
 * The param values a view starts with, read from persisted view state (ADR-0033 §1).
 *
 * Persisted rather than reconstructed from the link, because the replay that would reconstruct it
 * does not survive the last window closing, says nothing about a workspace restored into a fresh
 * session, and cannot restore a value the user picked locally — a manual pick is broadcast to nobody.
 * A replayed context still wins: it arrives after this and overwrites, which is the restore ORDER the
 * ADR fixes rather than leaves to a race.
 */
function initialParams(
  state: unknown,
  declared: Record<string, ViewParam>
): Record<string, string> {
  const persisted = (state as RecordViewState | undefined)?.params;
  const out: Record<string, string> = {};
  if (persisted === undefined) {
    return out;
  }
  for (const name of Object.keys(declared)) {
    const value = persisted[name];
    if (typeof value === 'string' && value !== '') {
      out[name] = value; // only DECLARED params: a stale document's leftovers are not this view's state
    }
  }
  return out;
}

/**
 * Mount a record view. Returns the mounted handle plus the {@link ParamSink} the shell hands to
 * `wireViewLinking`, so a `parameter` reaction writes the SAME state this view reads — the one-state
 * property the whole ADR turns on.
 */
export function mountRecordView(
  container: HTMLElement,
  view: ViewModel,
  connection: ConnectionClient,
  frames: FrameScheduler,
  host?: PanelHost
): MountedView & { params: ParamSink } {
  const declared = view.params ?? {};
  const table = view.table;
  let values = initialParams(host?.initialViewState, declared);

  container.style.cssText = 'height:100%;min-height:0;overflow:auto';
  const body = document.createElement('div');
  body.className = 'sc-record';
  body.dataset['testid'] = 'record-view';
  container.replaceChildren(body);

  // Its own scheduler member, like every other per-frame task: one store flush, joined to the
  // smaller cohort so the scheduler's split stays balanced.
  const storeFrame = frames.member();
  const store = new PanelStore(storeFrame.raf);
  let state: RecordState = 'unset';
  let schemaIds: string[] = [];
  let channel: ReturnType<ConnectionClient['subscribe']> | undefined;
  /**
   * Which subscription generation is current. Every callback closes over the one it was registered
   * for and returns early if it is not this.
   *
   * Unregistering the old callbacks (below) is what stops the CLIENT dispatching a stale message, and
   * that is not enough to rely on: the store is shared across generations, so anything that reaches
   * it after `repoint()` renders under the NEW scope — one record labelled as another, which is the
   * failure this view type exists to prevent. The guard makes that a property of this file rather
   * than an inference about another module's listener bookkeeping. Verified by test: without it, a
   * delta from the previous generation puts the old record back on screen.
   */
  let generation = 0;
  const offs: Array<() => void> = [];

  /** The scope every param composes to: `column = value`, ANDed. Empty when any param is unset. */
  const scopeClauses = (): GridFilterClause[] | undefined => {
    const clauses: GridFilterClause[] = [];
    for (const [name, param] of Object.entries(declared)) {
      const value = values[name];
      if (value === undefined) {
        return undefined; // a partially-scoped record view is an UNSET one, not a broader query
      }
      clauses.push({ column: param.scopes, op: 'eq', values: [value] });
    }
    return clauses.length > 0 ? clauses : undefined;
  };

  const render = (): void => {
    body.dataset['state'] = state;
    if (state === 'unset') {
      body.replaceChildren(
        message('Nothing selected', 'Link this panel to a list, or pick a value.')
      );
      return;
    }
    if (state === 'loading') {
      body.replaceChildren(message('Loading…', ''));
      return;
    }
    if (state === 'not-found') {
      // Names the value, because "not found" without it cannot be told from "nothing selected" by a
      // reader — and after a process exits, this is the state the panel spends most of its time in.
      body.replaceChildren(
        message('No longer available', `Nothing matches ${describeScope()} any more.`)
      );
      return;
    }
    const row = store.rows()[0];
    if (row === undefined) {
      // `found` means the snapshot said one row; the row itself can still be a frame behind.
      body.replaceChildren(message('Loading…', ''));
      return;
    }
    body.replaceChildren(fields(row));
  };

  /** `pid 4821` — the scope in the user's words, for the not-found message. */
  const describeScope = (): string =>
    Object.entries(declared)
      .map(([name, param]) => `${param.scopes} ${values[name] ?? '—'}`)
      .join(', ');

  const message = (title: string, detail: string): HTMLElement => {
    const el = document.createElement('div');
    el.className = 'sc-record-empty';
    el.style.cssText = 'padding:16px;color:var(--sc-color-text-muted);font-size:12px';
    const strong = document.createElement('div');
    strong.style.cssText = 'font-weight:600;margin-bottom:4px;color:var(--sc-color-text)';
    strong.textContent = title;
    el.append(strong);
    if (detail !== '') {
      const p = document.createElement('div');
      p.textContent = detail;
      el.append(p);
    }
    return el;
  };

  /** The record itself: one label/value pair per column, in the view's configured order. */
  const fields = (row: PanelRow): HTMLElement => {
    const list = document.createElement('dl');
    list.className = 'sc-record-fields';
    list.style.cssText =
      'display:grid;grid-template-columns:max-content 1fr;gap:4px 16px;margin:0;padding:12px 16px;font-size:12px';
    // The SAME column model a table view resolves, so a column labelled, ordered or hidden one way in
    // a list is the same in a detail — one implementation, not two (ADR-0033 §4). With no configured
    // columns it falls back to the live schema, which is also what a table view does.
    const model = resolveColumnModel(view.tableConfig ?? EMPTY_CONFIG, schemaIds, {});
    for (const column of model.leaves) {
      const dt = document.createElement('dt');
      dt.style.cssText = 'color:var(--sc-color-text-muted)';
      dt.textContent = column.title;
      dt.dataset['field'] = column.id;
      const dd = document.createElement('dd');
      dd.style.cssText = 'margin:0;font-variant-numeric:tabular-nums';
      dd.dataset['value'] = column.id;
      const value = row.fields[column.id];
      dd.textContent = value === undefined ? '' : String(value);
      list.append(dt, dd);
    }
    return list;
  };

  /**
   * Open — or REPLACE — the subscription to match the current params.
   *
   * A fresh SUBSCRIBE per change, not a `SUBSCRIBE_UPDATE` on the live channel. That was the first
   * implementation and it hangs in `loading` forever: a filter update produces no fresh `SUBSCRIBED`
   * echo (the worker emits one only for a real SUBSCRIBE, and `resnapshot` only on gap recovery), so
   * the one signal that says "the answer for THIS scope is complete" never arrives. A grid does not
   * care — it renders whatever the store holds — but a record view has to tell `loading` from
   * `not-found`, and without that boundary it cannot. Re-subscribing also matches what the change
   * means: a record view given a new key is asking a different question, not narrowing the old one.
   */
  const resubscribe = (): void => {
    channel?.unsubscribe();
    channel = undefined;
    generation += 1;
    const mine = generation;
    for (const off of offs.splice(0)) {
      off();
    }
    const clauses = scopeClauses();
    // Cleared BEFORE the round trip, not after it. Holding the previous row while the new scope
    // resolves shows one record under another's identity — the failure ADR-0033's four states exist
    // to prevent, and the one a reader cannot detect from the screen.
    //
    // `repoint()`, not `applySnapshot([], 0)`. The latter was the first attempt and clears nothing: a
    // snapshot of zero rows is an empty DELTA — no upserts, no deletes — so the store keeps every row
    // it had and merely learns that the total is 0. The stale row then rendered the moment the new
    // echo said `found`, before its first delta arrived. `repoint` is the primitive ADR-0016 already
    // added for exactly this — the atomic clear of a re-snapshot, without entering gap recovery,
    // because a re-scope is healthy rather than a loss.
    store.repoint();
    if (clauses === undefined) {
      state = 'unset';
      render();
      return;
    }
    state = 'loading';
    render();
    const spec: SubscribeSpec = {
      tableRef: table ?? '',
      sort: [],
      first: 0,
      last: 0, // one row is the whole point; a viewport of one is not an optimisation
      cadenceMs: 100,
      filter: serializeFilter({ clauses }),
    };
    const opened = connection.subscribe(spec);
    channel = opened;
    offs.push(
      opened.onSubscribed((info) => {
        if (mine !== generation) {
          return;
        }
        schemaIds = info.schema.map((column) => column.id);
        state = info.totalRows === 0 ? 'not-found' : 'found';
        render();
      }),
      opened.onDelta((delta) => {
        if (mine !== generation) {
          return;
        }
        store.applyDelta(delta);
        // The echo's `totalRows` is the answer at subscribe time; a row can arrive or vanish after
        // it, and a record view that never revisited the question would keep saying "no longer
        // available" about a process that has just appeared.
        if (state !== 'unset') {
          state = store.total() === 0 ? 'not-found' : 'found';
          // Re-render HERE and not only through `store.onChange`: that listener fires during the
          // store's flush, which is inside `applyDelta` above — so it paints the state as it was a
          // line earlier. The row would land in the DOM behind a "no longer available" message.
          render();
        }
      }),
      store.onChange(render)
    );
  };

  /**
   * The ONE writer path: a control and a `parameter` reaction both land here (ADR-0033 §1).
   *
   * A write is a WHOLE ANSWER, never a patch. Merging a partial write into the values already held
   * would scope a composite key assembled from two different contexts — half of what just arrived,
   * half of whatever was there before, which is a record that never existed. Publish makes a partial
   * `parameter` rule unpublishable; this is the same rule at the sink, where the sink can see it: a
   * write that does not cover every declared param is ignored rather than half-applied.
   */
  const setParams = (next: Readonly<Record<string, string>>): void => {
    const complete: Record<string, string> = {};
    for (const name of Object.keys(declared)) {
      const value = next[name];
      if (value === undefined) {
        return; // not a whole answer for this view — ignore it rather than compose one
      }
      complete[name] = value;
    }
    if (Object.keys(complete).every((name) => values[name] === complete[name])) {
      return; // re-delivering the same context must not re-open a subscription
    }
    values = complete;
    host?.setViewState({ params: values } satisfies RecordViewState);
    resubscribe();
  };

  resubscribe();

  return {
    params: { set: setParams },
    dispose: () => {
      for (const off of offs) {
        off();
      }
      channel?.unsubscribe();
      storeFrame.dispose();
      store.repoint();
      container.replaceChildren();
    },
  };
}
