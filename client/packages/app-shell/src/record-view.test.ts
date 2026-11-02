/**
 * The `record` view (ADR-0033, #180 slice 1).
 *
 * The four states are what most of this file is about, and they are four because streaming makes
 * "no rows" ambiguous: a subscription that has not answered yet looks exactly like one that answered
 * "nothing". Collapsing them gives a panel that says "no longer available" while it is still asking,
 * and a param change that shows the OLD record under the NEW value — a wrong answer that looks like
 * a right one, which is the failure this view type is shaped to prevent.
 */
import { createFrameScheduler } from '@soliscode/connection';
import { serializeFilter as serialize } from '@soliscode/components';
import type {
  ConnectionClient,
  DecodedDelta,
  SubscribedInfo,
  SubscribeSpec,
  SubscriptionChannel,
} from '@soliscode/connection';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { mountRecordView } from './record-view.js';
import type { ParamChoice } from './param-control.js';
import type { MountPortal } from './portal-mount.js';
import type { ViewModel } from './interpreter.js';
import type { ConnStatus, SubscriptionState } from '@soliscode/connection';
import type { PanelHost } from './panel-host.js';

interface Harness {
  connection: ConnectionClient;
  specs: SubscribeSpec[];
  updateFilter: ReturnType<typeof vi.fn>;
  unsubscribe: ReturnType<typeof vi.fn>;
  emitSubscribed: (info: SubscribedInfo) => void;
  emitDelta: (delta: DecodedDelta) => void;
  emitResnapshot: () => void;
  emitReject: (rejection: { message: string }) => void;
  emitState: (state: SubscriptionState) => void;
  setStatus: (next: ConnStatus) => void;
  generations: {
    subscribed?: (info: SubscribedInfo) => void;
    delta?: (delta: DecodedDelta) => void;
    released: boolean;
  }[];
}

/**
 * Each `subscribe` hands back an INDEPENDENT channel, as the real client does.
 *
 * Sharing one channel object across subscriptions is a harness lie that hides exactly what this
 * view's re-subscribe path could get wrong: the second registration would silently displace the
 * first, so a stale callback could never be observed firing — the failure mode would be invisible
 * because the harness had already made it impossible.
 */
function harness(): Harness {
  let subscribedCb: ((info: SubscribedInfo) => void) | undefined;
  let deltaCb: ((delta: DecodedDelta) => void) | undefined;
  let resnapshotCb: (() => void) | undefined;
  let rejectCb: ((rejection: { message: string }) => void) | undefined;
  const specs: SubscribeSpec[] = [];
  const updateFilter = vi.fn();
  const unsubscribe = vi.fn();
  const channel = {
    subId: 1,
    onSubscribed: (cb: (info: SubscribedInfo) => void) => {
      subscribedCb = cb;
      return () => undefined;
    },
    onDelta: (cb: (delta: DecodedDelta) => void) => {
      deltaCb = cb;
      return () => undefined;
    },
    onResnapshot: (cb: () => void) => {
      resnapshotCb = cb;
      return () => undefined;
    },
    onReject: (cb: (rejection: { message: string }) => void) => {
      rejectCb = cb;
      return () => undefined;
    },
    refresh: vi.fn(() => Promise.resolve('applied' as const)),
    onState: (cb: (state: SubscriptionState) => void) => {
      stateCb = cb;
      return () => undefined;
    },
    updateFilter,
    updateSort: vi.fn(),
    updateExpanded: vi.fn(),
    setViewport: vi.fn(),
    unsubscribe,
  } as unknown as SubscriptionChannel;
  /** Every generation's callbacks, so a test can fire a STALE one deliberately. */
  let stateCb: ((state: SubscriptionState) => void) | undefined;
  const generations: {
    subscribed?: (info: SubscribedInfo) => void;
    delta?: (delta: DecodedDelta) => void;
    released: boolean;
  }[] = [];
  // The cold-paint capability is sampled once per subscription generation (ADR-0035 slice 3b-i),
  // so a harness that cannot vary it cannot test the machine it gates.
  let status: ConnStatus = { state: 'connected', capabilities: ['sub-state-pending'] };
  const connection = {
    status: () => status,
    subscribe: (spec: SubscribeSpec) => {
      specs.push(spec);
      const gen: (typeof generations)[number] = { released: false };
      generations.push(gen);
      return {
        ...channel,
        onSubscribed: (cb: (info: SubscribedInfo) => void) => {
          gen.subscribed = cb;
          subscribedCb = cb;
          return () => {
            gen.released = true;
          };
        },
        onState: (cb: (state: SubscriptionState) => void) => {
          stateCb = cb;
          return () => undefined;
        },
        onDelta: (cb: (delta: DecodedDelta) => void) => {
          gen.delta = cb;
          deltaCb = cb;
          return () => {
            gen.released = true;
          };
        },
      };
    },
  } as unknown as ConnectionClient;
  return {
    connection,
    specs,
    updateFilter,
    unsubscribe,
    emitSubscribed: (info) => subscribedCb?.(info),
    emitDelta: (delta) => deltaCb?.(delta),
    emitResnapshot: () => resnapshotCb?.(),
    emitReject: (rejection) => rejectCb?.(rejection),
    emitState: (state) => stateCb?.(state),
    setStatus: (next) => {
      status = next;
    },
    generations,
  };
}

const SCHEMA: SubscribedInfo['schema'] = [
  { id: 'pid', type: 1 },
  { id: 'name', type: 1 },
  // A TYPED column, so a test can tell a formatted value from a stringified carrier. Type 6 is
  // TIMESTAMP (doc 08), whose carrier is epoch microseconds.
  { id: 'startTime', type: 6 },
];

const subscribed = (totalRows: number): SubscribedInfo => ({ schema: SCHEMA, totalRows });

const rows = (pairs: [string, string][], total = pairs.length): DecodedDelta => ({
  upserts: pairs.map(([pid, name], index) => ({ key: pid, index, fields: { pid, name } })),
  patches: [],
  deletes: [],
  moves: [],
  totalRows: total,
});

const row = (pid: string, name: string): DecodedDelta => ({
  upserts: [{ key: pid, index: 0, fields: { pid, name } }],
  patches: [],
  deletes: [],
  moves: [],
  totalRows: 1,
});

function recordView(overrides: Partial<ViewModel> = {}): ViewModel {
  return {
    id: 'detail',
    type: 'record',
    table: 'processes',
    columns: [],
    defaultSort: [],
    params: { pid: { scopes: 'pid' } },
    ...overrides,
  };
}

/** A host whose persisted state and writes the tests can read back. */
function host(initial?: unknown): PanelHost & { saved: unknown[] } {
  const saved: unknown[] = [];
  return {
    initialViewState: initial,
    setViewState: (state: unknown) => saved.push(state),
    saved,
  } as unknown as PanelHost & { saved: unknown[] };
}

let container: HTMLElement;
// A synchronous frame clock: the store flushes in the same tick, so a test can assert what is on
// screen without a fake timer between the delta and the DOM.
const frames = createFrameScheduler({
  raf: (cb: () => void) => {
    cb();
    return 0;
  },
});

beforeEach(() => {
  container = document.createElement('div');
  document.body.append(container);
});
afterEach(() => {
  container.remove();
});

const state = (): string | undefined =>
  container.querySelector<HTMLElement>('[data-testid="record-view"]')?.dataset['state'];
const valueOf = (column: string): string | undefined =>
  container.querySelector(`[data-value="${column}"]`)?.textContent ?? undefined;

/** A record view whose param carries a dropdown fed from another table (ADR-0033 §2, 1.12). */
function controlledView(limit = 3): ViewModel {
  return recordView({
    params: {
      pid: {
        scopes: 'pid',
        control: {
          kind: 'dropdown',
          label: 'Process',
          from: {
            table: 'processes',
            value: 'pid',
            label: 'name',
            orderBy: { column: 'cpuPercent', direction: 'desc' },
            limit,
          },
        },
      },
    },
  });
}

/** A portal that records what was rendered, so the control's props can be asserted directly. */
function portalSpy(): { mountPortal: MountPortal; rendered: () => unknown } {
  let last: unknown;
  return {
    mountPortal: () => ({
      render: (node: unknown) => {
        last = node;
      },
      dispose: () => undefined,
    }),
    rendered: () => last,
  };
}

/** The choices the control was last handed, flattened for assertion. */
function choicesOf(rendered: unknown): ParamChoice[] {
  const first = (rendered as { props?: { choices?: ParamChoice[] } }[] | undefined)?.[0];
  return first?.props?.choices ?? [];
}

describe('the param control choice feed (ADR-0033 §2)', () => {
  it('opens a SECOND subscription, ordered and bounded as declared', () => {
    // The option list is a real subscription, and its cost is authored rather than defaulted: the
    // data layer has no column projection, so an unbounded list over a large table would arrive
    // whole, inside what looks like a UI control.
    const h = harness();
    const toolbarHost = document.createElement('div');
    const spy = portalSpy();
    const mounted = mountRecordView(container, controlledView(3), h.connection, frames, undefined, {
      toolbarHost,
      mountPortal: spy.mountPortal,
      viewKey: 'p/v',
    });
    expect(h.specs).toHaveLength(1); // the feed; the record itself has no param value yet
    expect(h.specs[0]?.tableRef).toBe('processes');
    expect(h.specs[0]?.sort).toEqual([{ column: 'cpuPercent', dir: 'desc' }]);
    expect(h.specs[0]?.last).toBe(2); // limit 3 → viewport 0..2
    expect(h.specs[0]?.filter).toBeUndefined();
    mounted.dispose();
  });

  it('renders the CURRENT value even when the bounded list lacks it, marked as injected', () => {
    // The case that would otherwise break the one-state claim, and the one e2e cannot reach on
    // demand: a list capped at the top N, and a link delivering a value outside it. Without the
    // injection the record renders a process while the control renders nothing — two states for one
    // fact, in the one place ADR-0033 promised that could not happen.
    const h = harness();
    const toolbarHost = document.createElement('div');
    const spy = portalSpy();
    const mounted = mountRecordView(container, controlledView(2), h.connection, frames, undefined, {
      toolbarHost,
      mountPortal: spy.mountPortal,
      viewKey: 'p/v',
    });
    h.emitDelta(
      rows([
        ['10', 'java'],
        ['11', 'node'],
      ])
    );
    h.emitSubscribed(subscribed(2));
    mounted.params.set({ pid: '999' }); // outside the list

    const choices = choicesOf(spy.rendered());
    expect(choices[0]).toEqual({ value: '999', label: '999', injected: true });
    // Labelled BY THE VALUE, deliberately: `from.label` names a column on the OPTION table, which
    // need not exist on the view's own, so anything cleverer is a cross-table guess.
    expect(choices.map((c) => c.value)).toEqual(['999', '10', '11']);
    mounted.dispose();
  });

  it('does NOT inject a value the list already has', () => {
    const h = harness();
    const toolbarHost = document.createElement('div');
    const spy = portalSpy();
    const mounted = mountRecordView(container, controlledView(2), h.connection, frames, undefined, {
      toolbarHost,
      mountPortal: spy.mountPortal,
      viewKey: 'p/v',
    });
    h.emitDelta(
      rows([
        ['10', 'java'],
        ['11', 'node'],
      ])
    );
    h.emitSubscribed(subscribed(2));
    mounted.params.set({ pid: '11' });
    const choices = choicesOf(spy.rendered());
    expect(choices.filter((c) => c.injected === true)).toEqual([]);
    expect(choices.map((c) => c.value)).toEqual(['10', '11']);
    mounted.dispose();
  });

  it('de-duplicates first-wins, so the list is a function of the data not of arrival order', () => {
    const h = harness();
    const toolbarHost = document.createElement('div');
    const spy = portalSpy();
    const mounted = mountRecordView(container, controlledView(4), h.connection, frames, undefined, {
      toolbarHost,
      mountPortal: spy.mountPortal,
      viewKey: 'p/v',
    });
    // DISTINCT row keys with a repeated VALUE: same-keyed rows are ONE row to the store, so a
    // fixture reusing the key would be testing the store's upsert rather than this de-duplication.
    h.emitDelta({
      upserts: [
        { key: 'a', index: 0, fields: { pid: '10', name: 'java' } },
        { key: 'b', index: 1, fields: { pid: '10', name: 'java-again' } },
        { key: 'c', index: 2, fields: { pid: '11', name: 'node' } },
      ],
      patches: [],
      deletes: [],
      moves: [],
      totalRows: 3,
    });
    h.emitSubscribed(subscribed(3));
    const choices = choicesOf(spy.rendered());
    expect(choices.map((c) => c.label)).toEqual(['java', 'node']);
    mounted.dispose();
  });

  it("says the list was CUT SHORT, from the server's total rather than the array length", () => {
    // "The array is full" is also true of a table with exactly `limit` rows. The server's count is
    // what distinguishes "there is more than you can see" from "that is all there is".
    const h = harness();
    const toolbarHost = document.createElement('div');
    const spy = portalSpy();
    const mounted = mountRecordView(container, controlledView(2), h.connection, frames, undefined, {
      toolbarHost,
      mountPortal: spy.mountPortal,
      viewKey: 'p/v',
    });
    h.emitDelta(
      rows(
        [
          ['10', 'java'],
          ['11', 'node'],
        ],
        50
      )
    );
    h.emitSubscribed(subscribed(50));
    const props = (spy.rendered() as { props?: { truncatedAt?: number } }[])[0]?.props;
    expect(props?.truncatedAt).toBe(2);
    mounted.dispose();
  });

  it('says the choice list was REFUSED rather than spinning forever', () => {
    // The same gap the record itself had one level up — and fixing it there did not fix it here,
    // which is what a review is for. A refused option subscription left the dropdown `busy` for as
    // long as the panel was open, and an empty list that never resolves looks exactly like a working
    // control with nothing in it.
    const h = harness();
    const toolbarHost = document.createElement('div');
    const spy = portalSpy();
    const mounted = mountRecordView(container, controlledView(3), h.connection, frames, undefined, {
      toolbarHost,
      mountPortal: spy.mountPortal,
      viewKey: 'p/v',
    });
    h.emitReject({ message: 'unknown table: opts' });
    const props = (spy.rendered() as { props?: { busy?: boolean; refused?: string } }[])[0]?.props;
    expect(props?.refused).toBe('unknown table: opts');
    expect(props?.busy).toBe(false);
    mounted.dispose();
  });

  it('a param with NO control opens no second subscription', () => {
    const h = harness();
    const toolbarHost = document.createElement('div');
    const spy = portalSpy();
    const mounted = mountRecordView(container, recordView(), h.connection, frames, undefined, {
      toolbarHost,
      mountPortal: spy.mountPortal,
      viewKey: 'p/v',
    });
    expect(h.specs).toHaveLength(0);
    mounted.dispose();
  });

  it('two controlled key params: a pick is a DRAFT until the picks cover the key (#323)', () => {
    // Without the draft no single pick is a whole answer, so a composite-key record with two
    // dropdowns and no link could never leave UNSET. The sink still only ever sees whole answers.
    const h = harness();
    const spy = portalSpy();
    const dropdown = (label: string, value: string) => ({
      kind: 'dropdown' as const,
      label,
      from: {
        table: 'processes',
        value,
        label: 'name',
        orderBy: { column: 'cpuPercent', direction: 'desc' as const },
        limit: 5,
      },
    });
    const view = recordView({
      params: {
        pid: { scopes: 'pid', control: dropdown('Process', 'pid') },
        started: { scopes: 'startTime', control: dropdown('Started', 'startTime') },
      },
    });
    const mounted = mountRecordView(container, view, h.connection, frames, undefined, {
      toolbarHost: document.createElement('div'),
      mountPortal: spy.mountPortal,
      viewKey: 'p/v',
    });
    const controls = (): { value?: string; onPick: (v: string) => void }[] =>
      (spy.rendered() as { props: { value?: string; onPick: (v: string) => void } }[]).map(
        (element) => element.props
      );
    const recordSpecs = (): number => h.specs.filter((spec) => spec.filter !== undefined).length;

    controls()[0]?.onPick('4821');
    expect(recordSpecs()).toBe(0);
    expect(state()).toBe('unset');
    expect(controls().map((control) => control.value)).toEqual(['4821', undefined]);
    controls()[1]?.onPick('1000');
    expect(recordSpecs()).toBe(1);
    expect(h.specs.find((spec) => spec.filter !== undefined)?.filter).toBe(
      serialize({
        clauses: [
          { column: 'pid', op: 'eq', values: ['4821'] },
          { column: 'startTime', op: 'eq', values: ['1000'] },
        ],
      })
    );
    mounted.dispose();
  });
});

describe('mountRecordView', () => {
  it('opens NO subscription with an unset param, and says so', () => {
    // Unset is a state, not a default: an arbitrary starting row is a wrong answer that looks like a
    // right one, so the view asks for nothing until it is told what to show.
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    expect(h.specs).toHaveLength(0);
    expect(state()).toBe('unset');
    mounted.dispose();
  });

  it('subscribes scoped to the param, and renders the row', () => {
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '4821' });
    expect(h.specs).toHaveLength(1);
    expect(h.specs[0]?.filter).toBe(
      serialize({ clauses: [{ column: 'pid', op: 'eq', values: ['4821'] }] })
    );
    // A viewport of ONE: a record view shows one row, so asking for fifty is asking the server for
    // work whose only possible use is to be discarded.
    expect(h.specs[0]?.last).toBe(0);
    expect(state()).toBe('loading');
    h.emitSubscribed(subscribed(1));
    h.emitDelta(row('4821', 'java'));
    expect(state()).toBe('found');
    expect(valueOf('name')).toBe('java');
    mounted.dispose();
  });

  it('distinguishes NOT-FOUND from loading — the state streaming makes ambiguous', () => {
    // Zero rows *observed so far* is not zero rows: before the echo the answer is unknown, and a view
    // that says "no longer available" while it is still asking is lying to the reader.
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '9999' });
    expect(state()).toBe('loading');
    h.emitSubscribed(subscribed(0));
    // Since 3b-i the echo alone no longer decides when the server promised the cold-paint contract:
    // the view waits for the authority to call zero rows final, and gets it here immediately.
    h.emitState({
      health: 'live',
      incomplete: false,
      data: { kind: 'known', incomplete: false, pending: false },
    });
    expect(state()).toBe('not-found');
    // …and it names the value, because "not found" without it reads exactly like "nothing selected".
    expect(container.textContent).toContain('9999');
    mounted.dispose();
  });

  it('CLEARS the previous row on a param change, before the new snapshot lands', () => {
    // The failure this view type is shaped to prevent: holding the old record under the new value
    // shows one process labelled as another, and nothing on screen says so.
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '4821' });
    h.emitSubscribed(subscribed(1));
    h.emitDelta(row('4821', 'java'));
    expect(valueOf('name')).toBe('java');

    mounted.params.set({ pid: '5150' });
    expect(state()).toBe('loading');
    expect(valueOf('name')).toBeUndefined(); // the OLD row is gone, not still on screen

    // …and gone from the STORE, not merely hidden behind the loading message. This half is what the
    // first version missed: it asserted the render, which shows a message in `loading` whatever the
    // store holds, so it passed against a "clear" that cleared nothing. The stale row then appeared
    // the instant the new echo said `found` — before a single row of the new scope had arrived.
    h.emitSubscribed(subscribed(1));
    expect(valueOf('name')).toBeUndefined();
    mounted.dispose();
  });

  it('RE-SUBSCRIBES on a param change rather than updating the live filter', () => {
    // This test asserted the opposite first, and running it against a real server is what settled
    // the question: `SUBSCRIBE_UPDATE` produces no fresh `SUBSCRIBED` echo (the worker emits one only
    // for a real SUBSCRIBE, and `resnapshot` only on gap recovery), so a re-filtered view never
    // learns that the answer for its NEW scope is complete and sits in `loading` forever. A grid does
    // not care; a record view, which must tell loading from not-found, cannot work without it.
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '4821' });
    mounted.params.set({ pid: '5150' });
    expect(h.specs).toHaveLength(2);
    expect(h.specs[1]?.filter).toBe(
      serialize({ clauses: [{ column: 'pid', op: 'eq', values: ['5150'] }] })
    );
    expect(h.updateFilter).not.toHaveBeenCalled();
    expect(h.unsubscribe).toHaveBeenCalledTimes(1); // the old one is closed, not left running
    mounted.dispose();
  });

  it('returns to FOUND when a row appears after an empty snapshot', () => {
    // The echo's `totalRows` answers at subscribe time only. A process that starts after you scoped
    // to its pid would otherwise leave the panel saying "no longer available" about something that
    // is now on screen in the list beside it.
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '4821' });
    h.emitSubscribed(subscribed(0));
    // Since 3b-i an empty echo leaves the view LOADING until something with the authority to call
    // zero rows final says so — which is a stronger version of this test's own point, not a weaker
    // one: the panel does not say "no longer available" about a process that is about to appear.
    expect(state()).toBe('loading');
    h.emitDelta(row('4821', 'java'));
    expect(state()).toBe('found');
    expect(valueOf('name')).toBe('java');
    mounted.dispose();
  });

  it('ignores a repeat of the value it already holds', () => {
    // A linked panel is re-delivered its source's context on every join and every recompute. Treating
    // each as a change would tear down and re-open the subscription for a value that never moved.
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '4821' });
    h.emitSubscribed(subscribed(1));
    mounted.params.set({ pid: '4821' });
    expect(h.updateFilter).not.toHaveBeenCalled();
    expect(state()).toBe('found');
    mounted.dispose();
  });

  it('IGNORES a write that is not a whole answer — never composing a key from two of them', () => {
    // A write is an answer, not a patch. Accumulating `pid` from one context and `startTime` from
    // another would scope a composite key that no single context ever asserted — a record the user is
    // looking at that never existed. Publish makes such a `parameter` rule unpublishable; this is the
    // same rule at the sink, which can see it. A control writing one field of a composite key sends
    // the whole set with its one change, which is what "the user changed this field" means.
    const h = harness();
    const view = recordView({
      params: { pid: { scopes: 'pid' }, started: { scopes: 'startTime' } },
    });
    const mounted = mountRecordView(container, view, h.connection, frames);

    mounted.params.set({ pid: '4821' });
    expect(h.specs).toHaveLength(0);
    expect(state()).toBe('unset');
    // …and the partial write leaves NOTHING behind: a later complete one is the only thing that
    // scopes, and it scopes on its own values rather than on a merge with the ignored half.
    mounted.params.set({ pid: '4821', started: '1000' });
    expect(h.specs).toHaveLength(1);
    expect(h.specs[0]?.filter).toBe(
      serialize({
        clauses: [
          { column: 'pid', op: 'eq', values: ['4821'] },
          { column: 'startTime', op: 'eq', values: ['1000'] },
        ],
      })
    );
    mounted.dispose();
  });

  it('persists its params, and hydrates from them on the next mount', () => {
    // Persisted rather than reconstructed from the link: the replay that would reconstruct it does
    // not survive the last window closing, and cannot restore a value the user picked locally.
    const h = harness();
    const first = host();
    const mountedA = mountRecordView(container, recordView(), h.connection, frames, first);
    mountedA.params.set({ pid: '4821' });
    expect(first.saved.at(-1)).toEqual({ params: { pid: '4821' } });
    mountedA.dispose();

    const h2 = harness();
    const mountedB = mountRecordView(
      container,
      recordView(),
      h2.connection,
      frames,
      host({ params: { pid: '4821' } })
    );
    // Subscribed on mount, from persisted state alone — no context has arrived.
    expect(h2.specs).toHaveLength(1);
    expect(state()).toBe('loading');
    mountedB.dispose();
  });

  it('hydrates only DECLARED params — a stale document’s leftovers are not this view’s state', () => {
    const h = harness();
    const mounted = mountRecordView(
      container,
      recordView(),
      h.connection,
      frames,
      host({ params: { pid: '4821', gone: 'x' } })
    );
    expect(h.specs[0]?.filter).toBe(
      serialize({ clauses: [{ column: 'pid', op: 'eq', values: ['4821'] }] })
    );
    mounted.dispose();
  });

  it("RELEASES the previous generation's callbacks when it re-subscribes", () => {
    // Codex asked whether a late delta from the OLD scope could flip the new one to `found` and
    // render the previous record under the new params. It cannot, and this is why rather than an
    // assertion that it does not happen: the callbacks are unregistered before the new subscribe, so
    // the client drops a stale message rather than dispatching it. Pinning the RELEASE is what makes
    // that argument checkable — a generation token guarding a callback that can never fire would be
    // a check that cannot fail.
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '4821' });
    h.emitSubscribed(subscribed(1));
    h.emitDelta(row('4821', 'java'));
    mounted.params.set({ pid: '5150' });
    expect(h.generations).toHaveLength(2);
    expect(h.generations[0]?.released).toBe(true);
    expect(h.generations[1]?.released).toBe(false);

    // …and if one somehow arrived anyway, the store is what it would land in — which `repoint` has
    // already emptied, so the worst case is an empty render rather than the wrong record.
    h.generations[0]?.delta?.(row('4821', 'java'));
    h.emitSubscribed(subscribed(1));
    expect(valueOf('pid')).not.toBe('4821');
    mounted.dispose();
  });

  it('says a subscription was REFUSED rather than loading forever', () => {
    // ADR-0033 named four states, all of them answers about the data. A refused subscription is not
    // an answer, and without a state of its own it is indistinguishable from a slow one: the panel
    // says "Loading…" for as long as it is open, which is the single outcome a four-state view was
    // meant to make impossible. Found when a flaky run left a panel loading with nothing on screen
    // able to say whether it was slow or refused.
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '4821' });
    expect(state()).toBe('loading');
    h.emitReject({ message: 'unknown column: pid' });
    expect(state()).toBe('refused');
    expect(container.textContent).toContain('unknown column: pid');
    mounted.dispose();
  });

  it('renders a TYPED column through the shared formatter, not its own stringifier', () => {
    // This view had its own `String(value)` and so repeated the grid's defect independently: a
    // `timestamp` rendered as `1757520220197000` here too (#182). One implementation now, and this
    // asserts the record view is actually calling it rather than agreeing with it by coincidence —
    // which every string-valued fixture in this file does.
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '4821' });
    h.emitSubscribed(subscribed(1));
    const micros = Date.UTC(2026, 8, 10, 17, 43, 40) * 1000;
    h.emitDelta({
      upserts: [
        { key: '4821', index: 0, fields: { pid: '4821', name: 'java', startTime: micros } },
      ],
      patches: [],
      deletes: [],
      moves: [],
      totalRows: 1,
    });
    expect(valueOf('startTime')).toMatch(/^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d$/);
    expect(valueOf('startTime')).not.toBe(String(micros));
    mounted.dispose();
  });

  it('unsubscribes on dispose', () => {
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '4821' });
    mounted.dispose();
    expect(h.unsubscribe).toHaveBeenCalled();
  });
});

describe('cold paint: zero rows is not an answer until something has looked (ADR-0035 slice 3b-i)', () => {
  const known = (pending: boolean, incomplete = false): SubscriptionState => ({
    health: 'live',
    incomplete,
    data: { kind: 'known', incomplete, pending },
  });

  it('holds at loading while the scope is PENDING, and resolves when it is not', () => {
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '4821' });

    // The echo alone must not decide. A scope nobody has demanded yet is an empty materialisation,
    // so "no such record" and "nobody has looked yet" are the same zero — the ambiguity ADR-0033
    // paid to remove, arriving by a different route.
    h.emitSubscribed(subscribed(0));
    expect(state()).toBe('loading');

    h.emitState(known(true));
    expect(state()).toBe('loading');

    h.emitState(known(false));
    expect(state()).toBe('not-found');
    mounted.dispose();
  });

  it('does not call zero rows final while the rows held are a PREFIX', () => {
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '4821' });
    h.emitSubscribed(subscribed(0));

    // Not pending — something looked — but what it holds is TRUNCATED, and a prefix that happens to
    // be empty is not an answer about the whole either. All three conditions, not two: this is the
    // fail-open the design gate found in a two-condition draft.
    h.emitState(known(false, true));
    expect(state()).toBe('loading');
    mounted.dispose();
  });

  it('keeps the pre-3b-i answer when the server never promised the contract', () => {
    const h = harness();
    h.setStatus({ state: 'connected', capabilities: [] } as unknown as ConnStatus);
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '9999' });

    // No capability: the echo decides, exactly as it always did. Waiting for an authority that will
    // never arrive would strand every valid empty subscription at loading — the reverse-direction
    // break a version gate alone does not catch.
    h.emitSubscribed(subscribed(0));
    expect(state()).toBe('not-found');
    mounted.dispose();
  });

  it('waits rather than guessing while the connection is still coming up', () => {
    const h = harness();
    // Capabilities are absent while CONNECTING, not only on an old server — a trap this client has
    // documented once already beside `table-params`. Treating absent as unsupported renders "no
    // longer available" against a CAPABLE server during exactly the cold paint this fixes.
    h.setStatus({ state: 'connecting' } as unknown as ConnStatus);
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '9999' });

    h.emitSubscribed(subscribed(0));
    expect(state()).toBe('loading');
    mounted.dispose();
  });

  it('a row always wins, and a later pending never demotes a view that has one', () => {
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, frames);
    mounted.params.set({ pid: '4821' });
    h.emitSubscribed(subscribed(1));
    h.emitDelta(row('4821', 'java'));
    expect(state()).toBe('found');

    h.emitState(known(true));
    expect(state()).toBe('found');
    mounted.dispose();
  });
});

describe('the answer comes from the SERVER total, not from a store whose frame has not run (#260)', () => {
  // The store APPLIES on its next frame — `applyDelta` only queues. Everywhere else in this file the
  // frame clock is synchronous, which made that invisible: a delta was applied by the time the view
  // read the store's total. In a browser the frame always comes later (the next rAF, or the 250ms
  // fallback), so the view decided from the total BEFORE the delta,
  // said `not-found` for a row the server had just sent, and never revisited it unless another delta
  // came — which, for an idle process, none does.
  const deferredFrames = (): {
    frames: ReturnType<typeof createFrameScheduler>;
    run: () => void;
  } => {
    const queued: (() => void)[] = [];
    return {
      frames: createFrameScheduler({
        raf: (cb: () => void) => {
          queued.push(cb);
          return 0;
        },
      }),
      run: () => {
        for (const cb of queued.splice(0)) {
          cb();
        }
      },
    };
  };
  const known: SubscriptionState = {
    health: 'live',
    incomplete: false,
    data: { kind: 'known', incomplete: false, pending: false },
  };

  it('a first selection whose only delta arrives before the frame is FOUND', () => {
    const clock = deferredFrames();
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, clock.frames);
    mounted.params.set({ pid: '4821' });
    clock.run();
    h.emitSubscribed(subscribed(1));
    h.emitState(known);
    h.emitDelta(row('4821', 'launchd'));
    clock.run();
    expect(state()).toBe('found');
    expect(valueOf('name')).toBe('launchd');
    mounted.dispose();
  });

  it('a RE-POINT to an idle process is FOUND, though the clear ran before its row', () => {
    const clock = deferredFrames();
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, clock.frames);
    mounted.params.set({ pid: '4821' });
    h.emitSubscribed(subscribed(1));
    h.emitState(known);
    h.emitDelta(row('4821', 'java'));
    clock.run();
    expect(state()).toBe('found');

    mounted.params.set({ pid: '5150' });
    clock.run(); // the repoint clear: the store's total is 0 now
    h.emitSubscribed(subscribed(1));
    h.emitState(known);
    h.emitDelta(row('5150', 'idle')); // queued; and no later delta, as for an idle process
    clock.run();
    expect(state()).toBe('found');
    expect(valueOf('name')).toBe('idle');
    mounted.dispose();
  });

  it('never shows the PREVIOUS process while the re-point clear is still waiting for its frame', () => {
    // The clear is a frame away as well. Between the new echo (`found`) and that frame, a render that
    // read the store would find the OLD row — one process shown under another's pid.
    const clock = deferredFrames();
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, clock.frames);
    mounted.params.set({ pid: '4821' });
    h.emitSubscribed(subscribed(1));
    h.emitState(known);
    h.emitDelta(row('4821', 'java'));
    clock.run();
    expect(valueOf('name')).toBe('java');

    mounted.params.set({ pid: '5150' }); // the clear is queued, not run
    h.emitSubscribed(subscribed(1));
    h.emitState(known);
    expect(valueOf('name')).toBeUndefined();
    h.emitDelta(row('5150', 'idle'));
    expect(valueOf('name')).toBeUndefined();
    clock.run();
    expect(valueOf('name')).toBe('idle');
    mounted.dispose();
  });

  it('a RE-POINT to a missing process is NOT-FOUND before the clear has run, not the old FOUND', () => {
    // The mirror image: the store still counts the PREVIOUS scope's row until its frame, so deciding
    // from it when the server's authority arrives answered `found` for a pid with nothing behind it.
    const clock = deferredFrames();
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, clock.frames);
    mounted.params.set({ pid: '4821' });
    h.emitSubscribed(subscribed(1));
    h.emitState(known);
    h.emitDelta(row('4821', 'java'));
    clock.run();

    mounted.params.set({ pid: '9999' });
    h.emitSubscribed(subscribed(0));
    h.emitState(known);
    expect(state()).toBe('not-found');
    mounted.dispose();
  });

  it('still says NOT-FOUND when the server says zero', () => {
    const clock = deferredFrames();
    const h = harness();
    const mounted = mountRecordView(container, recordView(), h.connection, clock.frames);
    mounted.params.set({ pid: '9999' });
    h.emitSubscribed(subscribed(0));
    h.emitState(known);
    clock.run();
    expect(state()).toBe('not-found');
    mounted.dispose();
  });
});

describe('a gap re-snapshot swaps the epoch, so a key that left during the gap goes (#262)', () => {
  // The worker signals `resnapshot` and re-SUBSCRIBES on the same channel. The new epoch only ever
  // mentions rows that exist NOW, so a key that left during the gap gets no delete: only the store's
  // armed swap removes it. A view keyed by a non-unique column shows it — a restarted process comes
  // back under a new pid, and `rows()[0]` kept the old one.
  const queuedFrames = (): { frames: ReturnType<typeof createFrameScheduler>; run: () => void } => {
    const queued: (() => void)[] = [];
    return {
      frames: createFrameScheduler({
        raf: (cb: () => void) => {
          queued.push(cb);
          return 0;
        },
      }),
      run: () => {
        for (const cb of queued.splice(0)) {
          cb();
        }
      },
    };
  };
  const known: SubscriptionState = {
    health: 'live',
    incomplete: false,
    data: { kind: 'known', incomplete: false, pending: false },
  };
  const byName = (): ViewModel => recordView({ params: { name: { scopes: 'name' } } });
  const javaAt = (pid: string, name = 'java'): DecodedDelta => row(pid, name);

  const mountShowing4821 = (): {
    clock: ReturnType<typeof queuedFrames>;
    h: ReturnType<typeof harness>;
    dispose: () => void;
    paramsOf: { set: (next: Readonly<Record<string, string>>) => void };
  } => {
    const clock = queuedFrames();
    const h = harness();
    const mounted = mountRecordView(container, byName(), h.connection, clock.frames);
    mounted.params.set({ name: 'java' });
    h.emitSubscribed(subscribed(1));
    h.emitState(known);
    h.emitDelta(javaAt('4821'));
    clock.run();
    expect(valueOf('pid')).toBe('4821');
    return { clock, h, dispose: mounted.dispose, paramsOf: mounted.params };
  };

  it('shows the row the NEW epoch holds, not the one that left during the gap', () => {
    const { clock, h, dispose } = mountShowing4821();
    h.emitResnapshot();
    h.emitSubscribed(subscribed(1));
    h.emitState(known);
    h.emitDelta(javaAt('5150')); // the same scope, a different key; 4821 is never deleted
    clock.run();
    expect(state()).toBe('found');
    expect(valueOf('pid')).toBe('5150');
    dispose();
  });

  it('an EMPTY re-snapshot still drops the pre-gap row, so a later arrival is shown alone', () => {
    // Zero rows says `not-found`, which masks the stale row; the next arrival unmasks it.
    const { clock, h, dispose } = mountShowing4821();
    h.emitResnapshot();
    h.emitSubscribed(subscribed(0));
    h.emitState(known);
    clock.run();
    expect(state()).toBe('not-found');
    h.emitDelta(javaAt('5150'));
    clock.run();
    expect(state()).toBe('found');
    expect(valueOf('pid')).toBe('5150');
    dispose();
  });

  it('drops the pre-gap deltas still queued when the gap is signalled', () => {
    const { clock, h, dispose } = mountShowing4821();
    h.emitDelta(javaAt('4821', 'java-pre-gap')); // queued, frame not run: stale epoch
    h.emitResnapshot();
    clock.run();
    expect(state()).toBe('found');
    expect(valueOf('name')).toBe('java'); // the queued delta never applied
    dispose();
  });

  it('an arm left by a generation the user re-pointed away from does not touch the next one', () => {
    // The arm and the re-point share one store: generation 2's first echo commits generation 1's
    // arm, a second clear that lands before generation 2's first rows.
    const { clock, h, dispose, paramsOf } = mountShowing4821();
    h.emitResnapshot(); // armed, never committed in this generation
    h.emitDelta(javaAt('4821', 'java-pre-gap')); // stale epoch, dropped by the re-point
    paramsOf.set({ name: 'node' });
    h.emitSubscribed(subscribed(1));
    h.emitState(known);
    h.emitDelta(javaAt('7000', 'node'));
    clock.run();
    expect(state()).toBe('found');
    expect(valueOf('pid')).toBe('7000');
    h.emitDelta(rows([['7000', 'node-patched']])); // the swap is spent: later frames apply normally
    clock.run();
    expect(valueOf('name')).toBe('node-patched');
    dispose();
  });
});

describe('the choice feed swaps its epoch on a gap re-snapshot too (#262)', () => {
  it('an option that left during the gap leaves the dropdown', () => {
    const h = harness();
    const spy = portalSpy();
    const mounted = mountRecordView(container, controlledView(2), h.connection, frames, undefined, {
      toolbarHost: document.createElement('div'),
      mountPortal: spy.mountPortal,
      viewKey: 'p/v',
    });
    // No param set: the feed is the only subscription, so the harness's signals are its own.
    h.emitDelta(
      rows([
        ['10', 'java'],
        ['11', 'node'],
      ])
    );
    h.emitSubscribed(subscribed(2));
    expect(choicesOf(spy.rendered()).map((c) => c.value)).toEqual(['10', '11']);

    h.emitResnapshot();
    h.emitSubscribed(subscribed(1));
    h.emitDelta(rows([['11', 'node']])); // 10 exited during the gap: the new epoch never names it
    expect(choicesOf(spy.rendered()).map((c) => c.value)).toEqual(['11']);
    mounted.dispose();
  });
});
