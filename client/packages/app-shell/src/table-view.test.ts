import { SettingsService, type SettingsAccessor } from '@soliscode/settings';
import {
  PanelStore,
  createFrameScheduler,
  type ConnectionClient,
  type DecodedDelta,
  type SubscribeRejection,
  type SubscribedInfo,
  type SubscriptionChannel,
  type SubscriptionState,
  INITIAL_SUBSCRIPTION_STATE,
} from '@soliscode/connection';
import type { TableViewConfig } from '@soliscode/components';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { mountTableView } from './table-view.js';
import { createViewStateStore } from './view-state-store.js';
import type { ViewModel } from './interpreter.js';
import type { PanelHost } from './panel-host.js';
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
}

function makeHarness(): Harness {
  let subscribedCb: ((info: SubscribedInfo) => void) | undefined;
  let rejectCb: ((rejection: SubscribeRejection) => void) | undefined;
  let resnapshotCb: (() => void) | undefined;
  let deltaCb: ((delta: DecodedDelta) => void) | undefined;
  let stateCb: ((state: SubscriptionState) => void) | undefined;
  const updateFilterCalls: string[] = [];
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
    subscribe: (): SubscriptionChannel => channel,
  } as unknown as ConnectionClient;
  return {
    connection,
    emitSubscribed: (info) => subscribedCb?.(info),
    emitReject: (rejection) => rejectCb?.(rejection),
    emitResnapshot: () => resnapshotCb?.(),
    emitDelta: (delta) => deltaCb?.(delta),
    emitState: (state) => stateCb?.(state),
    updateFilterCalls,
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
    svc.register({
      id: 'grid.quickSearch',
      title: 'Quick search bar',
      type: 'boolean',
      default: true,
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

  const quickBar = (): Element | null => container.querySelector('.sc-quick');

  it('builds the grid with the panel override, not the declaration default', () => {
    const svc = gridSettings();
    const h = makeHarness();
    void svc.accessor({ appId: 'app', panelId: 'panel.p' }).set('grid.quickSearch', false, 'panel');

    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      hostWith(svc)
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    expect(quickBar()).toBeNull();
    dispose();
  });

  it('keeps the built-in defaults when the app declares neither setting', () => {
    const h = makeHarness();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      panelHost() // its accessor's service has nothing registered
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    expect(quickBar()).not.toBeNull(); // T9's always-available bar survives the wiring
    dispose();
  });

  it('applies a change made BEFORE the grid exists (the lazy-build lost write)', () => {
    // The grid is built on the first SUBSCRIBED. A watcher that only called `grid?.setX()` would drop
    // this write and then build the grid from the stale captured value — #146's shape, one level in.
    const svc = gridSettings();
    const h = makeHarness();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      hostWith(svc)
    );
    expect(quickBar()).toBeNull(); // no grid yet at all
    void svc.accessor({ appId: 'app', panelId: 'panel.p' }).set('grid.quickSearch', false, 'panel');
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    expect(quickBar()).toBeNull();
    dispose();
  });

  it('toggles the quick-search bar live on an already-built grid', () => {
    const svc = gridSettings();
    const h = makeHarness();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      hostWith(svc)
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    expect(quickBar()).not.toBeNull();

    const acc = svc.accessor({ appId: 'app', panelId: 'panel.p' });
    void acc.set('grid.quickSearch', false, 'panel');
    expect(quickBar()).toBeNull();
    void acc.set('grid.quickSearch', true, 'panel');
    expect(quickBar()).not.toBeNull();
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
      {
        id: 'grid.quickSearch',
        title: 'Quick search',
        type: 'boolean',
        default: false,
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
    expect(quickBar()).toBeNull(); // declared default: off

    svc.setMetadataDeclarations([]); // the app republished without them

    expect(quickBar()).not.toBeNull(); // back to T9's always-available bar, not stuck off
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

  it('does not let a MIS-DECLARED value reach the grid', () => {
    // These ids are app-declared and `get<T>` is an assertion, not a check (MR re-review). The
    // declaration here is a string, so the resolved value is a string on BOTH paths — and a string
    // reaching the grid's boolean option decides the bar by truthiness, which is wrong in both
    // directions: `''` hides a bar nothing asked to hide, `'no'` shows one the user asked to hide.
    // The empty default is deliberate: `'no'` alone cannot tell a coerced build from an uncoerced one.
    const svc = new SettingsService();
    svc.setMetadataDeclarations([
      {
        id: 'grid.quickSearch',
        title: 'Quick search',
        type: 'string',
        default: '',
        scopes: ['global', 'app', 'panel'],
      },
    ]);
    const h = makeHarness();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      hostWith(svc)
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    expect(quickBar()).not.toBeNull(); // the built-in default, not the falsy ''

    // And the live path agrees with the mount path. Asserted by COUNT, not presence: an uncoerced
    // truthy string re-enters the enable branch on an already-enabled grid and prepends a SECOND bar,
    // which a `not.toBeNull()` assertion reads as success.
    const acc = svc.accessor({ appId: 'app', panelId: 'panel.p' });
    void acc.set('grid.quickSearch', 'no', 'panel');
    expect(container.querySelectorAll('.sc-quick')).toHaveLength(1);
    // ...and an uncoerced FALSY string takes the disable branch and removes the bar outright.
    void acc.set('grid.quickSearch', '', 'panel');
    expect(container.querySelectorAll('.sc-quick')).toHaveLength(1);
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

  it('a released watcher no longer reaches the grid it was built for', () => {
    const svc = gridSettings();
    const h = makeHarness();
    const { dispose } = mountTableView(
      container,
      view(tableConfig()),
      h.connection,
      createFrameScheduler(),
      hostWith(svc)
    );
    h.emitSubscribed({ schema: [{ id: 'symbol', type: 1 }], totalRows: 100 });
    expect(quickBar()).not.toBeNull();
    dispose();
    // `destroy()` tears down listeners and timers but leaves the rendered root in place, which makes it
    // the differential: a LEAKED watcher would still reach that grid and strip the bar out of it. So a
    // bar that survives a post-dispose write is the proof the watch was released — asserted through an
    // observable effect because the service exposes no subscription count.
    const acc = svc.accessor({ appId: 'app', panelId: 'panel.p' });
    void acc.set('grid.quickSearch', false, 'panel');
    void acc.set('grid.flashDurationMs', 0, 'panel');
    expect(quickBar()).not.toBeNull();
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
