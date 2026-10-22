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
  resolveFormatter,
  type ColumnFormat,
  serializeFilter,
  type ColumnFormatter,
  type TableViewConfig,
} from '@soliscode/components';
import {
  PanelStore,
  coldPaintSupport,
  type ConnectionClient,
  type FrameScheduler,
  type PanelRow,
  type SubscribeSpec,
  type SubscriptionState,
} from '@soliscode/connection';

import type { ParamChoiceSource, ViewModel, ViewParam } from './interpreter.js';
import type { ParamSink } from './link-coordinator.js';
import { splitViewScope, type ViewScope } from './view-scope.js';
import type { MountedView, PanelHost } from './panel-host.js';
import { createElement } from 'react';

import { ParamControl, type ParamChoice } from './param-control.js';
import type { MountPortal } from './portal-mount.js';

/**
 * One param control's option feed.
 *
 * Named once rather than spelled inline at each use: the two spellings had already drifted apart
 * within this file, which is how a field added to one of them fails to exist on the other.
 */
interface ChoiceFeed {
  rows: PanelRow[];
  busy: boolean;
  truncated: boolean;
  refused?: string;
  /** The OPTION table's formatters — a different table from the view's, with its own schema. */
  formatters?: Map<string, ColumnFormatter>;
}

/** What the view is showing, which is not the same question as what its store holds. */
type RecordState = 'unset' | 'loading' | 'found' | 'not-found' | 'refused';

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
 * The formatters for a record view's fields: the declared `format` where the view gives one, the
 * column's type otherwise (ADR-0034 §4).
 *
 * Built once, when the schema arrives — not per render. A record view redraws on every delta, and a
 * pattern re-parsed per redraw is exactly the per-cell cost this design exists to avoid. It is also
 * why the declared format is folded in HERE rather than read off the column model at paint time: the
 * model is resolved per render, and the formatter has to outlive that.
 */
function resolveViewFormatters(
  schema: readonly { id: string; type?: number }[],
  view: ViewModel
): Map<string, ColumnFormatter> {
  const declared = new Map<string, ColumnFormat>();
  for (const column of view.tableConfig?.columns ?? []) {
    if (column.format !== undefined) {
      declared.set(column.ref, column.format);
    }
  }
  return new Map(
    schema.map((column) => [column.id, resolveFormatter(column.type, declared.get(column.id))])
  );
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
  host?: PanelHost,
  /**
   * Where a param's control renders (1.12): the view TOOLBAR strip, so a one-view panel folds it into
   * the panel header exactly as #158 folds the toolbar. Absent ⇒ params are link-driven only, which
   * is also what a view declaring no control gets.
   */
  controls?: { toolbarHost: HTMLElement; mountPortal: MountPortal }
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
  /**
   * Whether the store has run a frame since the last re-point (#260). The re-point CLEAR rides the
   * store's next frame like everything else, so until that frame the store still holds the PREVIOUS
   * scope's row — and the new echo can already have said `found`. Rendering the store then shows one
   * process under another's pid. Cleared where the re-point is queued, set by the frame that runs it.
   */
  let storeCurrent = false;
  let refusal = '';
  let schemaIds: string[] = [];
  /**
   * One formatter per column (ADR-0034 §4), rebuilt with the schema it was resolved from.
   *
   * This view kept only column IDS before: enough to name a field, not enough to render one — which
   * is why it repeated the grid's defect independently, rendering a `timestamp` as an epoch here too.
   */
  let formatters = new Map<string, ColumnFormatter>();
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
   * delta from the previous generation puts the old record back on screen. It guards the store's
   * re-snapshot ARM too (#262): a stale arm would drop this generation's queued deltas.
   */
  let generation = 0;
  /**
   * Re-render the controls when the VALUES change, not only when their option feed ticks.
   *
   * Without this the control renders the value it was mounted with for as long as the panel is open:
   * the record follows a link and the dropdown does not, which is the two-state symptom this design
   * exists to make impossible — arriving not through two pieces of state, but through one piece of
   * state and one surface that never re-reads it. Caught twice at once: by the e2e assertion on the
   * control's own text, and by the unit test for the injected value.
   */
  let onValuesChanged: () => void = () => undefined;
  const offs: Array<() => void> = [];

  /** This view's scope, split between the two channels (ADR-0035 §1). Shared with the table view. */
  const scopeOf = (): ViewScope | undefined => splitViewScope(declared, values, view.sourceParams);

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
    if (state === 'refused') {
      // A FIFTH state, and ADR-0033 named four. The four are answers about the data; a refused
      // subscription is not an answer at all, and without this it is indistinguishable from
      // `loading` — the panel simply says "Loading…" forever, which is the one outcome a
      // four-state view was supposed to make impossible. Found when a flaky run left the panel
      // loading and nothing on screen could say whether it was slow or refused.
      body.replaceChildren(message('Cannot show this record', refusal));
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
    const row = storeCurrent ? store.rows()[0] : undefined;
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
      // The SHARED formatter, not this file's own stringifier — which is how the grid's defect
      // reached this view in the first place (ADR-0034).
      dd.textContent = (formatters.get(column.id) ?? resolveFormatter(undefined)).text(
        row.fields[column.id]
      );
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
    const scope = scopeOf();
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
    storeCurrent = false;
    if (scope === undefined) {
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
      // The two channels, told apart by the question they answer (ADR-0035 §1). A source param says
      // WHICH DATA EXISTS and must reach the source; a clause narrows data that already does. Sending
      // a source param as a clause is how a scope gets applied on the server and never on the source.
      filter: scope.clauses.length > 0 ? serializeFilter({ clauses: scope.clauses }) : '',
      ...(Object.keys(scope.params).length > 0 ? { params: scope.params } : {}),
    };
    /**
     * Whether `total` rows is a FINAL answer, or a view that has not been told enough yet.
     *
     * <p>Zero rows is `not-found` only on all three of: the server said something, it was not
     * pending, and it was not incomplete (ADR-0035 slice 3b-i). Any of those missing and the view
     * stays LOADING, because:
     *
     * <ul>
     *   <li>nothing said — a cold scope's materialisation is empty, so "no such record" and "nobody
     *       has looked yet" are the same zero;</li>
     *   <li>pending — some scope this subscription reads has not answered, so it has no authority
     *       to call the absence final;</li>
     *   <li>incomplete — the rows held are a PREFIX, and a prefix that happens to be empty is not
     *       an answer about the whole either.</li>
     * </ul>
     *
     * <p>Against a server without the capability this keeps the pre-3b-i behaviour exactly: the echo
     * decides, as it always did. While the connection is still coming up the answer is 'unknown',
     * and a view waits rather than guessing — the wait ends on the first frame, not on a timer.
     */
    function resolve(total: number): RecordState {
      if (total > 0) {
        return 'found';
      }
      if (coldPaint === 'no') {
        return 'not-found';
      }
      if (coldPaint === 'unknown' || dataState.kind !== 'known') {
        return 'loading';
      }
      return dataState.pending || dataState.incomplete ? 'loading' : 'not-found';
    }

    const opened = connection.subscribe(spec);
    channel = opened;
    // LATCHED PER GENERATION (ADR-0035 slice 3b-i). Sampled once, here, so a view never changes
    // machines underneath itself: a reconnect that advertises a different capability set produces a
    // fresh subscription generation through the re-subscribe path, and that is where the new answer
    // is taken. 'unknown' means the connection is still coming up — absent capabilities are not the
    // same as a server that lacks them, which is the trap this latch exists to avoid.
    // LATCHED ONCE ANSWERED, resampled until then. 'unknown' means the connection is still coming
    // up, and latching THAT would strand the view at loading forever — a wait with no end is not a
    // safer answer than a wrong one, it is a worse one. Once the connection has said yes or no, the
    // answer is fixed for this generation so the view never changes machines underneath itself.
    let coldPaint = coldPaintSupport(connection.status());
    const settleColdPaint = (): void => {
      if (coldPaint === 'unknown') {
        coldPaint = coldPaintSupport(connection.status());
      }
    };
    let dataState: SubscriptionState['data'] = { kind: 'unknown' };
    // The SERVER's row count for this subscription, as of the latest frame it sent — the number every
    // decision below is taken from (#260). Not `store.total()`: `applyDelta` only queues, and the store
    // applies on its next scheduler frame (rAF, or the 250ms fallback) — always after this code runs —
    // so read right after a delta it is the total from BEFORE that delta. Deciding from it
    // said `not-found` for a row the server had just sent, and nothing revisited the answer unless
    // another delta came — which, for an idle process, none does. SUBSCRIBED and every DELTA carry
    // the total, so the protocol already says what the store will say one frame later.
    let serverTotal = 0;
    offs.push(
      opened.onSubscribed((info) => {
        if (mine !== generation) {
          return;
        }
        // Commit an armed gap re-snapshot (below): this echo opens the new epoch, so the next frame
        // drops every pre-gap row before applying the new ones — even when there are none. A no-op
        // unless one is armed, so a generation's first echo is unaffected (#262).
        store.commitResnapshot();
        settleColdPaint();
        schemaIds = info.schema.map((column) => column.id);
        formatters = resolveViewFormatters(info.schema, view);
        serverTotal = info.totalRows;
        state = resolve(serverTotal);
        render();
      }),
      opened.onResnapshot(() => {
        if (mine !== generation) {
          return;
        }
        // A fresh WELCOME or a resume gap makes the worker re-SUBSCRIBE on this same channel, so
        // everything the old binding said about these rows is stale — including the authority to
        // call zero rows final. Keeping it would let a pre-gap "not pending" resolve the NEXT
        // subscription's empty echo before its greeting arrives, which is the cold paint this
        // machine exists to prevent, one reconnect later.
        dataState = { kind: 'unknown' };
        // ARM the store's swap, as every other PanelStore consumer does: drop queued pre-gap deltas,
        // keep the held row rendered until the re-SUBSCRIBED echo commits. Without it nothing ever
        // removed a key that left the scope during the gap — the new epoch never mentions it, so no
        // delete arrives — and `rows()[0]` could go on showing it (#262).
        store.beginResnapshot();
        settleColdPaint();
      }),
      opened.onState((next) => {
        if (mine !== generation) {
          return;
        }
        settleColdPaint();
        dataState = next.data;
        // Re-decide: the authority to call zero rows final is exactly what may have just arrived.
        if (state === 'loading' || state === 'not-found') {
          state = resolve(serverTotal);
          render();
        }
      }),
      opened.onReject((rejection) => {
        if (mine !== generation) {
          return;
        }
        if (rejection.stale) {
          // The stream is gone, not refused: the table's output schema changed, or a `principal`
          // param's claim moved under us (#197). Reload through the shell so the view remounts and
          // re-subscribes, which is what table-view and chart-view already do — without this a
          // record view showed "re-subscribe to <table>" as a permanent refusal and never did.
          // Record views are exactly the kind #180 gave view params to, so they are a first-class
          // consumer of a scoped table.
          queueMicrotask(() => {
            host?.requestReload();
          });
          return;
        }
        refusal = rejection.message || 'The server refused this subscription.';
        state = 'refused';
        render();
      }),
      opened.onDelta((delta) => {
        if (mine !== generation) {
          return;
        }
        store.applyDelta(delta);
        serverTotal = delta.totalRows;
        // The echo's `totalRows` is the answer at subscribe time; a row can arrive or vanish after
        // it, and a record view that never revisited the question would keep saying "no longer
        // available" about a process that has just appeared.
        if (state !== 'unset') {
          state = resolve(serverTotal);
          // Re-render now for the STATE; the row itself renders when the store's frame applies it
          // (`store.onChange` below). Until then `found` with no row shows "Loading…" — and never the
          // previous scope's row, which `storeCurrent` withholds until the clear's frame has run. An
          // earlier comment here said the store flushed inside `applyDelta`; it does not (#260).
          render();
        }
      }),
      store.onChange(() => {
        // The first frame after a re-point runs its clear BEFORE any delta queued behind it, so from
        // here on the store holds only this generation's rows.
        storeCurrent = true;
        render();
      })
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
    onValuesChanged();
    resubscribe();
  };

  /**
   * The choice feed behind a param's control: a SECOND subscription, over the option table.
   *
   * Bounded by the declared `limit` and ordered by the declared `orderBy`, both required by the
   * schema — an unbounded list over a 10 000-row table is a data-plane cost hidden inside a UI
   * control, and the data layer has no column projection, so these rows arrive whole.
   */
  const mountControls = (): (() => void) => {
    if (controls === undefined) {
      return () => undefined;
    }
    const withControl = Object.entries(declared).filter(([, param]) => param.control !== undefined);
    if (withControl.length === 0) {
      return () => undefined;
    }
    const strip = document.createElement('div');
    strip.className = 'sc-param-controls';
    strip.style.cssText = 'display:flex;align-items:center;gap:12px;padding:2px 8px';
    // FIRST child of the toolbar host, so the control sits before the actions (ADR-0033 §2). The
    // action toolbar renders through a React portal into the same host and leaves siblings it did not
    // create alone, so position is decided here rather than by which of us renders first.
    controls.toolbarHost.insertBefore(strip, controls.toolbarHost.firstChild);
    const portal = controls.mountPortal(`${view.id}:params`, strip);

    /** Per-param option state, fed by that param's own subscription. */
    const feeds = new Map<string, ChoiceFeed>();
    const offs: Array<() => void> = [];

    const renderControls = (): void => {
      portal.render(
        withControl.map(([name, param]) => {
          const source = param.control?.from;
          const feed = feeds.get(name);
          const current = values[name];
          const choices: ParamChoice[] = [];
          const seen = new Set<string>();
          const optionFormatter = (columnId: string): ColumnFormatter =>
            feed?.formatters?.get(columnId) ?? resolveFormatter(undefined);
          for (const row of feed?.rows ?? []) {
            // The VALUE is the raw carrier: it is written into the param and scopes a subscription,
            // so a formatted one would filter on text the server has never stored. The LABEL is the
            // formatted text, because it is the only part a person reads.
            const value = optionFormatter(source?.value ?? '').raw(row.fields[source?.value ?? '']);
            // First wins, in `orderBy` order, so the list is a function of the data rather than of
            // arrival timing.
            if (value === '' || seen.has(value)) {
              continue;
            }
            seen.add(value);
            choices.push({
              value,
              label:
                optionFormatter(source?.label ?? '').text(row.fields[source?.label ?? '']) || value,
            });
          }
          if (current !== undefined && !seen.has(current)) {
            // The case that would otherwise break the one-state claim: a list capped at the top N,
            // and a link delivering a value outside it. Without this the record renders the process
            // while the control renders nothing — two states for one fact, in the one place this ADR
            // promised that could not happen. Labelled BY THE VALUE, because `from.label` is a column
            // on the OPTION table, which need not exist on the view's own.
            choices.unshift({ value: current, label: current, injected: true });
          }
          // `createElement`, not a direct call: calling a component returns its OUTPUT, so the
          // element React (and a test) sees carries the rendered span's props rather than the ones
          // passed in — and `key` would mean nothing. This file is `.ts`, so this is the JSX.
          return createElement(ParamControl, {
            key: name,
            label: param.control?.label ?? name,
            choices,
            value: current,
            busy: feed?.busy ?? true,
            ...(feed?.refused === undefined ? {} : { refused: feed.refused }),
            ...(feed?.truncated === true && source !== undefined
              ? { truncatedAt: source.limit }
              : {}),
            onPick: (picked: string) => {
              // The WHOLE set with this one change: a write is an answer, not a patch (§1), and for a
              // composite key "the user changed this field" means the others still stand.
              setParams({ ...values, [name]: picked });
            },
          });
        })
      );
    };

    for (const [name, param] of withControl) {
      const source = param.control?.from;
      if (source === undefined) {
        continue;
      }
      feeds.set(name, { rows: [], busy: true, truncated: false });
      offs.push(openChoiceFeed(name, source, feeds, renderControls));
    }
    renderControls();
    onValuesChanged = renderControls;
    return () => {
      onValuesChanged = () => undefined;
      for (const off of offs) {
        off();
      }
      portal.dispose();
      strip.remove();
    };
  };

  /** One param's option subscription. Returns its disposer. */
  const openChoiceFeed = (
    name: string,
    source: ParamChoiceSource,
    feeds: Map<string, ChoiceFeed>,
    onChange: () => void
  ): (() => void) => {
    const feedFrame = frames.member();
    const feedStore = new PanelStore(feedFrame.raf);
    let feedFormatters = new Map<string, ColumnFormatter>();
    const channelOfFeed = connection.subscribe({
      tableRef: source.table,
      sort: [{ column: source.orderBy.column, dir: source.orderBy.direction }],
      first: 0,
      last: source.limit - 1,
      cadenceMs: 250, // a choice list is read at open, not watched — a slower cadence is honest
    });
    const apply = (): void => {
      feeds.set(name, {
        rows: feedStore.rows(),
        formatters: feedFormatters,
        busy: false,
        // A later answer clears a refusal: a re-subscribe after a transient rejection should leave
        // the control usable rather than latched on the failure.
        // `total` is the SERVER's count for the whole table, so this says "there is more than you can
        // see" rather than "the array is full", which would also be true of a table with exactly N rows.
        truncated: feedStore.total() > source.limit,
      });
      onChange();
    };
    // Gap recovery, as for the record's own store above (#262): without it an option that left the
    // table or the top-N window during a resume gap gets no delete and stays in the dropdown — and
    // picking it re-scopes the record to something that is gone.
    const offResnapshot = channelOfFeed.onResnapshot(() => {
      feedStore.beginResnapshot();
    });
    const offSubscribed = channelOfFeed.onSubscribed((info) => {
      feedStore.commitResnapshot();
      feedFormatters = new Map(
        info.schema.map((column) => [column.id, resolveFormatter(column.type)])
      );
      apply();
    });
    // The SAME gap the record itself had one level up, and it took a review to see that fixing it
    // there had not fixed it here: a refused option subscription leaves the dropdown `busy` forever,
    // which reads as "still loading" for as long as the panel is open. A control that cannot offer
    // choices has to say so — an empty list that never resolves is the shape of a working control
    // with nothing in it.
    const offReject = channelOfFeed.onReject((rejection) => {
      if (rejection.stale) {
        // Same reasoning as the record's own subscription above, one level down: a dropdown left
        // showing "The server refused this list" forever is worse than a reload. Heavier than
        // strictly needed for an options feed, and deliberately the same path as every other view
        // kind — the alternative is a third way of recovering a dead stream.
        queueMicrotask(() => {
          host?.requestReload();
        });
        return;
      }
      feeds.set(name, {
        rows: [],
        busy: false,
        truncated: false,
        refused: rejection.message || 'The server refused this list.',
      });
      onChange();
    });
    const offDelta = channelOfFeed.onDelta((delta) => {
      feedStore.applyDelta(delta);
    });
    const offChange = feedStore.onChange(apply);
    return () => {
      offResnapshot();
      offSubscribed();
      offReject();
      offDelta();
      offChange();
      channelOfFeed.unsubscribe();
      feedFrame.dispose();
    };
  };

  const disposeControls = mountControls();

  resubscribe();

  return {
    params: { set: setParams },
    dispose: () => {
      disposeControls();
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
