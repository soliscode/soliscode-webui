import { SettingsService, type SettingsAccessor } from '@soliscode/settings';
import {
  PanelStore,
  createFrameScheduler,
  type ConnectionClient,
  type DecodedDelta,
  type SubscribeRejection,
  type SubscribedInfo,
  type SubscribeSpec,
  type SubscriptionChannel,
  type SubscriptionState,
  INITIAL_SUBSCRIPTION_STATE,
} from '@soliscode/connection';
import type { TableViewConfig } from '@soliscode/components';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { mountTableView } from './table-view.js';
import { mountScopedTableView } from './scoped-table-view.js';
import { createViewStateStore } from './view-state-store.js';
import type { ViewModel } from './interpreter.js';
import type { PanelHost } from './panel-host.js';
import { createPanelHost } from './panel-host.js';
import { createPanelLinkOverlay } from './panel-link-overlay.js';
import { createPanelSelection } from './panel-selection.js';

// A controllable subscription channel: captures the onSubscribed/onReject callbacks so a test can drive
// the stream, and records every updateFilter payload so we can assert the wire effect of a reject revert.
interface Harness {
  connection: ConnectionClient;
  emitSubscribed: (info: SubscribedInfo) => void;
  emitReject: (rejection: SubscribeRejection) => void;
  emitResnapshot: () => void;
  /** Push a decoded delta into the view's PanelStore (drives the grid's render + flash path). */
  emitDelta: (delta: DecodedDelta) => void;
  /** Push what this subscription is SHOWING (ADR-0035 §4) at the view. */
  emitState: (state: SubscriptionState) => void;
  updateFilterCalls: string[];
  /** Every SUBSCRIBE this view opened, in order — what reached the wire before any update. */
  subscribeSpecs: SubscribeSpec[];
}

function makeHarness(): Harness {
  let subscribedCb: ((info: SubscribedInfo) => void) | undefined;
  let rejectCb: ((rejection: SubscribeRejection) => void) | undefined;
  let resnapshotCb: (() => void) | undefined;
  let deltaCb: ((delta: DecodedDelta) => void) | undefined;
  let stateCb: ((state: SubscriptionState) => void) | undefined;
  const updateFilterCalls: string[] = [];
  const subscribeSpecs: SubscribeSpec[] = [];
  const channel: SubscriptionChannel = {
    subId: 1,
    onSubscribed: (cb) => {
      subscribedCb = cb;
      return () => undefined;
    },
    onDelta: (cb) => {
      deltaCb = cb;
      return () => undefined;
    },
    onReject: (cb) => {
      rejectCb = cb;
      return () => undefined;
    },
    refresh: vi.fn(() => Promise.resolve('applied' as const)),
    onState: (cb) => {
      stateCb = cb;
      return () => undefined;
    },
    onResnapshot: (cb) => {
      resnapshotCb = cb;
      return () => undefined;
    },
    setViewport: vi.fn(),
    updateSort: vi.fn(),
    updateExpanded: vi.fn(),
    updateFilter: vi.fn((filter: string) => updateFilterCalls.push(filter)),
    locate: vi.fn(() => Promise.resolve({ found: false, index: 0, key: '' })),
    range: vi.fn(() =>
      Promise.resolve({ resolved: false, keys: [], truncated: false, spanCount: 0 })
    ),
    unsubscribe: vi.fn(),
  };
  const connection = {
    subscribe: (spec: SubscribeSpec): SubscriptionChannel => {
      subscribeSpecs.push(spec);
      return channel;
    },
  } as unknown as ConnectionClient;
  return {
    connection,
    emitSubscribed: (info) => subscribedCb?.(info),
    emitReject: (rejection) => rejectCb?.(rejection),
    emitResnapshot: () => resnapshotCb?.(),
    emitDelta: (delta) => deltaCb?.(delta),
    emitState: (state) => stateCb?.(state),
    updateFilterCalls,
    subscribeSpecs,
  };
}

function tableConfig(overrides: Partial<TableViewConfig> = {}): TableViewConfig {
  return {
    columns: [{ ref: 'symbol', flashOnChange: false, searchable: true }],
    columnGroups: [],
    editable: [],
    userFilter: true,
    search: false,
    defaultSort: [{ column: 'symbol', dir: 'asc' }],
    ...overrides,
  };
}

function view(config: TableViewConfig): ViewModel {
  return {
    id: 'view0',
    title: 'Prices',
    type: 'table',
    table: 'prices',
    columns: [{ ref: 'symbol', flashOnChange: false }],
    defaultSort: [{ column: 'symbol', dir: 'asc' }],
    tableConfig: config,
  };
}

function panelHost(overrides: Partial<PanelHost> = {}): PanelHost {
  return {
    initialViewState: undefined,
    setViewState: vi.fn(),
    selection: createPanelSelection(),
    link: createPanelLinkOverlay(),
    requestReload: vi.fn(),
    // A REAL service with nothing registered, which is the shape a view meets in an app that declares
    // none of these settings: every `get` resolves `undefined` and the view must keep its built-in
    // default. A stub accessor would have made that path untestable here.
    settings: new SettingsService().accessor({ appId: 'app', panelId: 'panel.p', viewId: 'view0' }),
    ...overrides,
  };
}

describe('mountTableView filter/search', () => {
  let container: HTMLElement;
  beforeEach(() => {
    vi.useFakeTimers();
    container = document.createElement('div');
    document.body.appendChild(container);
  });
  afterEach(() => {
    vi.useRealTimers();
    container.remove();
  });

  it('re-sends the last-good filter on a non-terminal reject (corrects the worker spec, not just the UI)', () => {
    const h = makeHarness();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });

    // Type a filter → after the debounce it goes to the wire as a non-empty structured filter.
    const inputEl = container.querySelector<HTMLInputElement>('.sc-filter-row [data-col="symbol"]');
    expect(inputEl).not.toBeNull();
    if (inputEl) {
      inputEl.value = 'AAP';
      inputEl.dispatchEvent(new Event('input'));
    }
    vi.advanceTimersByTime(300);
    expect(h.updateFilterCalls.at(-1)).toContain('AAP');

    // The server rejects it (non-terminal). The revert must re-send the last-good (empty) filter so the
    // worker's optimistically-cached bad filter is overwritten — otherwise a later sort/reconnect resends it.
    h.emitReject({ code: 4, message: 'invalid filter', terminal: false, stale: false });
    expect(h.updateFilterCalls.at(-1)).toBe(''); // re-sent the reverted no-filter
    dispose();
  });

  it('throttles the store keep-alive while the panel is hidden and resumes on re-show (issue #55)', () => {
    const h = makeHarness();
    const setKeepAlive = vi.spyOn(PanelStore.prototype, 'setKeepAlive');
    let visible = true;
    const listeners = new Set<(v: boolean) => void>();
    const visibility = {
      get visible() {
        return visible;
      },
      onChange: (cb: (v: boolean) => void) => {
        listeners.add(cb);
        return () => listeners.delete(cb);
      },
    };
    const emit = (v: boolean): void => {
      visible = v;
      for (const cb of listeners) {
        cb(v);
      }
    };
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      undefined,
      undefined,
      undefined,
      visibility
    );

    expect(setKeepAlive).toHaveBeenLastCalledWith(false); // mounted visible → full rate
    emit(false);
    expect(setKeepAlive).toHaveBeenLastCalledWith(true); // hidden → 1 Hz keep-alive
    emit(true);
    expect(setKeepAlive).toHaveBeenLastCalledWith(false); // re-shown → full rate again
    dispose();
    setKeepAlive.mockRestore();
  });

  it('disposes the store on teardown so a pending keep-alive flush timer cannot fire late (#55)', () => {
    const h = makeHarness();
    const disposeStore = vi.spyOn(PanelStore.prototype, 'dispose');
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler()
    );
    expect(disposeStore).not.toHaveBeenCalled();
    dispose();
    // PanelStore.dispose() clears the keep-alive setTimeout (panel-store's own test covers that); the
    // table view must call it, since only it owns the store (the chart owns/disposes its own).
    expect(disposeStore).toHaveBeenCalledTimes(1);
    disposeStore.mockRestore();
  });

  it('does not loop re-sending a rejected filter when updates overlap (settles to the empty filter)', () => {
    const h = makeHarness();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    const inputEl = container.querySelector<HTMLInputElement>('.sc-filter-row [data-col="symbol"]');
    // Two overlapping edits (both rejected here): pendingRevert ends up holding a to-be-rejected filter.
    if (inputEl) {
      inputEl.value = 'AAA';
      inputEl.dispatchEvent(new Event('input'));
    }
    vi.advanceTimersByTime(300);
    if (inputEl) {
      inputEl.value = 'BBB';
      inputEl.dispatchEvent(new Event('input'));
    }
    vi.advanceTimersByTime(300);
    // A storm of non-terminal rejects must NOT keep re-sending a non-empty (rejected) filter forever.
    for (let i = 0; i < 5; i += 1) {
      h.emitReject({ code: 4, message: 'bad', terminal: false, stale: false });
    }
    expect(h.updateFilterCalls.at(-1)).toBe(''); // settled on the always-valid empty filter
    expect(h.updateFilterCalls.slice(-2).every((f) => f === '')).toBe(true); // no bad filter resurfaces
    dispose();
  });

  it('does not render filter/search controls for a hierarchical view (server rejects tree+filter)', () => {
    const h = makeHarness();
    const config = tableConfig({ search: true, hierarchy: { parentKey: 'parent' } });
    const { dispose } = mountTableView(
      container,
      view(config),
      h.connection,
      createFrameScheduler()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    expect(container.querySelector('.sc-filter-row')).toBeNull();
    expect(container.querySelector('.sc-search-input')).toBeNull();
    dispose();
  });

  it('shows a "Recovering…" indicator on a gap re-snapshot and clears it on the re-SUBSCRIBED swap', () => {
    const h = makeHarness();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    const strip = container.querySelector<HTMLElement>('.sc-table-status');
    expect(strip?.style.display).toBe('none'); // healthy: hidden

    h.emitResnapshot(); // worker re-SUBSCRIBES after a gap → store armed, stale rows kept
    expect(strip?.textContent).toBe('Recovering…');
    expect(strip?.style.display).toBe('block');

    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 0 }); // echo commits the swap
    vi.advanceTimersByTime(20); // let the store's rAF/keep-alive flush run the swap
    expect(strip?.style.display).toBe('none'); // recovered → indicator cleared
    dispose();
  });
});

describe('mountTableView live re-adoption (O8)', () => {
  let container: HTMLElement;
  beforeEach(() => {
    vi.useFakeTimers();
    container = document.createElement('div');
    document.body.appendChild(container);
  });
  afterEach(() => {
    vi.useRealTimers();
    container.remove();
  });

  it('re-adopts an added column into the open grid without a remount', () => {
    const h = makeHarness();
    const { readopt, dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler()
    );
    // The schema carries both columns; the view initially configures only `symbol`.
    h.emitSubscribed({
      schema: [
        { id: 'symbol', type: 1 },
        { id: 'price', type: 3 },
      ],
      totalRows: 10,
    });
    expect(container.querySelector('.sc-filter-row [data-col="symbol"]')).not.toBeNull();
    expect(container.querySelector('.sc-filter-row [data-col="price"]')).toBeNull();

    // An additive metadata update surfaces `price` (already in the live schema) — re-adopt in place.
    const grown = tableConfig({
      columns: [
        { ref: 'symbol', flashOnChange: false, searchable: true },
        { ref: 'price', flashOnChange: false, searchable: false },
      ],
    });
    expect(readopt?.(view(grown))).toBe('adopted');
    expect(container.querySelector('.sc-filter-row [data-col="price"]')).not.toBeNull();

    dispose();
  });

  it('defers to reload when a re-adopted column is not in the live subscription schema', () => {
    const h = makeHarness();
    const { readopt, dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler()
    );
    // The live schema only carries `symbol` — `price` was NOT in this subscription's SUBSCRIBED echo.
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 10 });
    const grown = tableConfig({
      columns: [
        { ref: 'symbol', flashOnChange: false, searchable: true },
        { ref: 'price', flashOnChange: false, searchable: false },
      ],
    });
    // Can't render a column absent from the live schema without a re-subscribe → reload.
    expect(readopt?.(view(grown))).toBe('needs-reload');
    dispose();
  });

  it('defers to reload when the editable set changes (re-preflight needed)', () => {
    const h = makeHarness();
    const { readopt, dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 10 });
    const withEditable = tableConfig({
      editable: [{ column: 'symbol', command: 'c', valueParam: 'v' }],
    });
    expect(readopt?.(view(withEditable))).toBe('needs-reload');
    dispose();
  });

  it('defers to reload before the first SUBSCRIBED echo (the schema is not yet known)', () => {
    const h = makeHarness();
    const { readopt, dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler()
    );
    // No emitSubscribed → the live schema is unknown, so a re-adopted column can't be verified → reload.
    expect(readopt?.(view(tableConfig()))).toBe('needs-reload');
    dispose();
  });

  it('defers to reload when the default sort changes (the initial SUBSCRIBE carried the old sort)', () => {
    const h = makeHarness();
    const { readopt, dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 10 });
    const resorted: ViewModel = {
      ...view(tableConfig()),
      defaultSort: [{ column: 'symbol', dir: 'desc' }],
    };
    expect(readopt?.(resorted)).toBe('needs-reload');
    dispose();
  });
});

describe('mountTableView panel linking (ADR-0016)', () => {
  let container: HTMLElement;
  beforeEach(() => {
    vi.useFakeTimers();
    container = document.createElement('div');
    document.body.appendChild(container);
  });
  afterEach(() => {
    vi.useRealTimers();
    container.remove();
  });

  it('registers the host selection consume listener at mount and unsubscribes on dispose', () => {
    const h = makeHarness();
    const selection = createPanelSelection();
    const unsub = vi.fn();
    const onApply = vi.spyOn(selection, 'onApply').mockReturnValue(unsub);
    const host = panelHost({ selection });

    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      host
    );

    // The consume direction (link selection → grid.applyLinkSelection) is wired once at mount…
    expect(onApply).toHaveBeenCalledTimes(1);
    dispose();
    // …and torn down on dispose so a late link selection can't reach a destroyed grid.
    expect(unsub).toHaveBeenCalledTimes(1);
  });

  it('never leaks the link filter into the persisted user filter on a reject rollback (#74)', () => {
    const setViewState = vi.fn();
    const link = createPanelLinkOverlay();
    const host = panelHost({ setViewState, link });
    const h = makeHarness();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      host
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });

    // A link filter arrives (consume `filter` overlay) — ANDed onto the user filter, never persisted.
    link.applyFilter([{ column: 'symbol', op: 'eq', values: ['LINKVAL'] }]);

    const typeFilter = (value: string): void => {
      const el = container.querySelector<HTMLInputElement>('.sc-filter-row [data-col="symbol"]');
      if (el) {
        el.value = value;
        el.dispatchEvent(new Event('input'));
      }
      vi.advanceTimersByTime(300);
    };
    typeFilter('AAP'); // user filter committed (server holds AAP AND LINKVAL)
    typeFilter('MSF'); // a second edit, pending
    h.emitReject({ code: 4, message: 'invalid filter', terminal: false, stale: false }); // …rejected

    // #74: the persisted user filter reverts to the user's OWN prior filter (AAP), NOT the combined —
    // the link clause must never enter user state (it would survive unlink + workspace save).
    // The persisted view state (its `filter` field) must carry the user's own filter, not the link clause.
    const persisted = JSON.stringify(setViewState.mock.calls.at(-1)?.[0] ?? {});
    expect(persisted).toContain('AAP');
    expect(persisted).not.toContain('LINKVAL');
    // …but the wire still carries the link overlay (the server legitimately holds user AND link).
    expect(h.updateFilterCalls.at(-1)).toContain('AAP');
    expect(h.updateFilterCalls.at(-1)).toContain('LINKVAL');
    dispose();
  });

  it('replays a retained link overlay AFTER restoring the persisted user filter, not before (#77)', () => {
    const setViewState = vi.fn();
    const link = createPanelLinkOverlay();
    // A link context is already retained on the channel BEFORE this panel mounts (the cross-window race:
    // another window emitted while this one was loading). The overlay replays it on registration.
    link.applyFilter([{ column: 'symbol', op: 'eq', values: ['LINKVAL'] }]);
    const host = panelHost({
      // The user's OWN filter, persisted from a prior session — it must survive the mount.
      initialViewState: {
        filter: { clauses: [{ column: 'symbol', op: 'eq', values: ['SAVED'] }] },
      },
      setViewState,
      link,
    });
    const h = makeHarness();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      host
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });

    // The retained overlay replays on registration — but the listener registers AFTER the persisted-filter
    // restore, so the replay runs against the restored user filter, not an empty one. If it ran first
    // (the #77 bug) the restore's rebuild would have already persisted an empty filter and lost SAVED.
    const persisted = JSON.stringify(setViewState.mock.calls.at(-1)?.[0] ?? {});
    expect(persisted).toContain('SAVED'); // the user's saved filter survived the retained replay
    expect(persisted).not.toContain('LINKVAL'); // …and the link overlay never entered user state
    // The wire carries the saved user filter ANDed with the retained link overlay.
    expect(h.updateFilterCalls.at(-1)).toContain('SAVED');
    expect(h.updateFilterCalls.at(-1)).toContain('LINKVAL');
    dispose();
  });

  it('reverts to the correct user floor when a link change lands between a user edit and its reject (#74)', () => {
    const setViewState = vi.fn();
    const link = createPanelLinkOverlay();
    const host = panelHost({ setViewState, link });
    const h = makeHarness();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      host
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });

    const typeFilter = (value: string): void => {
      const el = container.querySelector<HTMLInputElement>('.sc-filter-row [data-col="symbol"]');
      if (el) {
        el.value = value;
        el.dispatchEvent(new Event('input'));
      }
      vi.advanceTimersByTime(300);
    };

    link.applyFilter([{ column: 'symbol', op: 'eq', values: ['L1VAL'] }]); // link L1 active
    typeFilter('AAP'); // user filter A committed (the last GOOD user state → the rollback floor)
    typeFilter('MSF'); // user edits to B (pending); the floor snapshot must remain A
    link.applyFilter([{ column: 'symbol', op: 'eq', values: ['L2VAL'] }]); // link swaps to L2 — NOT a user edit
    h.emitReject({ code: 4, message: 'invalid filter', terminal: false, stale: false }); // B+L2 rejected

    // The link-only change must not have advanced the user rollback floor: the revert lands on A (AAP),
    // recomputed against the CURRENT link L2 — not dropped to empty (which is what happened when a link
    // change corrupted the floor so the resend equalled the rejected filter and tripped the loop-guard).
    const persisted = JSON.stringify(setViewState.mock.calls.at(-1)?.[0] ?? {});
    expect(persisted).toContain('AAP'); // reverted to the correct user floor…
    expect(persisted).not.toContain('MSF'); // …not the rejected edit…
    expect(persisted).not.toContain('L2VAL'); // …and never the link overlay
    expect(h.updateFilterCalls.at(-1)).toContain('AAP'); // wire resends the reverted user floor…
    expect(h.updateFilterCalls.at(-1)).toContain('L2VAL'); // …ANDed with the current link overlay
    dispose();
  });
});

describe('mountTableView STALE reject (vtable schema change, #45)', () => {
  let container: HTMLElement;
  beforeEach(() => {
    // Real timers here: the STALE reload defers via queueMicrotask, flushed by `await Promise.resolve()`.
    container = document.createElement('div');
    document.body.appendChild(container);
  });
  afterEach(() => {
    container.remove();
  });

  it('reloads the panel through the host (not rejection text) on a terminal STALE reject', async () => {
    const h = makeHarness();
    const requestReload = vi.fn();
    const host = panelHost({ requestReload });
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      host
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });

    // The vtable republished with a new output schema: the server tears this stream down with STALE.
    h.emitReject({
      code: 6,
      message: 'table schema changed; re-subscribe to v',
      terminal: true,
      stale: true,
    });

    // The reload is deferred so the reject dispatch unwinds before the panel remounts + disposes this channel.
    expect(requestReload).not.toHaveBeenCalled();
    await Promise.resolve();
    expect(requestReload).toHaveBeenCalledTimes(1);
    // A STALE reject reloads rather than stranding the grid under the generic rejection text.
    expect(container.textContent).not.toContain('rejected');
    dispose();
  });

  it('renders rejection text (no reload) on a terminal non-STALE reject', async () => {
    const h = makeHarness();
    const requestReload = vi.fn();
    const host = panelHost({ requestReload });
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      host
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });

    h.emitReject({ code: 2, message: 'no such table', terminal: true, stale: false });

    await Promise.resolve();
    expect(requestReload).not.toHaveBeenCalled();
    expect(container.textContent).toContain('rejected');
    dispose();
  });
});

describe('mountTableView — panel-scoped grid settings (ADR-0028 §5, #147)', () => {
  let container: HTMLElement;
  beforeEach(() => {
    vi.useFakeTimers();
    container = document.createElement('div');
    document.body.appendChild(container);
  });
  afterEach(() => {
    vi.useRealTimers();
    container.remove();
  });

  /** A service declaring both grid settings, panel-scopeable — as `demo-system.json` does. */
  function gridSettings(): SettingsService {
    const svc = new SettingsService();
    svc.register({
      id: 'grid.flashDurationMs',
      title: 'Flash duration (ms)',
      type: 'integer',
      default: 400,
      scopes: ['global', 'app', 'panel'],
    });
    return svc;
  }

  const hostWith = (svc: SettingsService): PanelHost =>
    panelHost({ settings: svc.accessor({ appId: 'app', panelId: 'panel.p', viewId: 'view0' }) });

  /**
   * An accessor that counts LIVE watches — every `watch` that has not had its unsubscribe called.
   *
   * The direct assertion for ADR-0028 §5's "every watch a view installs must be released in dispose".
   * Observable-effect assertions can only see a leak that still moves the DOM, and `setFlashDurationMs`
   * on a destroyed grid changes nothing visible — so that watcher's release would be untestable
   * without this.
   */
  function watchCounting(inner: SettingsAccessor): {
    accessor: SettingsAccessor;
    live: () => number;
  } {
    let live = 0;
    return {
      accessor: {
        ...inner,
        watch: (id, cb) => {
          live += 1;
          const off = inner.watch(id, cb);
          let released = false;
          return () => {
            if (!released) {
              released = true;
              live -= 1;
            }
            off();
          };
        },
      },
      live: () => live,
    };
  }

  it('applies a change made BEFORE the grid exists (the lazy-build lost write)', () => {
    // The grid is built on the first SUBSCRIBED. A watcher that only called `grid?.setX()` would drop
    // this write and then build the grid from the stale captured value — #146's shape, one level in.
    // The write lands in the window BETWEEN mount and SUBSCRIBED, which no other case covers: the
    // flash test writes before mount, which is a different path through the same watcher.
    const svc = gridSettings();
    const h = makeHarness();
    const frames = createFrameScheduler({
      raf: (cb) => {
        cb();
      },
    });
    const flashing = view({ ...tableConfig(), columns: [{ ref: 'price', flashOnChange: true }] });
    const { dispose } = mountTableView(container, flashing, h.connection, frames, hostWith(svc));
    // No grid yet at all — this is the window the lost write used to fall into.
    void svc
      .accessor({ appId: 'app', panelId: 'panel.p' })
      .set('grid.flashDurationMs', 50, 'panel');
    h.emitSubscribed({ schema: [{ id: 'price', type: 1 }], totalRows: 1 });
    let price = 1;
    const bump = (): void => {
      price += 1;
      h.emitDelta({
        upserts: [{ index: 0, key: 'k1', fields: { price } }],
        patches: [],
        deletes: [],
        moves: [],
        totalRows: 1,
      });
    };
    bump();
    bump();
    expect(container.querySelectorAll('.sc-flash-up')).toHaveLength(1);
    vi.advanceTimersByTime(50);
    // 50 ms, not the grid's own 400: the write made between mount and SUBSCRIBED reached the build.
    expect(container.querySelectorAll('.sc-flash-up')).toHaveLength(0);
    dispose();
  });

  it('passes the flash duration to the grid it builds', () => {
    // The plumbing the ADR calls out as never having been done: `SolisGrid` has supported
    // `flashDurationMs` all along and `mountTableView` never passed it, so the declaration in
    // dev-harness.json has been inert since the day it was written. Asserted through a real flash
    // rather than by inspecting options — the whole point is that the value reaches the timer.
    const svc = gridSettings();
    const h = makeHarness();
    void svc
      .accessor({ appId: 'app', panelId: 'panel.p' })
      .set('grid.flashDurationMs', 50, 'panel');

    // A frame scheduler whose rAF fires inline, so a delta lands in the DOM within the test.
    const frames = createFrameScheduler({
      raf: (cb) => {
        cb();
      },
    });
    const flashing = view({ ...tableConfig(), columns: [{ ref: 'price', flashOnChange: true }] });
    const { dispose } = mountTableView(
      container,
      { ...flashing, columns: [{ ref: 'price', flashOnChange: true }] },
      h.connection,
      frames,
      hostWith(svc)
    );
    h.emitSubscribed({ schema: [{ id: 'price', type: 1 }], totalRows: 1 });
    const upsert = (price: number): void => {
      h.emitDelta({
        upserts: [{ index: 0, key: 'k1', fields: { price } }],
        patches: [],
        deletes: [],
        moves: [],
        totalRows: 1,
      });
    };
    upsert(10);
    upsert(11); // a CHANGE — this is what flashes
    expect(container.querySelectorAll('.sc-flash-up')).toHaveLength(1);
    vi.advanceTimersByTime(49);
    expect(container.querySelectorAll('.sc-flash-up')).toHaveLength(1);
    vi.advanceTimersByTime(1);
    expect(container.querySelectorAll('.sc-flash-up')).toHaveLength(0); // 50 ms, not the 400 default
    dispose();
  });

  it('falls back to the built-in defaults when a live metadata update REMOVES the declarations', () => {
    // Found in MR review (#147). `setMetadataDeclarations` drops a declaration the new document no
    // longer carries and notifies watchers — and `effective()` on an undeclared id resolves
    // `undefined`. A watcher that passes that straight through disables quick search (undefined is
    // not `true`) and hands the flash timer `setTimeout(…, undefined)`, i.e. a 0 ms flash. Both must
    // land back on the built-in defaults instead, which is where a table with no declaration starts.
    const svc = new SettingsService();
    svc.setMetadataDeclarations([
      {
        id: 'grid.flashDurationMs',
        title: 'Flash',
        type: 'integer',
        default: 50,
        scopes: ['global', 'app', 'panel'],
      },
    ]);
    const h = makeHarness();
    const frames = createFrameScheduler({
      raf: (cb) => {
        cb();
      },
    });
    const { dispose } = mountTableView(
      container,
      {
        ...view({ ...tableConfig(), columns: [{ ref: 'price', flashOnChange: true }] }),
        columns: [{ ref: 'price', flashOnChange: true }],
      },
      h.connection,
      frames,
      hostWith(svc)
    );
    h.emitSubscribed({ schema: [{ id: 'price', type: 1 }], totalRows: 1 });

    svc.setMetadataDeclarations([]); // the app republished without them

    const upsert = (price: number): void => {
      h.emitDelta({
        upserts: [{ index: 0, key: 'k1', fields: { price } }],
        patches: [],
        deletes: [],
        moves: [],
        totalRows: 1,
      });
    };
    upsert(10);
    upsert(11);
    expect(container.querySelectorAll('.sc-flash-up')).toHaveLength(1);
    vi.advanceTimersByTime(399);
    // The grid's own 400 ms default, not `setTimeout(…, undefined)` — which would already have fired.
    expect(container.querySelectorAll('.sc-flash-up')).toHaveLength(1);
    vi.advanceTimersByTime(1);
    expect(container.querySelectorAll('.sc-flash-up')).toHaveLength(0);
    dispose();
  });

  it('does not let a MIS-DECLARED flash duration reach the timer, on either path', () => {
    const svc = new SettingsService();
    svc.setMetadataDeclarations([
      {
        id: 'grid.flashDurationMs',
        title: 'Flash',
        type: 'string', // wrong on purpose — nothing stops an app declaring it this way
        default: 'slow',
        scopes: ['global', 'app', 'panel'],
      },
    ]);
    const h = makeHarness();
    const frames = createFrameScheduler({
      raf: (cb) => {
        cb();
      },
    });
    const { dispose } = mountTableView(
      container,
      {
        ...view({ ...tableConfig(), columns: [{ ref: 'price', flashOnChange: true }] }),
        columns: [{ ref: 'price', flashOnChange: true }],
      },
      h.connection,
      frames,
      hostWith(svc)
    );
    h.emitSubscribed({ schema: [{ id: 'price', type: 1 }], totalRows: 1 });

    let price = 10;
    const bump = (): void => {
      price += 1;
      h.emitDelta({
        upserts: [{ index: 0, key: 'k1', fields: { price } }],
        patches: [],
        deletes: [],
        moves: [],
        totalRows: 1,
      });
    };
    // `setTimeout(…, 'slow')` fires immediately, so an uncoerced build has already cleared the flash
    // by the time the clock moves at all.
    const expectFullDefaultFlash = (): void => {
      bump();
      bump();
      expect(container.querySelectorAll('.sc-flash-up')).toHaveLength(1);
      vi.advanceTimersByTime(399);
      expect(container.querySelectorAll('.sc-flash-up')).toHaveLength(1);
      vi.advanceTimersByTime(1);
      expect(container.querySelectorAll('.sc-flash-up')).toHaveLength(0); // the grid's own 400 ms
    };

    expectFullDefaultFlash(); // the MOUNT path, before any write can mask it
    // ...and the live path, which is as capable of putting a string in the timer as the default is.
    void svc
      .accessor({ appId: 'app', panelId: 'panel.p' })
      .set('grid.flashDurationMs', 'fast', 'panel');
    expectFullDefaultFlash();
    dispose();
  });

  it('releases EVERY watch it installed on dispose (the service outlives the panel)', () => {
    const svc = gridSettings();
    const h = makeHarness();
    const counting = watchCounting(
      svc.accessor({ appId: 'app', panelId: 'panel.p', viewId: 'view0' })
    );
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      panelHost({ settings: counting.accessor })
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    expect(counting.live()).toBeGreaterThan(0); // it really did subscribe
    dispose();
    expect(counting.live()).toBe(0);
  });
});

describe('mountTableView — a rowActions change cannot be adopted in place (ADR-0029 §2 amendment)', () => {
  let container: HTMLElement;
  beforeEach(() => {
    vi.useFakeTimers();
    container = document.createElement('div');
    document.body.appendChild(container);
  });
  afterEach(() => {
    vi.useRealTimers();
    container.remove();
  });

  const withRowActions = (signature?: string) => ({
    ...tableConfig(),
    ...(signature === undefined ? {} : { rowActionsSignature: signature }),
  });

  it('reloads when the row actions change — the inline controls are built once per pooled cell', () => {
    // The affordances come from whatever the registry held at MOUNT, so adopting a change in place
    // would leave the old buttons clickable on a panel whose metadata has moved.
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(withRowActions('[{"name":"cancel"}]')),
      h.connection,
      createFrameScheduler()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 1 });
    expect(mounted.readopt?.(view(withRowActions('[{"name":"amend"}]')))).toBe('needs-reload');
    mounted.dispose();
  });

  it('still adopts a change that leaves the row actions alone', () => {
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(withRowActions('[{"name":"cancel"}]')),
      h.connection,
      createFrameScheduler()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 1 });
    expect(mounted.readopt?.(view(withRowActions('[{"name":"cancel"}]')))).toBe('adopted');
    mounted.dispose();
  });
});

describe('mountTableView subscription state (ADR-0035 §4)', () => {
  let container: HTMLElement;

  beforeEach(() => {
    container = document.createElement('div');
    document.body.append(container);
  });

  afterEach(() => {
    container.remove();
  });

  it('publishes what the subscription is showing to the view-state store', () => {
    const h = makeHarness();
    const store = createViewStateStore();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      undefined,
      undefined,
      undefined,
      undefined,
      undefined,
      store
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 0 });

    h.emitState({
      health: 'stale',
      incomplete: false,
      data: { kind: 'known', incomplete: false, pending: false },
    });

    // The view owns the subscription and the toolbar renders the chrome; this store is the seam. It
    // exists because the previous seam was a callback the worker decoded and nothing consumed.
    expect(store.state()).toEqual({
      health: 'stale',
      incomplete: false,
      data: { kind: 'known', incomplete: false, pending: false },
    });

    dispose();
    // A disposed view must not leave a spinner standing in chrome that outlives it.
    expect(store.state()).toEqual(INITIAL_SUBSCRIPTION_STATE);
  });
});

describe('mountTableView — the server-side search entry points (#223)', () => {
  let container: HTMLElement;
  beforeEach(() => {
    // Fake timers because the search emit is debounced: the reject-rollback case needs a COMMITTED
    // search, which only exists once the debounce has fired.
    vi.useFakeTimers();
    container = document.createElement('div');
    document.body.appendChild(container);
  });
  afterEach(() => {
    container.remove();
    vi.useRealTimers();
  });

  const searchRow = (): HTMLElement | null => container.querySelector<HTMLElement>('.sc-search');
  const chord = (): boolean => {
    const event = new KeyboardEvent('keydown', {
      key: 'f',
      ctrlKey: true,
      bubbles: true,
      cancelable: true,
    });
    container.dispatchEvent(event);
    return event.defaultPrevented;
  };

  function mountSearchable(): { dispose: () => void; openSearch?: () => void } {
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(tableConfig({ search: true })),
      h.connection,
      createFrameScheduler()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    return mounted;
  }

  it('builds the box collapsed, and the framework action opens it', () => {
    const mounted = mountSearchable();
    expect(searchRow()).not.toBeNull();
    expect(searchRow()?.hidden).toBe(true);

    // What the shell's `builtin: 'search'` dispatch calls.
    expect(mounted.openSearch).toBeDefined();
    mounted.openSearch?.();
    expect(searchRow()?.hidden).toBe(false);
    mounted.dispose();
  });

  it('opens on Cmd/Ctrl+F and consumes the key', () => {
    const mounted = mountSearchable();
    expect(chord()).toBe(true); // preventDefault: the browser's own find must not also run
    expect(searchRow()?.hidden).toBe(false);
    mounted.dispose();
  });

  /**
   * The chord FALLS THROUGH where the view cannot search, so the browser's own find still happens.
   * Swallowing it would be worse than not binding it: the user would press it and get nothing.
   */
  it('leaves the key alone when the view declares no search', () => {
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(tableConfig({ search: false })),
      h.connection,
      createFrameScheduler()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    expect(searchRow()).toBeNull();
    expect(chord()).toBe(false);
    mounted.dispose();
  });

  /** The binding is released with the view: a disposed panel must not keep answering the chord. */
  it('releases the chord on dispose', () => {
    const mounted = mountSearchable();
    mounted.dispose();
    expect(chord()).toBe(false);
  });

  /**
   * A PERSISTED search (tables.md T10) is live the moment the panel mounts, so its control has to be on
   * screen. The collapse made "restore only the part whose control is rendered" stop holding by itself:
   * a restored search with a hidden box is the "filtering with nothing to clear it" trap that same rule
   * was written to prevent. Found by the e2e suite, not by this file.
   *
   * REVEALED, not opened: mounting a panel is not a gesture that should move the caret, least of all for
   * a `keepMounted` panel mounting off-screen behind another tab — so the focus assertion is the point
   * of the test, not a flourish.
   */
  it('reveals the box for a restored search, without stealing the focus', () => {
    const elsewhere = document.createElement('input');
    document.body.appendChild(elsewhere);
    elsewhere.focus();
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(tableConfig({ search: true })),
      h.connection,
      createFrameScheduler(),
      panelHost({ initialViewState: { search: 'AAPL' } })
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });

    expect(searchRow()?.hidden).toBe(false);
    expect(container.querySelector<HTMLInputElement>('.sc-search-input')?.value).toBe('AAPL');
    expect(document.activeElement).toBe(elsewhere);
    mounted.dispose();
    elsewhere.remove();
  });

  /**
   * The MODEL's blind spot, and the one case the publish rule cannot refuse: a VIRTUAL table declares
   * no column types, so `viewIsSearchable` can see only the `searchable` flag and may offer the control
   * for a view whose runtime schema has no text column at all. The box is then never built — and a
   * press must SAY that rather than do nothing, which is the "button that lies about what it can do"
   * the guard exists to avoid.
   *
   * `symbol` is echoed as INT64 (2), so `searchableColumns` resolves empty and `searchEnabled` is false
   * even though the config declares `search` and marks the column searchable.
   */
  it('says why, instead of nothing, when the search turns out to be unrunnable', () => {
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(tableConfig({ search: true })),
      h.connection,
      createFrameScheduler()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 2 }], totalRows: 100 });
    expect(searchRow()).toBeNull(); // no box was built

    const status = (): string =>
      container.querySelector<HTMLElement>('.sc-table-status')?.textContent ?? '';
    expect(status()).toBe('');
    mounted.openSearch?.();
    expect(status()).toContain('none of its searchable columns holds text');
    mounted.dispose();
  });

  /**
   * THE REJECT ROLLBACK, which the restore fix did not cover and Codex found: open the box, type a query
   * the server refuses, close the box before the reject lands, and the rollback re-applies that query —
   * to a hidden, empty-looking box, filtering the server with nothing on screen to clear it. Exactly the
   * defect the mount restore had, in the other writer, which is why both now go through one helper.
   *
   * The assertion is on the REVEAL and on the input's value: either alone passes a rollback that got
   * half of it right.
   */
  it('reveals the box when a reject rollback re-applies a query the box no longer shows', () => {
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(tableConfig({ search: true })),
      h.connection,
      createFrameScheduler(),
      panelHost()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    const box = (): HTMLInputElement | null =>
      container.querySelector<HTMLInputElement>('.sc-search-input');

    // A committed search, so the rollback has something to revert TO.
    mounted.openSearch?.();
    const input = box();
    if (input) {
      input.value = 'AAPL';
      input.dispatchEvent(new Event('input'));
    }
    vi.advanceTimersByTime(300);

    // Escape closes AND clears, which is itself a user edit — so it advances the rollback floor and
    // makes 'AAPL' the revert target. (Escape is handled on the INPUT, which is where the focus is.)
    input?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
    expect(searchRow()?.hidden).toBe(true);
    expect(box()?.value).toBe('');

    h.emitReject({ code: 4, message: 'invalid filter', terminal: false, stale: false });

    expect(box()?.value).toBe('AAPL'); // the rollback re-applied it...
    expect(searchRow()?.hidden).toBe(false); // ...and its control came back with it
    mounted.dispose();
  });

  /**
   * A press that lands before SUBSCRIBED is LATCHED, not dropped: visibility is model-derived, so the
   * button is on screen from the first paint — before the box exists — and a press that does nothing at
   * all is the one thing this control must never be.
   */
  it('honours a Search press that arrived before the box existed', () => {
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(tableConfig({ search: true })),
      h.connection,
      createFrameScheduler()
    );
    expect(searchRow()).toBeNull(); // not subscribed: no grid, no box
    mounted.openSearch?.();

    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    expect(searchRow()?.hidden).toBe(false);
    mounted.dispose();
  });

  /**
   * A latched press honoured into a HIDDEN view reveals the box but does not take the caret. The press
   * was real, so dropping it would be wrong; but the user has since looked elsewhere, so pulling focus
   * across would be worse — and the chord two entry points away already refuses to act on a hidden
   * view, so the latch doing the opposite is the inconsistency that gets found later.
   */
  it('reveals without focus when a latched press lands on a view since hidden', () => {
    const elsewhere = document.createElement('input');
    document.body.appendChild(elsewhere);
    elsewhere.focus();
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(tableConfig({ search: true })),
      h.connection,
      createFrameScheduler(),
      undefined,
      undefined,
      undefined,
      { visible: false, onChange: () => () => undefined }
    );
    mounted.openSearch?.(); // pressed before SUBSCRIBED → latched
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });

    expect(searchRow()?.hidden).toBe(false); // honoured...
    expect(document.activeElement).toBe(elsewhere); // ...but the caret stayed put
    mounted.dispose();
    elsewhere.remove();
  });

  /**
   * The chord is IGNORED while the view is hidden. A `keepMounted` panel behind another tab keeps its
   * DOM (dockview hides with `visibility` rather than detaching, #170) and can still hold the focus, so
   * without this it would consume Cmd/Ctrl+F and open a box nobody can see — suppressing the find the
   * user actually wanted.
   */
  it('ignores the chord while the view is hidden', () => {
    const h = makeHarness();
    let visible = false;
    const mounted = mountTableView(
      container,
      view(tableConfig({ search: true })),
      h.connection,
      createFrameScheduler(),
      undefined,
      undefined,
      undefined,
      {
        get visible() {
          return visible;
        },
        onChange: () => () => undefined,
      }
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });

    expect(chord()).toBe(false); // not consumed: the browser's own find still happens
    expect(searchRow()?.hidden).toBe(true);

    visible = true;
    expect(chord()).toBe(true);
    expect(searchRow()?.hidden).toBe(false);
    mounted.dispose();
  });

  /** The other half of the same `if`: nothing persisted, so the box stays collapsed. */
  it('leaves the box collapsed when no search was persisted', () => {
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(tableConfig({ search: true })),
      h.connection,
      createFrameScheduler(),
      panelHost({ initialViewState: {} })
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    expect(searchRow()?.hidden).toBe(true);
    mounted.dispose();
  });
});

/**
 * The column chooser's dispatch seam (#230): the framework's Columns control reaches the grid through
 * the view, because the view is what holds the grid.
 */
describe('mountTableView — the column chooser entry point (#230)', () => {
  let container: HTMLElement;
  beforeEach(() => {
    container = document.createElement('div');
    document.body.appendChild(container);
  });
  afterEach(() => {
    container.remove();
    document.querySelector('.sc-col-menu')?.remove();
  });

  const status = (): string => container.querySelector('.sc-table-status')?.textContent ?? '';

  it('opens the chooser on the grid, positioned from the grid itself', () => {
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler()
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 10 });

    expect(document.querySelector('.sc-col-menu')).toBeNull();
    expect(mounted.openColumns).toBeDefined();
    mounted.openColumns?.();
    expect(document.querySelector('.sc-col-menu')).not.toBeNull();
    mounted.dispose();
  });

  /**
   * Registered UNCONDITIONALLY, including where every column is hidden — which is the one state with
   * no header cell left to right-click, so the toolbar control is the only way back.
   */
  it('still opens when every column is hidden', () => {
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      panelHost({ initialViewState: { hidden: { symbol: true } } })
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 10 });

    mounted.openColumns?.();
    const rows = [...document.querySelectorAll<HTMLElement>('.sc-col-menu-item[data-col]')];
    expect(rows.map((row) => row.dataset['col'])).toEqual(['symbol']);
    mounted.dispose();
  });

  /**
   * Pressed before SUBSCRIBED there is no column model to list, so it SAYS so rather than latching the
   * press the way search does: a chooser that pops up unprompted a second later is worse than one
   * that explains itself, and a control that silently does nothing looks broken.
   */
  it('explains itself when pressed before the schema arrives', () => {
    const h = makeHarness();
    const mounted = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler()
    );
    mounted.openColumns?.();
    expect(document.querySelector('.sc-col-menu')).toBeNull();
    expect(status()).toContain('Columns are available once');
    mounted.dispose();
  });

  /** Reset drops the overrides and re-resolves — the declared order comes back. */
  it('resets the column layout from the chooser', () => {
    const h = makeHarness();
    const saved: unknown[] = [];
    const mounted = mountTableView(
      container,
      view(
        tableConfig({
          columns: [
            { ref: 'symbol', flashOnChange: false, searchable: true },
            { ref: 'price', flashOnChange: false },
          ],
        })
      ),
      h.connection,
      createFrameScheduler(),
      panelHost({
        initialViewState: { columnOrder: ['price', 'symbol'], hidden: { symbol: true } },
        setViewState: (state) => saved.push(state),
      })
    );
    h.emitSubscribed({
      schema: [
        { id: 'symbol', type: 1 },
        { id: 'price', type: 2 },
      ],
      totalRows: 10,
    });
    mounted.openColumns?.();
    document.querySelector<HTMLElement>('.sc-col-menu-reset')?.click();

    expect(saved).toHaveLength(1);
    expect(saved[0]).not.toHaveProperty('columnOrder');
    expect(saved[0]).not.toHaveProperty('hidden');
    // …and the grid rebuilt on the declared order, with the hidden column back.
    expect(
      [...container.querySelectorAll<HTMLElement>('.sc-grid-header .sc-cell')].map(
        (cell) => cell.dataset['col']
      )
    ).toEqual(['symbol', 'price']);
    mounted.dispose();
  });
});

/**
 * A table view scoped by a param on a column that is NOT a source param (#317). The scope travels
 * as filter clauses — the view's BASE scope (ADR-0033 §5) — and a user filter and the search box AND
 * onto it and may never widen past it. Before #317 those clauses reached the wire only if something
 * ELSE sent a filter update, so a master-detail list with no user filter was served unscoped.
 */
describe('mountTableView — a param scope carried as filter clauses (#317)', () => {
  let container: HTMLElement;
  beforeEach(() => {
    vi.useFakeTimers();
    container = document.createElement('div');
    document.body.appendChild(container);
  });
  afterEach(() => {
    vi.useRealTimers();
    container.remove();
  });

  const RUN = { column: 'runId', op: 'eq' as const, values: ['R1'] };
  const scoped = { clauses: [RUN], params: {} };
  /** The wire form of a filter, parsed, so assertions read clauses rather than substrings. */
  const wire = (filter: string | undefined): { all?: unknown[]; any?: unknown[] } =>
    filter === undefined || filter === ''
      ? {}
      : (JSON.parse(filter) as { all?: unknown[]; any?: unknown[] });
  const RUN_WIRE = { col: 'runId', op: 'eq', values: ['R1'] };
  const schema = [
    { id: 'symbol', type: 1 },
    { id: 'runId', type: 1 },
  ];

  function mountScoped(h: Harness, config: TableViewConfig, host?: PanelHost): () => void {
    const { dispose } = mountTableView(
      container,
      view(config),
      h.connection,
      createFrameScheduler(),
      host,
      undefined,
      undefined,
      undefined,
      undefined,
      undefined,
      undefined,
      undefined,
      scoped
    );
    return dispose;
  }

  it('carries the scope on the FIRST subscribe, with no user filter, search or link to send it', () => {
    const h = makeHarness();
    const dispose = mountScoped(h, tableConfig());
    h.emitSubscribed({ schema, totalRows: 3 });

    expect(h.subscribeSpecs).toHaveLength(1);
    expect(wire(h.subscribeSpecs[0]?.filter).all).toEqual([RUN_WIRE]);
    // A clause scope is not a source param: it must not be smuggled into `params`.
    expect(h.subscribeSpecs[0]?.params).toBeUndefined();
    dispose();
  });

  it('an unscoped table still subscribes with no filter at all', () => {
    const h = makeHarness();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler()
    );
    expect(h.subscribeSpecs[0]?.filter).toBeUndefined();
    dispose();
  });

  it('a user filter ANDs onto the scope, and clearing it falls back to the scope, not to nothing', () => {
    const h = makeHarness();
    const dispose = mountScoped(h, tableConfig());
    h.emitSubscribed({ schema, totalRows: 3 });
    const input = container.querySelector<HTMLInputElement>('.sc-filter-row [data-col="symbol"]');
    expect(input).not.toBeNull();
    if (input) {
      input.value = 'AAP';
      input.dispatchEvent(new Event('input'));
    }
    vi.advanceTimersByTime(300);
    const narrowed = wire(h.updateFilterCalls.at(-1)).all;
    expect(narrowed).toContainEqual(RUN_WIRE);
    expect(narrowed).toHaveLength(2);

    if (input) {
      input.value = '';
      input.dispatchEvent(new Event('input'));
    }
    vi.advanceTimersByTime(300);
    expect(wire(h.updateFilterCalls.at(-1)).all).toEqual([RUN_WIRE]);
    dispose();
  });

  it('a search ORs within the scope: the scope stays an AND clause beside it', () => {
    const h = makeHarness();
    const setViewState = vi.fn();
    const host = panelHost({ initialViewState: { search: 'AAPL' }, setViewState });
    const dispose = mountScoped(h, tableConfig({ search: true }), host);
    h.emitSubscribed({ schema, totalRows: 3 });

    const sent = wire(h.updateFilterCalls.at(-1));
    expect(sent.all).toEqual([RUN_WIRE]);
    expect(sent.any).toEqual([{ col: 'symbol', op: 'contains', values: ['AAPL'] }]);
    // The scope is never persisted as the user's own filter: it is metadata, re-derived each mount.
    const persisted = setViewState.mock.calls.at(-1)?.[0] as { filter?: unknown };
    expect(persisted.filter).toBeUndefined();
    dispose();
  });

  it('a reject storm settles on the scope, never on an empty filter that would widen past it', () => {
    const h = makeHarness();
    const dispose = mountScoped(h, tableConfig());
    h.emitSubscribed({ schema, totalRows: 3 });
    const input = container.querySelector<HTMLInputElement>('.sc-filter-row [data-col="symbol"]');
    for (const value of ['AAA', 'BBB']) {
      if (input) {
        input.value = value;
        input.dispatchEvent(new Event('input'));
      }
      vi.advanceTimersByTime(300);
    }
    for (let i = 0; i < 5; i += 1) {
      h.emitReject({ code: 4, message: 'bad', terminal: false, stale: false });
    }
    expect(h.updateFilterCalls).not.toContain('');
    expect(wire(h.updateFilterCalls.at(-1)).all).toEqual([RUN_WIRE]);
    dispose();
  });
});

/**
 * The scoped wrapper and its grid share ONE persisted view state (#317 review). The shell's host
 * REPLACES on every write, and before the merge the grid's write (sort, filter, columns) erased the
 * persisted params — a reload came back UNSET — while a re-scope's write erased the grid's state.
 * Driven through the real host, the real wrapper and the real grid, since each half alone is fine.
 */
describe('a scoped table view persists its params and its grid state together (#317)', () => {
  let container: HTMLElement;
  beforeEach(() => {
    vi.useFakeTimers();
    container = document.createElement('div');
    document.body.appendChild(container);
  });
  afterEach(() => {
    vi.useRealTimers();
    container.remove();
  });

  const schema = [
    { id: 'symbol', type: 1 },
    { id: 'runId', type: 1 },
  ];

  function mount(
    h: Harness,
    stored: Map<string, unknown>
  ): { set: (run: string) => void; dispose: () => void } {
    const host = createPanelHost(
      'view0',
      stored,
      () => undefined,
      () => undefined,
      new SettingsService().accessor({ appId: 'app', panelId: 'panel.p', viewId: 'view0' })
    );
    const scopedView: ViewModel = { ...view(tableConfig()), params: { run: { scopes: 'runId' } } };
    const mounted = mountScopedTableView(
      container,
      scopedView,
      (into, scope, innerHost) =>
        mountTableView(
          into,
          scopedView,
          h.connection,
          createFrameScheduler(),
          innerHost,
          undefined,
          undefined,
          undefined,
          undefined,
          undefined,
          undefined,
          undefined,
          scope
        ),
      host
    );
    return {
      set: (run) => {
        mounted.params.set({ run });
      },
      dispose: () => {
        mounted.dispose();
      },
    };
  }

  function typeFilter(value: string): void {
    const input = container.querySelector<HTMLInputElement>('.sc-filter-row [data-col="symbol"]');
    expect(input).not.toBeNull();
    if (input) {
      input.value = value;
      input.dispatchEvent(new Event('input'));
    }
    vi.advanceTimersByTime(300);
  }

  it('a filter edit keeps the persisted params, and a re-scope keeps and re-applies the filter', () => {
    const h = makeHarness();
    const stored = new Map<string, unknown>();
    const scoped = mount(h, stored);
    scoped.set('R1');
    h.emitSubscribed({ schema, totalRows: 3 });

    typeFilter('AAP');
    expect(stored.get('view0')).toMatchObject({
      params: { run: 'R1' },
      filter: { clauses: [{ column: 'symbol', values: ['AAP'] }] },
    });

    scoped.set('R2');
    expect(stored.get('view0')).toMatchObject({
      params: { run: 'R2' },
      filter: { clauses: [{ column: 'symbol', values: ['AAP'] }] },
    });
    // The remounted grid starts from the state NOW, so the user's filter is re-applied on the new
    // scope rather than lost to the panel-mount snapshot.
    h.emitSubscribed({ schema, totalRows: 3 });
    const sent = JSON.parse(h.updateFilterCalls.at(-1) ?? '{}') as { all?: unknown[] };
    expect(sent.all).toContainEqual({ col: 'runId', op: 'eq', values: ['R2'] });
    expect(sent.all).toContainEqual(expect.objectContaining({ col: 'symbol', values: ['AAP'] }));
    scoped.dispose();
  });

  it('a reload restores both: the scope from params and the filter from the grid state', () => {
    const h = makeHarness();
    const stored = new Map<string, unknown>([
      [
        'view0',
        {
          params: { run: 'R7' },
          filter: { clauses: [{ column: 'symbol', op: 'contains', values: ['X'] }] },
        },
      ],
    ]);
    const scoped = mount(h, stored);
    expect(JSON.parse(h.subscribeSpecs[0]?.filter ?? '{}')).toEqual({
      v: 1,
      all: [{ col: 'runId', op: 'eq', values: ['R7'] }],
    });
    h.emitSubscribed({ schema, totalRows: 3 });
    expect(stored.get('view0')).toMatchObject({ params: { run: 'R7' } });
    const sent = JSON.parse(h.updateFilterCalls.at(-1) ?? '{}') as { all?: unknown[] };
    expect(sent.all).toContainEqual({ col: 'runId', op: 'eq', values: ['R7'] });
    expect(sent.all).toContainEqual(expect.objectContaining({ col: 'symbol', values: ['X'] }));
    scoped.dispose();
  });
});
