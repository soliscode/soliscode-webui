import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { SettingsService } from '@soliscode/settings';
import type {
  ConnectionClient,
  MetadataUpdateMessage,
  NotificationMessage,
  SubscribeRejection,
  SubscribeSpec,
  SubscribedInfo,
  SubscriptionState,
  SubscriptionChannel,
} from '@soliscode/connection';
import { loadIconSet, type ToastNotifier, type ToastView } from '@soliscode/components';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { AppShell } from './app-shell.js';
import { MOVE_TIMEOUT_MS } from './window-move.js';
import { MAIN_WINDOW_KEY } from './workspace-document.js';
import type { WindowFragment } from './window-registry.js';
import { parseAppModel } from './interpreter.js';
import { DROP_FALLBACK_MS } from './window-drag.js';

// The dev-harness application definition (the shape the server serves via METADATA): a prices table,
// a table view binding it with configured columns, and a menu opening that view.
const METADATA = JSON.stringify({
  metadataVersion: '1.0',
  app: { id: 'dev-harness', version: '0.1.0', title: 'Dev Harness' },
  tables: [
    {
      id: 'prices',
      type: 'source',
      key: ['symbol'],
      columns: [
        { id: 'symbol', type: 'string' },
        { id: 'price', type: 'decimal' },
        { id: 'bidSize', type: 'int64' },
        { id: 'askSize', type: 'int64' },
      ],
    },
  ],
  panels: [
    {
      id: 'panel.prices',
      title: 'Prices',
      view: {
        type: 'table',
        table: 'prices',
        config: {
          columns: [
            { ref: 'symbol' },
            { ref: 'price', flashOnChange: true },
            { ref: 'bidSize' },
            { ref: 'askSize' },
          ],
          defaultSort: [{ column: 'symbol', dir: 'asc' }],
        },
      },
    },
  ],
  menus: [
    { id: 'menu.main', title: 'Market', items: [{ type: 'builtin', action: 'notifications' }] },
  ],
});

// A later metadata version that adds a second panel + menu item — used to test live adoption.
const METADATA_V2 = JSON.stringify({
  metadataVersion: '1.0',
  app: { id: 'dev-harness', version: '0.2.0', title: 'Dev Harness' },
  tables: [
    { id: 'prices', type: 'source', key: ['symbol'], columns: [{ id: 'symbol', type: 'string' }] },
  ],
  panels: [
    { id: 'panel.prices', title: 'Prices', view: { type: 'table', table: 'prices', config: {} } },
    {
      id: 'panel.top-movers',
      title: 'Top Movers',
      view: { type: 'table', table: 'prices', config: {} },
    },
  ],
  menus: [
    {
      id: 'menu.main',
      title: 'Market',
      items: [{ type: 'builtin', action: 'notifications' }],
    },
  ],
});

// Intent-resolver metadata (#69): panels declaring `intents` (FDC3 listensFor) + global intent actions —
// `ViewChart` handled by TWO panels (disambiguation), `ViewNews` by one (single-handler), `Nope` by none.
const METADATA_INTENT = JSON.stringify({
  metadataVersion: '1.0',
  app: { id: 'dev-harness', version: '0.1.0', title: 'Dev Harness' },
  tables: [
    { id: 'prices', type: 'source', key: ['symbol'], columns: [{ id: 'symbol', type: 'string' }] },
  ],
  panels: [
    { id: 'panel.prices', title: 'Prices', view: { type: 'table', table: 'prices', config: {} } },
    {
      id: 'panel.chart-a',
      title: 'Chart A',
      intents: ['ViewChart'],
      view: { type: 'table', table: 'prices', config: {} },
    },
    {
      id: 'panel.chart-b',
      title: 'Chart B',
      intents: ['ViewChart'],
      view: { type: 'table', table: 'prices', config: {} },
    },
    {
      id: 'panel.news',
      title: 'News',
      intents: ['ViewNews'],
      view: { type: 'table', table: 'prices', config: {} },
    },
  ],
  actions: [
    { name: 'raise-chart', label: 'Chart', target: { intent: 'ViewChart' } },
    { name: 'raise-news', label: 'News', target: { intent: 'ViewNews' } },
    { name: 'raise-nope', label: 'Nope', target: { intent: 'Nope' } },
  ],
});

/** The full prices schema (all four columns); a view can surface a subset that grows on an update. */
const PRICES_COLUMNS = [
  { id: 'symbol', type: 'string' },
  { id: 'price', type: 'decimal' },
  { id: 'bidSize', type: 'int64' },
  { id: 'askSize', type: 'int64' },
];

/** A prices Application Definition parameterised by the view's configured columns + the table schema. */
/** The prices app at 1.16, with the table's `mode` settable — `snapshot` makes it re-readable. */
function pullDef(mode: string): string {
  return JSON.stringify({
    metadataVersion: '1.16',
    app: { id: 'dev-harness', version: '0.1.0', title: 'Dev Harness' },
    tables: [
      {
        id: 'prices',
        type: 'source',
        key: ['symbol'],
        columns: PRICES_COLUMNS,
        ...(mode === '' ? {} : { mode, refreshMs: 0 }),
      },
    ],
    panels: [
      {
        id: 'panel.prices',
        title: 'Prices',
        view: {
          type: 'table',
          table: 'prices',
          config: {
            columns: [{ ref: 'symbol' }],
            defaultSort: [{ column: 'symbol', dir: 'asc' }],
          },
        },
      },
    ],
    menus: [
      { id: 'menu.main', title: 'Market', items: [{ type: 'builtin', action: 'notifications' }] },
    ],
  });
}

function pricesDef(
  viewColumns: { ref: string; flashOnChange?: boolean }[],
  tableColumns: { id: string; type: string }[] = PRICES_COLUMNS,
  version = '0.1.0'
): string {
  return JSON.stringify({
    metadataVersion: '1.0',
    app: { id: 'dev-harness', version, title: 'Dev Harness' },
    tables: [{ id: 'prices', type: 'source', key: ['symbol'], columns: tableColumns }],
    panels: [
      {
        id: 'panel.prices',
        title: 'Prices',
        view: {
          type: 'table',
          table: 'prices',
          config: { columns: viewColumns, defaultSort: [{ column: 'symbol', dir: 'asc' }] },
        },
      },
    ],
    menus: [
      { id: 'menu.main', title: 'Market', items: [{ type: 'builtin', action: 'notifications' }] },
    ],
  });
}

/** The SUBSCRIBED schema echo for prices (numeric ColumnType ordinals). */
const PRICES_SCHEMA_ECHO: SubscribedInfo = {
  schema: [
    { id: 'symbol', type: 1 },
    { id: 'price', type: 2 },
    { id: 'bidSize', type: 3 },
    { id: 'askSize', type: 4 },
  ],
  totalRows: 100,
};

/**
 * Opens a panel through the catalog DIALOG (ADR-0022 slice 3): the sidebar is gone — the Add
 * Panel topbar affordance opens the catalog (drawer-right by default, which stays open across
 * adds), and the panel's catalog entry carries the data-panel hook.
 */
async function openViaCatalog(panelTitle: string): Promise<void> {
  if (!document.querySelector('.sc-catalog-dialog')) {
    fireEvent.click(screen.getByRole('button', { name: 'Add Panel' }));
    await screen.findByRole('list', { name: 'Panel catalog' });
  }
  const dialog = document.querySelector('.sc-catalog-dialog') as HTMLElement;
  fireEvent.click(within(dialog).getByText(panelTitle));
}

/**
 * The Refresh control, found by its `data-action` rather than by accessible name.
 *
 * `getByRole('button', { name })` computes accessible names for every button on the page, and with a
 * grid mounted that is not slow, it is a hang (#167). The surfaces emit `data-action` for exactly
 * this.
 */
function refreshButton(): HTMLElement | null {
  return document.querySelector<HTMLElement>('[data-action="chrome.refresh"]');
}

function searchButton(): HTMLElement | null {
  return document.querySelector<HTMLElement>('[data-action="chrome.search"]');
}

/** The current grid's header labels. */
function gridHeaders(): string[] {
  return [...document.querySelectorAll('.sc-grid-header .sc-cell')].map((cell) =>
    cell.textContent.replace(/[▲▼]/g, '').trim()
  );
}

interface SavedWorkspace {
  id: string;
  name: string;
  document: string;
}

/** A fake ConnectionClient that records subscribe specs + workspace ops and drives SUBSCRIBED. */
function makeConnection(
  savedDocument?: string,
  deferMetadata = false
): {
  client: ConnectionClient;
  subscribeSpecs: SubscribeSpec[];
  linkJoins: [string, string][];
  /** `[panelId, channel]` — the channel is `undefined` for a leave-ALL (ADR-0031). */
  linkLeaves: [string, string | undefined][];
  emitSubscribed: (info: SubscribedInfo) => void;
  /** Fires the subscription-state callbacks (ADR-0035 §4: what a view is SHOWING). */
  emitSubState: (state: SubscriptionState) => void;
  /** How many times a mounted view's `refresh()` was invoked (slice 4d). */
  refreshCalls: () => number;
  /** Fires a TERMINAL subscribe reject (the chart swaps itself for an error card). */
  emitTerminalReject: (message?: string) => void;
  saves: SavedWorkspace[];
  recordedActions: { action: string; panelId?: string; detail?: Record<string, unknown> }[];
  loadCount: () => number;
  /** Sets what getMetadata returns (the live definition), for the metadata-update path. */
  setDefinition: (json: string) => void;
  /** Fires onMetadataUpdate listeners (a server push). */
  emitMetadataUpdate: () => void;
  /** Fires onNotification listeners (a server NOTIFICATION push). */
  emitNotification: (notification: NotificationMessage) => void;
  /** Fires onResourceChange('settings') listeners (another window's committed write; #99). */
  emitResourceChange: (id: string, document: string) => void;
  /** Deferred mode: resolve the nth pending getMetadata with a definition (out-of-order tests). */
  resolveMetadataAt: (index: number, json: string) => void;
  pendingMetadata: () => number;
  /** Injects a cross-window message as the worker would deliver it (host-stamped sender; #104). */
  emitWindowMessage: (fromWindowId: string, payload: unknown) => void;
  /** Preseed a stored resource document, so a mount LOADS it (ADR-0027: the startup-apply path). */
  seedResource: (kind: string, id: string, document: string) => void;
} {
  const subscribeSpecs: SubscribeSpec[] = [];
  const linkJoins: [string, string][] = [];
  const linkLeaves: [string, string | undefined][] = [];
  const subscribedCbs = new Set<(info: SubscribedInfo) => void>();
  const stateCbs = new Set<(state: SubscriptionState) => void>();
  let refreshCalls = 0;
  const rejectCbs = new Set<(rejection: SubscribeRejection) => void>();
  const metadataUpdateCbs = new Set<(update: MetadataUpdateMessage) => void>();
  const notificationCbs = new Set<(notification: NotificationMessage) => void>();
  const resourceChangeCbs = new Map<string, Set<(id: string, document: string) => void>>();
  const windowMessageCbs = new Set<(fromWindowId: string, payload: unknown) => void>();
  const metadataResolvers: ((definition: string) => void)[] = [];
  const saves: SavedWorkspace[] = [];
  const recordedActions: { action: string; panelId?: string; detail?: Record<string, unknown> }[] =
    [];
  // One in-memory store PER resource kind, SHARED across resources(kind) calls — so a second AppShell
  // mount (a "reload") sees what a prior one persisted (settings/theme survive a reload, #89).
  const resourceStores = new Map<
    string,
    Map<
      string,
      { id: string; name: string; document: string; revision: number; modifiedMs: number }
    >
  >();
  let loads = 0;
  let definition = '';

  const metadataResult = (def: string) => ({
    appId: 'dev-harness',
    version: '',
    etag: '',
    notModified: def === '',
    definition: def,
  });

  const client: ConnectionClient = {
    onStatus: () => () => {},
    status: () => ({ state: 'connected' }),
    onAuth: () => () => {},
    authState: () => 'authenticated',
    login: () => Promise.resolve(),
    logout: () => {},
    getMetadata: () =>
      deferMetadata
        ? new Promise((resolve) => {
            metadataResolvers.push((def) => {
              resolve(metadataResult(def));
            });
          })
        : Promise.resolve(metadataResult(definition)),
    onMetadataUpdate: (cb) => {
      metadataUpdateCbs.add(cb);
      return () => metadataUpdateCbs.delete(cb);
    },
    workspaces: {
      save: (id, name, document) => {
        saves.push({ id, name, document });
        return Promise.resolve({ id, name, document, revision: saves.length, modifiedMs: 1 });
      },
      load: (id) => {
        loads += 1;
        return Promise.resolve(
          savedDocument !== undefined
            ? { id, name: 'Default', document: savedDocument, revision: 1, modifiedMs: 1 }
            : undefined
        );
      },
      list: () => Promise.resolve([]),
      remove: () => Promise.resolve(),
    },
    resources: (kind: string) => {
      // The store for this kind, shared across calls (the theme editor + settings persistence use it).
      let store = resourceStores.get(kind);
      if (store === undefined) {
        store = new Map();
        resourceStores.set(kind, store);
      }
      const forKind = store;
      return {
        save: (id, name, document) => {
          const entry = {
            id,
            name,
            document,
            revision: (forKind.get(id)?.revision ?? 0) + 1,
            modifiedMs: 1,
          };
          forKind.set(id, entry);
          return Promise.resolve(entry);
        },
        load: (id) => Promise.resolve(forKind.get(id)),
        list: () => Promise.resolve([...forKind.values()]),
        remove: (id) => {
          forKind.delete(id);
          return Promise.resolve();
        },
      };
    },
    linkBus: {
      join: (panelId: string, channel: string) => linkJoins.push([panelId, channel]),
      leave: (panelId: string, channel?: string) => linkLeaves.push([panelId, channel]),
      broadcast: vi.fn(),
      event: vi.fn(),
      onContext: () => () => {},
    },
    windowId: () => 'test-window',
    sendToWindow: vi.fn(),
    broadcastToWindows: vi.fn(),
    onBeforeClose: () => () => {},
    onWindowMessage: (cb) => {
      windowMessageCbs.add(cb);
      return () => windowMessageCbs.delete(cb);
    },
    subscribe: (spec: SubscribeSpec): SubscriptionChannel => {
      subscribeSpecs.push(spec);
      return {
        subId: subscribeSpecs.length,
        onSubscribed: (cb) => {
          subscribedCbs.add(cb);
          return () => subscribedCbs.delete(cb);
        },
        onDelta: () => () => {},
        onReject: (cb) => {
          rejectCbs.add(cb);
          return () => rejectCbs.delete(cb);
        },
        refresh: vi.fn(() => {
          refreshCalls += 1;
          return Promise.resolve('applied' as const);
        }),
        onState: (cb) => {
          stateCbs.add(cb);
          return () => stateCbs.delete(cb);
        },
        onResnapshot: () => () => {},
        setViewport: vi.fn(),
        updateSort: vi.fn(),
        updateExpanded: vi.fn(),
        updateFilter: vi.fn(),
        locate: vi.fn(() => Promise.resolve({ found: false, index: 0, key: '' })),
        range: vi.fn(() =>
          Promise.resolve({ resolved: false, keys: [], truncated: false, spanCount: 0 })
        ),
        unsubscribe: vi.fn(),
      };
    },
    submitCommand: vi.fn(),
    onCommandEvent: () => () => {},
    releaseCommand: vi.fn(),
    onNotification: (cb) => {
      notificationCbs.add(cb);
      return () => notificationCbs.delete(cb);
    },
    onResourceChange: (resource, cb) => {
      let set = resourceChangeCbs.get(resource);
      if (set === undefined) {
        set = new Set();
        resourceChangeCbs.set(resource, set);
      }
      set.add(cb);
      return () => set.delete(cb);
    },
    recordAction: (action, opts) => {
      recordedActions.push({ action, panelId: opts?.panelId, detail: opts?.detail });
    },
    recordMetric: vi.fn(),
    // ADR-0029 §7. `unsupported` is the honest stand-in for a fake with no server behind it — the
    // deployment simply does not have the feature, which is exactly what a surface must tolerate.
    actionParams: vi.fn(() => Promise.resolve({ kind: 'unsupported' as const })),
  };

  return {
    client,
    subscribeSpecs,
    linkJoins,
    linkLeaves,
    emitTerminalReject: (message = 'not authorized') => {
      for (const cb of rejectCbs) {
        cb({ code: 7, message, terminal: true, stale: false });
      }
    },
    emitSubscribed: (info) => {
      for (const cb of subscribedCbs) {
        cb(info);
      }
    },
    refreshCalls: () => refreshCalls,
    emitSubState: (state) => {
      for (const cb of stateCbs) {
        cb(state);
      }
    },
    saves,
    recordedActions,
    loadCount: () => loads,
    setDefinition: (json) => {
      definition = json;
    },
    emitMetadataUpdate: () => {
      const update: MetadataUpdateMessage = {
        kind: 'metadataUpdate',
        appId: 'dev-harness',
        version: '0.2.0',
        etag: 'W/"v2"',
      };
      for (const cb of metadataUpdateCbs) {
        cb(update);
      }
    },
    emitNotification: (notification) => {
      for (const cb of notificationCbs) {
        cb(notification);
      }
    },
    emitWindowMessage: (fromWindowId, payload) => {
      for (const cb of windowMessageCbs) {
        cb(fromWindowId, payload);
      }
    },
    seedResource: (kind, id, document) => {
      let store = resourceStores.get(kind);
      if (store === undefined) {
        store = new Map();
        resourceStores.set(kind, store);
      }
      store.set(id, { id, name: id, document, revision: 1, modifiedMs: 0 });
    },
    emitResourceChange: (id, document) => {
      for (const cb of resourceChangeCbs.get('settings') ?? []) {
        cb(id, document);
      }
    },
    resolveMetadataAt: (index, json) => {
      metadataResolvers[index]?.(json);
    },
    pendingMetadata: () => metadataResolvers.length,
  };
}

/** Flush queued microtasks (e.g. the workspaces.load().then that wires autosave). */
function flushMicrotasks(): Promise<void> {
  return new Promise((resolve) => {
    setTimeout(resolve, 0);
  });
}

/**
 * The document with a 1.24 `defaultWorkspace` (ADR-0049): the first run comes from the APPLICATION's
 * metadata, through the interpreter, as in production (the `defaultPanels`/`defaultLinks` props are gone).
 */
function firstRun(
  json: string,
  panels: string[],
  links: Record<string, string[]> = {}
): ReturnType<typeof parseAppModel> {
  const doc = JSON.parse(json) as Record<string, unknown>;
  return parseAppModel(
    JSON.stringify({ ...doc, metadataVersion: '1.24', defaultWorkspace: { panels, links } })
  );
}

describe('AppShell', () => {
  // The theme engine seeds its selection from a localStorage fast-path (#89); clear it so each test starts
  // from the app default rather than inheriting a prior test's persisted pick.
  beforeEach(() => {
    localStorage.clear();
  });

  it('renders the menu bar and view catalog from the model', async () => {
    const { client } = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={client} />);

    expect(screen.getByRole('navigation', { name: 'Application menu' })).toBeInTheDocument();
    expect(screen.getByText('Market')).toBeInTheDocument();
    // The fixed sidebar is gone (ADR-0022 slice 3): no complementary region, no panel buttons
    // until the catalog DIALOG opens from the topbar's Add Panel affordance.
    expect(screen.queryByRole('complementary', { name: 'Panel catalog' })).toBeNull();
    expect(screen.queryAllByRole('button', { name: 'Prices' })).toHaveLength(0);
    fireEvent.click(screen.getByRole('button', { name: 'Add Panel' }));
    expect(await screen.findByRole('list', { name: 'Panel catalog' })).toBeInTheDocument();
    expect(screen.getAllByText('Prices')).toHaveLength(1); // the catalog entry (dialog-only)
  });

  it('boots the theme engine and writes the active theme tokens to :root', () => {
    const { client } = makeConnection();
    document.documentElement.removeAttribute('style'); // clean slate
    render(<AppShell model={parseAppModel(METADATA)} connection={client} />);
    const root = document.documentElement.style;
    // Default built-in light theme (ADR-0020): literal semantic anchor + a component alias var() chain.
    expect(root.getPropertyValue('--sc-color-bg-base')).toBe('#f5f5f5');
    expect(root.getPropertyValue('--sc-table-header-bg')).toBe('var(--sc-color-bg-base)');
    expect(root.getPropertyValue('--sc-row-height')).toBe('28px'); // normal density
  });

  /** Drive an antd Select theme dropdown (#110): open it, click an option in the portalled list. */
  async function pickThemeOption(axisLabel: string, option: string): Promise<void> {
    const combo = screen.getByLabelText(axisLabel);
    // antd Select opens on mousedown; fire it on the labeled element itself (it bubbles to the
    // selector regardless of which inner node carries the aria-label in this antd version).
    fireEvent.mouseDown(combo.closest('.ant-select') ?? combo);
    const item = await waitFor(() => {
      const el = [...document.querySelectorAll('.ant-select-item-option-content')].find(
        (o) => o.textContent === option
      );
      if (!el) {
        throw new Error(`option ${option} not rendered`);
      }
      return el;
    });
    fireEvent.click(item);
  }

  it('renders the color + density switcher DROPDOWNS in the top bar (built-in themes)', () => {
    const { client } = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={client} />);
    // Dropdowns (#110): the closed selects show the ACTIVE value per axis; the option lists
    // live in the (unopened) popups.
    expect(screen.getByLabelText('Color theme')).toBeInTheDocument();
    expect(screen.getByLabelText('Density')).toBeInTheDocument();
    expect(screen.getByText('light')).toBeInTheDocument(); // active color value visible
    expect(screen.getByText('normal')).toBeInTheDocument(); // active density value visible
    expect(screen.queryByText('compact')).toBeNull(); // non-active options only in the popup
  });

  const bgBase = (): string =>
    document.documentElement.style.getPropertyValue('--sc-color-bg-base');

  // The switcher is disabled until settings load (#89 pre-load race guard). Wait for it to enable — by
  // then the initial load has resolved (settingsLoaded), so the switcher writes won't be clobbered.
  // Asserted on the CONTROL (not a widget-specific class): a selector for a widget that no longer
  // exists would make this guard vacuously green (review of #110 caught exactly that).
  const themeReady = (): Promise<void> =>
    waitFor(() => {
      expect(screen.getByLabelText('Color theme')).toBeEnabled();
    });

  it('switches the theme through the persisted setting: a switcher pick applies to :root (#89)', async () => {
    const { client } = makeConnection();
    document.documentElement.removeAttribute('style');
    render(<AppShell model={parseAppModel(METADATA)} connection={client} />);
    await themeReady();
    expect(bgBase()).toBe('#f5f5f5'); // default light after boot
    // The switcher no longer mutates the engine directly (#89) — it writes theme.color and a shell
    // apply-effect applies it. A pick must still repaint :root, proving the single-authority wiring works.
    await pickThemeOption('Color theme', 'dark');
    await waitFor(() => {
      expect(bgBase()).toBe('#141414');
    });
  });

  it('applies a theme.color committed by ANOTHER window live, without reload (#99)', async () => {
    const { client, emitResourceChange } = makeConnection();
    document.documentElement.removeAttribute('style');
    render(<AppShell model={parseAppModel(METADATA)} connection={client} />);
    await themeReady(); // settingsLoaded ⇒ the theme apply-effects are active
    expect(bgBase()).toBe('#f5f5f5'); // default light after boot

    // Another window in the same session committed the dark color theme; the worker fans it to this window
    // (#99). No reload/reconnect: the shell's settings service adopts it and the apply-effect repaints :root.
    act(() => {
      emitResourceChange('global', JSON.stringify({ 'theme.color': 'theme.dark' }));
    });
    await waitFor(() => {
      expect(bgBase()).toBe('#141414');
    });
  });

  it('restores the theme from the SERVER setting across a reload, not just the localStorage cache (#89)', async () => {
    const { client } = makeConnection();
    document.documentElement.removeAttribute('style');
    const first = render(<AppShell model={parseAppModel(METADATA)} connection={client} />);
    await themeReady();
    await pickThemeOption('Color theme', 'dark');
    await waitFor(() => {
      expect(bgBase()).toBe('#141414');
    });
    // The global setting write is debounced (connection-settings-store, 500 ms) — let it flush to the
    // shared store before the reload, otherwise there's nothing durable to restore.
    await new Promise((resolve) => setTimeout(resolve, 600));
    first.unmount();

    // Drop the localStorage fast-path so the SECOND mount (a "reload") must restore from the persisted
    // SERVER setting alone — proving durability, not just the per-device cache.
    localStorage.clear();
    document.documentElement.removeAttribute('style');
    render(<AppShell model={parseAppModel(METADATA)} connection={client} />);
    await waitFor(() => {
      expect(bgBase()).toBe('#141414'); // the global theme.color loaded + applied — survived the reload
    });
  });

  it('persists a theme SAVED via the editor across a reload (reconciles theme.color) (#89)', async () => {
    const { client } = makeConnection();
    document.documentElement.removeAttribute('style');
    const first = render(<AppShell model={parseAppModel(METADATA)} connection={client} />);
    await themeReady(); // ensure settingsLoaded so the editor reconcile write isn't clobbered by load

    // Open the theme editor, copy the built-in DARK theme, and save it. saveTheme switches the engine to
    // the owned copy AND the shell reconciles theme.color to it (the editor bypasses the switcher).
    fireEvent.click(document.querySelector('[data-action="chrome.themes"]') as HTMLElement);
    // By HOOK, not by accessible name. A `getByRole(..., { name })` computes accessible names across
    // the container it is given, and this test renders the WHOLE shell — antd plus Dockview plus the
    // theme list. Measured, the two name queries here cost 3.7s and 1.1s of a 6.3s test, against
    // 181ms and 58ms for the clicks they were finding: nearly all of this test's runtime went to
    // looking for two buttons, which is what put it over its budget under suite load (#167).
    await waitFor(() => {
      expect(document.querySelector('[data-theme-copy="theme.dark"]')).not.toBeNull();
    });
    fireEvent.click(document.querySelector('[data-theme-copy="theme.dark"]') as HTMLElement);
    await waitFor(() => {
      expect(document.querySelector('[data-theme-save]')).not.toBeNull();
    });
    fireEvent.click(document.querySelector('[data-theme-save]') as HTMLElement);
    await waitFor(() => {
      expect(bgBase()).toBe('#141414'); // live-switched to the saved (dark-derived) copy
    });
    // Let the debounced theme.color reconcile write flush to the shared settings store before the reload.
    await new Promise((resolve) => setTimeout(resolve, 600));
    first.unmount();

    // Reload WITHOUT the cache: the saved user theme is re-fetched (loadUserThemes) and theme.color — which
    // the editor reconcile persisted — re-selects it, so the editor pick survives the reload too.
    localStorage.clear();
    document.documentElement.removeAttribute('style');
    render(<AppShell model={parseAppModel(METADATA)} connection={client} />);
    await waitFor(() => {
      expect(bgBase()).toBe('#141414');
    });
  });

  it('opens a table view: subscribes with the view spec and builds the grid from its columns', async () => {
    const { client, subscribeSpecs, emitSubscribed } = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={client} />);

    // Open via the catalog dialog immediately — potentially before Dockview's onReady has wired
    // the controller. The shell queues the request and flushes it on ready, so an eager add still
    // opens the view (no dropped click).
    await openViaCatalog('Prices');
    await waitFor(() => {
      expect(subscribeSpecs.length).toBeGreaterThan(0);
    });

    expect(subscribeSpecs[0]).toMatchObject({
      tableRef: 'prices',
      first: 0,
      last: 49,
      cadenceMs: 100,
      sort: [{ column: 'symbol', dir: 'asc' }],
    });

    // The grid is built once the SUBSCRIBED schema arrives; it renders the view's configured columns.
    emitSubscribed({
      schema: [
        { id: 'symbol', type: 1 },
        { id: 'price', type: 2 },
        { id: 'bidSize', type: 3 },
        { id: 'askSize', type: 4 },
      ],
      totalRows: 100,
    });

    await waitFor(() => {
      expect(document.querySelector('.sc-grid')).not.toBeNull();
    });
    const headers = [...document.querySelectorAll('.sc-grid-header .sc-cell')].map(
      (cell) => cell.textContent
    );
    expect(headers).toEqual(['Symbol ▲', 'Price', 'Bid Size', 'Ask Size']);
  });

  it('attempts to restore the saved workspace once the layout is ready', async () => {
    const { client, loadCount } = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={client} />);
    await waitFor(() => {
      expect(loadCount()).toBe(2); // boot restore + saver-accession re-load (v2)
    });
  });

  it('opens defaultViews on a fresh session (no saved workspace)', async () => {
    const { client, subscribeSpecs } = makeConnection(); // no savedDocument ⇒ load resolves undefined
    render(<AppShell model={firstRun(METADATA, ['panel.prices'])} connection={client} />);
    // The prices view opens automatically (no click) once the load settles with no saved workspace.
    await waitFor(() => {
      expect(subscribeSpecs.some((s) => s.tableRef === 'prices')).toBe(true);
    });
  });

  it('seeds first-run LINKS from defaultWorkspace.links, with no audit (ADR-0031, ADR-0049)', async () => {
    // The channel form of this shipped as #92 and would simply have stopped working; the edge form
    // has to resolve panel ids to INSTANCE ids, which is only possible because every opened panel is
    // minted one. A source that is not itself among the opened defaults is skipped rather than
    // recorded as a dangling edge.
    const conn = makeConnection(); // fresh session
    render(
      <AppShell
        model={firstRun(METADATA_V2, ['panel.prices', 'panel.top-movers'], {
          'panel.top-movers': ['panel.prices', 'panel.never-opened'],
          'panel.also-not-opened': ['panel.prices'],
        })}
        connection={conn.client}
      />
    );
    await waitFor(() => {
      expect(conn.subscribeSpecs.some((s) => s.tableRef === 'prices')).toBe(true);
    });
    // Joined on the bus, so the seeded link works in THIS session rather than only after a reload.
    // Asserted on the bus rather than on a saved document, because first-run seeding runs under the
    // same autosave suppression as the default opens — nothing is written until the user's first
    // real change, which is the behaviour #92 established and this keeps.
    await waitFor(() => {
      expect(conn.linkJoins.some(([panelId]) => panelId === 'panel.top-movers')).toBe(true);
    });
    const joined = conn.linkJoins.filter(([panelId]) => panelId === 'panel.top-movers');
    // Exactly ONE source: the panel that never opened resolves to no instance and is skipped rather
    // than recorded as a dangling edge.
    expect(joined).toHaveLength(1);
    expect(joined[0]?.[1]).toMatch(/^panel:i-/);
    // A sink that never opened is not seeded at all.
    expect(conn.linkJoins.some(([panelId]) => panelId === 'panel.also-not-opened')).toBe(false);
    // A default is not a user action, so it records NO panel.link audit — the same rule the
    // first-run panel.open already follows.
    expect(conn.recordedActions.some((a) => a.action === 'panel.link')).toBe(false);
  });

  it("the event log is the APPLICATION's choice (chrome.eventLog, ADR-0049): absent, then on and off by refresh", async () => {
    const base = JSON.parse(METADATA) as Record<string, unknown>;
    const withLog = (on: boolean): string =>
      JSON.stringify({
        ...base,
        metadataVersion: '1.24',
        ...(on ? { chrome: { eventLog: {} } } : {}),
      });
    const catalogTitles = async (): Promise<string[]> => {
      if (!document.querySelector('.sc-catalog-dialog')) {
        fireEvent.click(screen.getByRole('button', { name: 'Add Panel' }));
      }
      const list = await screen.findByRole('list', { name: 'Panel catalog' });
      const titles = within(list)
        .getAllByRole('listitem')
        .map((li) => li.textContent);
      fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
      return titles;
    };
    const conn = makeConnection();
    conn.setDefinition(withLog(false));
    render(<AppShell model={parseAppModel(withLog(false))} connection={conn.client} />);
    expect((await catalogTitles()).some((t) => t.includes('Panel Events'))).toBe(false);
    // A refresh turning it ON adds it (the mutation "inject at boot only" turns this red).
    conn.setDefinition(withLog(true));
    conn.emitMetadataUpdate();
    await waitFor(
      async () => {
        expect((await catalogTitles()).some((t) => t.includes('Panel Events'))).toBe(true);
      },
      { timeout: 10_000 }
    );
    // And a refresh turning it OFF removes it.
    conn.setDefinition(withLog(false));
    conn.emitMetadataUpdate();
    await waitFor(
      async () => {
        expect((await catalogTitles()).some((t) => t.includes('Panel Events'))).toBe(false);
      },
      { timeout: 10_000 }
    );
  });

  it('a metadata refresh during boot that adds the first-run panel: it still opens (ADR-0049, round 6)', async () => {
    // The boot model lacks panel.prices; a refresh landing before the workspace load answers adds it
    // AND names it as the first run. openWith must resolve from the NEWEST model, not the closure
    // dockview captured at ready, or the first run names a panel it cannot open.
    const doc = JSON.parse(METADATA) as { panels: { id: string }[] } & Record<string, unknown>;
    const boot = JSON.stringify({
      ...doc,
      metadataVersion: '1.24',
      panels: doc.panels.filter((p) => p.id !== 'panel.prices'),
    });
    const live = JSON.stringify({
      ...doc,
      metadataVersion: '1.24',
      defaultWorkspace: { panels: ['panel.prices'], links: {} },
    });
    const conn = makeConnection();
    let release: () => void = () => undefined;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    const workspaces = conn.client.workspaces;
    const load = workspaces.load.bind(workspaces);
    Object.assign(workspaces, { load: (id: string) => gate.then(() => load(id)) });
    conn.setDefinition(live);
    render(<AppShell model={parseAppModel(boot)} connection={conn.client} />);
    await new Promise((r) => setTimeout(r, 50));
    conn.emitMetadataUpdate();
    // The refresh is ADOPTED while the load is still held: the catalog now offers Prices.
    fireEvent.click(screen.getByRole('button', { name: 'Add Panel' }));
    const list = await screen.findByRole('list', { name: 'Panel catalog' });
    await waitFor(() => {
      expect(within(list).queryByText('Prices')).not.toBeNull();
    });
    fireEvent.keyDown(document.activeElement ?? document.body, { key: 'Escape' });
    release();
    await waitFor(() => {
      expect(conn.subscribeSpecs.some((s) => s.tableRef === 'prices')).toBe(true);
    });
  });

  it('a first-run panel id that names no panel is skipped; the rest still open (ADR-0049 D1)', async () => {
    const { client, subscribeSpecs } = makeConnection();
    render(
      <AppShell model={firstRun(METADATA, ['panel.nope', 'panel.prices'])} connection={client} />
    );
    await waitFor(() => {
      expect(subscribeSpecs.some((s) => s.tableRef === 'prices')).toBe(true);
    });
  });

  it('chrome.eventLog in the BOOT model puts the log in the catalog (ADR-0049)', async () => {
    const base = JSON.parse(METADATA) as Record<string, unknown>;
    const on = JSON.stringify({ ...base, metadataVersion: '1.24', chrome: { eventLog: {} } });
    const conn = makeConnection();
    conn.setDefinition(on);
    render(<AppShell model={parseAppModel(on)} connection={conn.client} />);
    fireEvent.click(screen.getByRole('button', { name: 'Add Panel' }));
    const list = await screen.findByRole('list', { name: 'Panel catalog' });
    expect(within(list).queryByText('Panel Events')).not.toBeNull();
  });

  it('a saved document whose layout fails to RESTORE is not a first run: nothing is seeded (ADR-0049 D5)', async () => {
    // It parses (a v2 document with a main window) but its dock layout cannot be restored: the layout
    // controller refuses its shape before Dockview is touched. Either way defaults run only when there is
    // NO document, which is what this pins.
    const broken = JSON.stringify({
      version: 2,
      windows: [
        {
          key: MAIN_WINDOW_KEY,
          layout: { grid: { root: 'not a node' }, panels: 7 },
          viewState: {},
          panelFramework: {},
        },
      ],
    });
    const { client, loadCount, subscribeSpecs } = makeConnection(broken);
    render(<AppShell model={firstRun(METADATA, ['panel.prices'])} connection={client} />);
    await waitFor(() => {
      expect(loadCount()).toBeGreaterThanOrEqual(1);
    });
    await new Promise((r) => setTimeout(r, 50));
    expect(subscribeSpecs.some((s) => s.tableRef === 'prices')).toBe(false);
  });

  it('a saved document that does not parse is not a first run: nothing opens (ADR-0049 D1)', async () => {
    const { client, loadCount, subscribeSpecs } = makeConnection(
      '{"version": 99, "garbage": true}'
    );
    render(<AppShell model={firstRun(METADATA, ['panel.prices'])} connection={client} />);
    await waitFor(() => {
      expect(loadCount()).toBeGreaterThanOrEqual(1);
    });
    await new Promise((r) => setTimeout(r, 50));
    expect(subscribeSpecs.some((s) => s.tableRef === 'prices')).toBe(false);
  });

  it('does NOT open defaultViews when a saved workspace exists (restore path wins)', async () => {
    const { client, loadCount, subscribeSpecs } = makeConnection(
      '{"version":1,"layout":{},"viewState":{}}'
    );
    render(<AppShell model={firstRun(METADATA, ['panel.prices'])} connection={client} />);
    await waitFor(() => {
      expect(loadCount()).toBe(2); // boot restore + saver-accession re-load (v2)
    });
    await flushMicrotasks();
    expect(subscribeSpecs.some((s) => s.tableRef === 'prices')).toBe(false); // defaults NOT seeded
  });

  it('adopts a metadata update live: a newly-published view appears in the menu without reload', async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);

    // The catalog dialog is the panel surface now: open it and check the initial inventory.
    fireEvent.click(screen.getByRole('button', { name: 'Add Panel' }));
    await screen.findByRole('list', { name: 'Panel catalog' });
    expect(screen.getAllByText('Prices')).toHaveLength(1);
    expect(screen.queryByText('Top Movers')).toBeNull();

    // The server publishes a new version (adds view.top-movers) and pushes METADATA_UPDATE.
    conn.setDefinition(METADATA_V2);
    conn.emitMetadataUpdate();

    // The shell re-fetches + re-renders the catalog live — the new view appears, no reload.
    await waitFor(() => {
      expect(screen.getAllByText('Top Movers')).toHaveLength(1);
    });
    // The existing view is still present.
    expect(screen.getAllByText('Prices')).toHaveLength(1);
  });

  it('offers Refresh only where a view can be re-read, and reaches that view (ADR-0035 slice 4d)', async () => {
    const conn = makeConnection();
    // The SAME app twice, differing only in the table's `mode`: a control that appeared for both
    // would be a control that cannot tell what it can do.
    const pull = pullDef('snapshot');
    conn.setDefinition(pull);
    const mounted = render(<AppShell model={parseAppModel(pull)} connection={conn.client} />);
    await openViaCatalog('Prices');
    await waitFor(() => {
      expect(conn.subscribeSpecs.length).toBe(1);
    });
    conn.emitSubscribed(PRICES_SCHEMA_ECHO);

    const button = await waitFor(() => {
      const found = refreshButton();
      expect(found).not.toBeNull();
      return found as HTMLElement;
    });
    fireEvent.click(button);

    // Reaches the VIEW's own subscription — the shell never learns a sub id.
    await waitFor(() => {
      expect(conn.refreshCalls()).toBe(1);
    });
    mounted.unmount();

    // ...and a PUSH table offers nothing: there is nothing to re-read, so the control is ABSENT
    // rather than present-and-refusing.
    const push = pullDef('');
    const conn2 = makeConnection();
    conn2.setDefinition(push);
    render(<AppShell model={parseAppModel(push)} connection={conn2.client} />);
    await openViaCatalog('Prices');
    await waitFor(() => {
      expect(conn2.subscribeSpecs.length).toBe(1);
    });
    conn2.emitSubscribed(PRICES_SCHEMA_ECHO);
    expect(refreshButton()).toBeNull();
  });

  /**
   * The Search control is offered exactly where the view can answer a search (#223) — declares
   * `search`, not hierarchical, and at least one `searchable` column whose DECLARED type is text.
   *
   * Driven through the shell because the guard is model-derived inside it; asserted on `data-action`
   * rather than an accessible name for the reason `refreshButton` gives (#167).
   */
  it('offers Search on a searchable view and withholds it where nothing can be searched', async () => {
    const searchDef = (
      viewColumns: { ref: string; searchable?: boolean }[],
      search = true
    ): string =>
      JSON.stringify({
        // 1.16 like pullDef: the action PIN MODEL is 1.9+, so a 1.0 document cannot pin a framework
        // control into a view toolbar at all — which is how the first version of this test failed.
        metadataVersion: '1.16',
        app: { id: 'dev-harness', version: '0.1.0', title: 'Dev Harness' },
        tables: [{ id: 'prices', type: 'source', key: ['symbol'], columns: PRICES_COLUMNS }],
        panels: [
          {
            id: 'panel.prices',
            title: 'Prices',
            view: {
              type: 'table',
              table: 'prices',
              config: {
                columns: viewColumns,
                search,
                defaultSort: [{ column: 'symbol', dir: 'asc' }],
              },
            },
          },
        ],
        menus: [
          {
            id: 'menu.main',
            title: 'Market',
            items: [{ type: 'builtin', action: 'notifications' }],
          },
        ],
      });

    // A TEXT column marked searchable: offered.
    const d1 = searchDef([{ ref: 'symbol', searchable: true }, { ref: 'price' }]);
    const conn = makeConnection();
    conn.setDefinition(d1);
    const mounted = render(<AppShell model={parseAppModel(d1)} connection={conn.client} />);
    await openViaCatalog('Prices');
    conn.emitSubscribed(PRICES_SCHEMA_ECHO);
    await waitFor(() => {
      expect(searchButton()).not.toBeNull();
    });
    mounted.unmount();

    // The same document with `search` off: nothing to offer.
    const d2 = searchDef([{ ref: 'symbol', searchable: true }], false);
    const conn2 = makeConnection();
    conn2.setDefinition(d2);
    const m2 = render(<AppShell model={parseAppModel(d2)} connection={conn2.client} />);
    await openViaCatalog('Prices');
    conn2.emitSubscribed(PRICES_SCHEMA_ECHO);
    expect(searchButton()).toBeNull();
    m2.unmount();

    // `search` on, but the only searchable column is an int64 — `contains` cannot match it, so the
    // control is ABSENT rather than present-and-inert. This is the case the publish rule refuses from
    // 1.19; the guard declines it at EVERY version, which is why the fence costs no behaviour.
    const d3 = searchDef([{ ref: 'bidSize', searchable: true }]);
    const conn3 = makeConnection();
    conn3.setDefinition(d3);
    const m3 = render(<AppShell model={parseAppModel(d3)} connection={conn3.client} />);
    await openViaCatalog('Prices');
    conn3.emitSubscribed(PRICES_SCHEMA_ECHO);
    expect(searchButton()).toBeNull();
    m3.unmount();
  });

  it('shows what an open view is SHOWING in its toolbar (ADR-0035 §4)', async () => {
    const conn = makeConnection();
    conn.setDefinition(pricesDef([{ ref: 'symbol' }, { ref: 'price' }]));
    render(
      <AppShell
        model={parseAppModel(pricesDef([{ ref: 'symbol' }, { ref: 'price' }]))}
        connection={conn.client}
      />
    );
    await openViaCatalog('Prices');
    await waitFor(() => {
      expect(conn.subscribeSpecs.length).toBe(1);
    });
    conn.emitSubscribed(PRICES_SCHEMA_ECHO);
    // Nothing wrong, nothing shown: chrome that is always there is chrome nobody reads.
    expect(screen.queryByTestId('view-state')).toBeNull();

    act(() => {
      conn.emitSubState({
        health: 'stale',
        incomplete: true,
        data: { kind: 'known', incomplete: true, pending: false },
      });
    });

    // The whole point of the slice, and the half this signal has never had: the state does not just
    // arrive, a view RENDERS it. Asserted through the shell rather than the indicator alone, because
    // what has failed before is the WIRING — the mount and the toolbar have to reach the same store.
    await waitFor(() => {
      expect(screen.getByText('Stale')).toBeInTheDocument();
    });
    expect(screen.getByText('Partial')).toBeInTheDocument();

    act(() => {
      conn.emitSubState({
        health: 'live',
        incomplete: false,
        data: { kind: 'known', incomplete: false, pending: false },
      });
    });
    await waitFor(() => {
      expect(screen.queryByTestId('view-state')).toBeNull();
    });
  });

  it('re-adopts an additive change into an OPEN panel in place: an added column appears, no re-subscribe (O8)', async () => {
    const conn = makeConnection();
    conn.setDefinition(pricesDef([{ ref: 'symbol' }, { ref: 'price' }]));
    render(
      <AppShell
        model={parseAppModel(pricesDef([{ ref: 'symbol' }, { ref: 'price' }]))}
        connection={conn.client}
      />
    );
    // Open the prices panel and build its grid over the SUBSCRIBED schema.
    await openViaCatalog('Prices');
    await waitFor(() => {
      expect(conn.subscribeSpecs.length).toBe(1);
    });
    conn.emitSubscribed(PRICES_SCHEMA_ECHO);
    await waitFor(() => {
      expect(gridHeaders()).toContain('Price');
    });
    expect(gridHeaders()).not.toContain('Bid Size'); // not configured yet

    // The app publishes a version that surfaces two more (already-in-schema) columns → push the update.
    conn.setDefinition(
      pricesDef([{ ref: 'symbol' }, { ref: 'price' }, { ref: 'bidSize' }, { ref: 'askSize' }])
    );
    conn.emitMetadataUpdate();

    // The OPEN panel re-adopts the added columns in place — no reload badge, no new subscription.
    await waitFor(() => {
      expect(gridHeaders()).toContain('Bid Size');
    });
    expect(gridHeaders()).toContain('Ask Size');
    expect(conn.subscribeSpecs.length).toBe(1); // re-adopted in place, not re-subscribed
    const badge = document.querySelector<HTMLElement>('.sc-panel-reload');
    expect(badge?.style.display).toBe('none'); // additive ⇒ no reload badge
  });

  it('badges an OPEN panel for reload on a breaking change; reload re-mounts on the new definition (O8)', async () => {
    const conn = makeConnection();
    conn.setDefinition(pricesDef([{ ref: 'symbol' }, { ref: 'price' }]));
    render(
      <AppShell
        model={parseAppModel(pricesDef([{ ref: 'symbol' }, { ref: 'price' }]))}
        connection={conn.client}
      />
    );
    await openViaCatalog('Prices');
    await waitFor(() => {
      expect(conn.subscribeSpecs.length).toBe(1);
    });
    conn.emitSubscribed(PRICES_SCHEMA_ECHO);
    await waitFor(() => {
      expect(gridHeaders()).toContain('Price');
    });

    // A BREAKING change: the prices table drops columns (schema shrinks to just `symbol`).
    conn.setDefinition(pricesDef([{ ref: 'symbol' }], [{ id: 'symbol', type: 'string' }], '0.3.0'));
    conn.emitMetadataUpdate();

    // The open panel keeps running on its old definition but shows the reload badge.
    const badge = await waitFor(() => {
      const el = document.querySelector<HTMLElement>('.sc-panel-reload');
      if (!el || el.style.display === 'none') {
        throw new Error('reload badge not shown');
      }
      return el;
    });
    expect(badge.textContent).toContain('Reload');

    // Clicking Reload closes + reopens the panel on the new definition → re-subscribes + audits.
    fireEvent.click(badge.querySelector('button') as HTMLButtonElement);
    await waitFor(() => {
      expect(conn.subscribeSpecs.length).toBe(2); // re-subscribed on reload
    });
    expect(conn.recordedActions.some((a) => a.action === 'panel.reload')).toBe(true);
  });

  it('keeps the reload badge across a later update until the panel is reloaded (O8 pending-reload)', async () => {
    const conn = makeConnection();
    conn.setDefinition(pricesDef([{ ref: 'symbol' }, { ref: 'price' }]));
    render(
      <AppShell
        model={parseAppModel(pricesDef([{ ref: 'symbol' }, { ref: 'price' }]))}
        connection={conn.client}
      />
    );
    await openViaCatalog('Prices');
    await waitFor(() => {
      expect(conn.subscribeSpecs.length).toBe(1);
    });
    conn.emitSubscribed(PRICES_SCHEMA_ECHO);
    await waitFor(() => {
      expect(gridHeaders()).toContain('Price');
    });

    // A breaking change (schema shrinks) badges the panel for reload.
    conn.setDefinition(pricesDef([{ ref: 'symbol' }], [{ id: 'symbol', type: 'string' }], '0.3.0'));
    conn.emitMetadataUpdate();
    await waitFor(() => {
      expect(document.querySelector<HTMLElement>('.sc-panel-reload')?.style.display).toBe('flex');
    });

    // A SUBSEQUENT (unchanged-vs-0.3.0) update must NOT clear the badge — the panel still runs on the
    // pre-breaking definition it was mounted with, so it stays pending reload.
    conn.setDefinition(pricesDef([{ ref: 'symbol' }], [{ id: 'symbol', type: 'string' }], '0.4.0'));
    conn.emitMetadataUpdate();
    await flushMicrotasks();
    await flushMicrotasks();
    expect(document.querySelector<HTMLElement>('.sc-panel-reload')?.style.display).toBe('flex');
  });

  it('ignores a stale (out-of-order) metadata refresh response', async () => {
    const conn = makeConnection(undefined, true); // deferred getMetadata
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);

    // Two updates → two overlapping refreshes (gen1, gen2).
    conn.emitMetadataUpdate();
    conn.emitMetadataUpdate();
    await waitFor(() => {
      expect(conn.pendingMetadata()).toBe(2);
    });

    // The latest refresh (gen2) resolves first with v2 (adds Top Movers) → applied. The catalog
    // dialog is the panel surface; open it to observe the inventory.
    conn.resolveMetadataAt(1, METADATA_V2);
    fireEvent.click(screen.getByRole('button', { name: 'Add Panel' }));
    await screen.findByRole('list', { name: 'Panel catalog' });
    await waitFor(() => {
      expect(screen.getAllByText('Top Movers')).toHaveLength(1);
    });

    // The stale earlier refresh (gen1) resolves later with the baseline → must be IGNORED.
    conn.resolveMetadataAt(0, METADATA);
    await flushMicrotasks();
    expect(screen.getAllByText('Top Movers')).toHaveLength(1);
  });

  it('ignores a refresh that goes stale WHILE it is interpreting (ADR-0030)', async () => {
    // The other half of out-of-order, and it only exists because `interpret` became async: a refresh
    // can now pass the pre-fetch guard and be superseded *during* the icon-set await, in a window
    // that did not exist when the guard was written. The test above cannot reach it — there the
    // stale response arrives last, so it fails the guard before the await and never gets near the
    // re-check. Deleting the post-await `stale()` call leaves that test green and this one red.
    //
    // No mocking and no timing guesswork. `interpret` is `async`, so after exactly one microtask
    // turn the refresh callback has certainly STARTED (it was queued ahead of us) and has certainly
    // NOT finished (it is suspended on an await). That is the whole window, held open on purpose.
    await loadIconSet(); // so the await below is a plain microtask, not a real chunk fetch
    const conn = makeConnection(undefined, true); // deferred getMetadata
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);

    conn.emitMetadataUpdate();
    await waitFor(() => {
      expect(conn.pendingMetadata()).toBe(1);
    });

    // gen1 resolves with the definition that ADDS Top Movers...
    conn.resolveMetadataAt(0, METADATA_V2);
    await Promise.resolve(); // gen1 is now inside `await interpret(...)`
    // ...and is superseded right there.
    conn.emitMetadataUpdate();
    await flushMicrotasks();
    await flushMicrotasks();

    // So its definition must never land. Observed through the catalog, the same surface the test
    // above uses: if the re-check were gone, Top Movers would be in this list.
    fireEvent.click(screen.getByRole('button', { name: 'Add Panel' }));
    await screen.findByRole('list', { name: 'Panel catalog' });
    expect(screen.queryByText('Top Movers')).toBeNull();
  });

  it('autosaves the layout after a view is opened, and restores it on a fresh shell', async () => {
    // Phase 1: open a view and capture the autosaved workspace document.
    const first = makeConnection();
    const view = render(<AppShell model={parseAppModel(METADATA)} connection={first.client} />);
    await waitFor(() => {
      expect(first.loadCount()).toBe(2); // boot restore + saver-accession re-load (v2)
    });
    await flushMicrotasks(); // let the load().then wire autosave before we make a change

    await openViaCatalog('Prices');

    await waitFor(
      () => {
        expect(first.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );
    const savedDocument = first.saves.at(-1)?.document ?? '';
    // The persisted layout is the serialized dock tree carrying the opened view's content id.
    expect(savedDocument).toContain('panel.prices');
    view.unmount();

    // Phase 2: a fresh shell handed that saved document restores the view — no click needed.
    const second = makeConnection(savedDocument);
    render(<AppShell model={parseAppModel(METADATA)} connection={second.client} />);
    await waitFor(
      () => {
        expect(second.subscribeSpecs.map((s) => s.tableRef)).toContain('prices');
      },
      { timeout: 3000 }
    );
  });

  it('gives every panel a link identity, and keeps it across a save/restore round trip (ADR-0031)', async () => {
    const first = makeConnection();
    const view = render(<AppShell model={parseAppModel(METADATA)} connection={first.client} />);
    await waitFor(() => {
      expect(first.loadCount()).toBe(2);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(first.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );

    const idOf = (document: string): string | undefined =>
      (
        JSON.parse(document) as {
          windows: { panelFramework: Record<string, { instanceId?: string }> }[];
        }
      ).windows[0]?.panelFramework['panel.prices']?.instanceId;

    const savedDocument = first.saves.at(-1)?.document ?? '';
    const minted = idOf(savedDocument);
    expect(minted).toBeDefined(); // an opened panel has an identity, with no linking involved yet
    view.unmount();

    // Phase 2: a fresh shell restoring that document must ADOPT the id, not mint a new one. A
    // re-mint here is invisible until something follows the panel — at which point the link points
    // at an identity that no longer exists, and the panel it named is sitting right there.
    const second = makeConnection(savedDocument);
    render(<AppShell model={parseAppModel(METADATA)} connection={second.client} />);
    await waitFor(
      () => {
        expect(second.subscribeSpecs.map((s) => s.tableRef)).toContain('prices');
      },
      { timeout: 3000 }
    );
    // Restoring ADOPTS the id, so nothing is minted and there is nothing to flush — which is the
    // point. Make an unrelated change to force a save, and read the id back out of it.
    await openViaCatalog('Notifications');
    await waitFor(
      () => {
        expect(second.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );
    const after = second.saves.at(-1)?.document ?? '';
    expect(idOf(after)).toBe(minted);
    // And the builtin notifications panel we just opened got none: it has no `linking` metadata to
    // emit or consume with, so an identity would be framework state it can never use.
    const framework = (
      JSON.parse(after) as {
        windows: { panelFramework: Record<string, { instanceId?: string }> }[];
      }
    ).windows[0]?.panelFramework;
    expect(framework?.['panel.sc-notifications']).toBeUndefined();
  });

  it('mints an identity for a panel restored from a document that has NO framework entry (ADR-0031)', async () => {
    // Every workspace saved before ADR-0031 is this shape: a panel with no channel and no settings
    // contributed no framework entry at all, which is most panels. Minting off the ENTRIES would
    // mint nothing here and leave the restored panel identity-less — and restore runs under a guard
    // that makes scheduleSave a no-op, so the mint also has to be flushed or it never reaches disk.
    const first = makeConnection();
    const view = render(<AppShell model={parseAppModel(METADATA)} connection={first.client} />);
    await waitFor(() => {
      expect(first.loadCount()).toBe(2);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(first.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );
    const parsed = JSON.parse(first.saves.at(-1)?.document ?? '') as {
      windows: { panelFramework: Record<string, unknown> }[];
    };
    const legacy = parsed.windows[0];
    expect(legacy).toBeDefined();
    if (legacy) {
      legacy.panelFramework = {}; // as a pre-ADR-0031 document would have it
    }
    view.unmount();

    const second = makeConnection(JSON.stringify(parsed));
    render(<AppShell model={parseAppModel(METADATA)} connection={second.client} />);
    await waitFor(
      () => {
        expect(second.subscribeSpecs.map((s) => s.tableRef)).toContain('prices');
      },
      { timeout: 3000 }
    );
    // The mint has to reach the DOCUMENT, not just memory: a restore mints before the load settles
    // and before this window holds the saver role, so nothing else it does would carry the ids. Left
    // in memory they would be re-minted on every load — a link surviving one reload and breaking on
    // the next, which is harder to diagnose than one that never worked.
    await waitFor(
      () => {
        const saved = second.saves.at(-1)?.document ?? '{"windows":[]}';
        const id = (
          JSON.parse(saved) as {
            windows: { panelFramework: Record<string, { instanceId?: string }> }[];
          }
        ).windows[0]?.panelFramework['panel.prices']?.instanceId;
        expect(id).toBeDefined();
      },
      { timeout: 3000 }
    );
  });

  it('restores a panel LINK: re-joins the source channel and round-trips panelFramework (ADR-0031)', async () => {
    // Phase 1: open a panel and capture its autosaved workspace (carries the real dock tree).
    const first = makeConnection();
    const view = render(<AppShell model={parseAppModel(METADATA)} connection={first.client} />);
    await waitFor(() => {
      expect(first.loadCount()).toBe(2); // boot restore + saver-accession re-load (v2)
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(first.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );
    // Inject an edge into the saved doc's framework map (the controls are covered separately; this
    // exercises the shell's restore → re-join glue). The source instance need not correspond to any
    // open panel: an edge whose source is not here is INERT rather than an error, and the sink must
    // still take up its membership so the link works the moment that source appears.
    const doc = JSON.parse(first.saves.at(-1)?.document ?? '{}') as {
      windows: {
        panelFramework?: Record<string, { instanceId?: string; linkSources?: string[] }>;
      }[];
    };
    // v2: framework state lives inside the window's own fragment (per-window scoping, #34).
    const mainEntry = doc.windows[0];
    const restoredInstance = mainEntry?.panelFramework?.['panel.prices']?.instanceId;
    if (mainEntry) {
      mainEntry.panelFramework = {
        'panel.prices': { instanceId: restoredInstance, linkSources: ['i-elsewhere'] },
      };
    }
    view.unmount();

    // Phase 2: a fresh shell restores → re-joins the SOURCE's channel, and keeps its own identity.
    const second = makeConnection(JSON.stringify(doc));
    render(<AppShell model={parseAppModel(METADATA)} connection={second.client} />);
    await waitFor(
      () => {
        expect(second.linkJoins).toContainEqual(['panel.prices', 'panel:i-elsewhere']);
      },
      { timeout: 3000 }
    );
  });

  it("restores a panel's persisted sort before subscribing (restore-before-subscribe)", async () => {
    // Phase 1: open the view and capture the autosaved envelope (it carries the dock tree).
    const first = makeConnection();
    const view = render(<AppShell model={parseAppModel(METADATA)} connection={first.client} />);
    await waitFor(() => {
      expect(first.loadCount()).toBe(2); // boot restore + saver-accession re-load (v2)
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(() => {
      expect(first.saves.length).toBeGreaterThan(0);
    });
    view.unmount();

    // Inject a persisted sort for the panel into the saved envelope (the user re-sorted by price desc;
    // the view's default sort is symbol asc).
    const envelope = JSON.parse(first.saves.at(-1)?.document ?? '{}') as {
      windows: { viewState?: Record<string, unknown> }[];
    };
    // v2: view state lives inside the window's own fragment (per-window scoping, #34).
    const mainWindowEntry = envelope.windows[0];
    if (mainWindowEntry) {
      mainWindowEntry.viewState = {
        'panel.prices/view0': { sort: [{ column: 'price', dir: 'desc' }] },
      };
    }

    // Phase 2: a fresh shell restores → the first SUBSCRIBE carries the persisted sort, not the default.
    const second = makeConnection(JSON.stringify(envelope));
    render(<AppShell model={parseAppModel(METADATA)} connection={second.client} />);
    await waitFor(
      () => {
        expect(second.subscribeSpecs.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );
    expect(second.subscribeSpecs[0]?.sort).toEqual([{ column: 'price', dir: 'desc' }]);
  });

  it('wires server-pushed notifications through to the toast presenter', async () => {
    // Toasts are focused-window only; jsdom reports the document unfocused, so assert the focused path.
    const hasFocus = vi.spyOn(document, 'hasFocus').mockReturnValue(true);
    const conn = makeConnection();
    const shown: ToastView[] = [];
    const notifier: ToastNotifier = {
      show: (view) => shown.push(view),
      showOverflow: () => undefined,
      dismissOverflow: () => undefined,
    };
    render(
      <AppShell
        model={parseAppModel(METADATA)}
        connection={conn.client}
        notificationBackends={{ notifier, player: { play: () => undefined } }}
      />
    );
    conn.emitNotification({
      kind: 'notification',
      id: 'srv-1',
      severity: 'warning',
      title: 'Risk limit breached',
      body: 'Position over limit',
      eventClass: 'notification.risk',
      actions: [],
      ts: 0,
    });
    await waitFor(() => {
      expect(shown.map((v) => v.title)).toContain('Risk limit breached');
    });
    hasFocus.mockRestore();
  });

  it('opens the builtin notification panel from the catalog', async () => {
    const conn = makeConnection();
    const notifier: ToastNotifier = {
      show: () => undefined,
      showOverflow: () => undefined,
      dismissOverflow: () => undefined,
    };
    render(
      <AppShell
        model={parseAppModel(METADATA)}
        connection={conn.client}
        notificationBackends={{ notifier, player: { play: () => undefined } }}
      />
    );
    // The synthetic notifications entry moved with the list into the catalog DIALOG (ADR-0022).
    fireEvent.click(screen.getByRole('button', { name: 'Add Panel' }));
    await screen.findByRole('list', { name: 'Panel catalog' });
    const open = document.querySelector<HTMLElement>('[data-panel="panel.sc-notifications"]');
    expect(open).not.toBeNull();
    fireEvent.click(open as HTMLElement);
    await waitFor(() => {
      expect(screen.getByLabelText('Severity filter')).toBeInTheDocument();
    });
  });

  it('seeds the sound engine from the model sound declarations', async () => {
    const hasFocus = vi.spyOn(document, 'hasFocus').mockReturnValue(true);
    const conn = makeConnection();
    const played: string[] = [];
    const model = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        sounds: [{ event: 'notification.fill', default: 'fill.ogg' }],
      })
    );
    const notifier: ToastNotifier = {
      show: () => undefined,
      showOverflow: () => undefined,
      dismissOverflow: () => undefined,
    };
    render(
      <AppShell
        model={model}
        connection={conn.client}
        notificationBackends={{ notifier, player: { play: (ref) => played.push(ref) } }}
      />
    );
    conn.emitNotification({
      kind: 'notification',
      id: 's1',
      severity: 'info',
      title: 'Filled',
      body: '',
      eventClass: 'notification.fill',
      actions: [],
      ts: 0,
    });
    await waitFor(() => {
      expect(played).toEqual(['fill.ogg']);
    });
    hasFocus.mockRestore();
  });

  it('records a panel.open audit action on a user-initiated open', async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await openViaCatalog('Prices');
    await waitFor(() => {
      expect(conn.subscribeSpecs.length).toBeGreaterThan(0);
    });
    expect(conn.recordedActions).toContainEqual({
      action: 'panel.open',
      panelId: 'panel.prices',
      detail: undefined,
    });
  });

  it('does NOT record panel.open for the first-run default-panel opens (non-interactive)', async () => {
    const conn = makeConnection(); // no saved workspace → defaultPanels open via openWith, not openView
    render(<AppShell model={firstRun(METADATA, ['panel.prices'])} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.subscribeSpecs.map((s) => s.tableRef)).toContain('prices');
    });
    expect(conn.recordedActions.some((a) => a.action === 'panel.open')).toBe(false);
  });

  it('records a workspace.save action when a layout change autosaves', async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBe(2); // boot restore + saver-accession re-load (v2)
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(conn.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );
    await waitFor(() => {
      const save = conn.recordedActions.find((a) => a.action === 'workspace.save');
      // The persisted document id is app-scoped (demo-system-app.md): `${appId}:default`.
      expect(save?.detail).toMatchObject({ id: 'dev-harness:default' });
    });
  });

  it('records a workspace.load action when a saved workspace is restored', async () => {
    // Phase 1: capture a real saved envelope.
    const first = makeConnection();
    const view = render(<AppShell model={parseAppModel(METADATA)} connection={first.client} />);
    await waitFor(() => {
      expect(first.loadCount()).toBe(2); // boot restore + saver-accession re-load (v2)
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(() => {
      expect(first.saves.length).toBeGreaterThan(0);
    });
    view.unmount();

    // Phase 2: a fresh shell restores that document → records workspace.load.
    const second = makeConnection(first.saves.at(-1)?.document ?? '');
    render(<AppShell model={parseAppModel(METADATA)} connection={second.client} />);
    await waitFor(() => {
      expect(second.recordedActions.some((a) => a.action === 'workspace.load')).toBe(true);
    });
  });

  it('records a theme.select action when the user switches the color theme', async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await themeReady(); // the switcher is disabled until settings load (#89 race guard)
    // The audit lands AFTER the (debounced, ~500 ms) persistence resolves — a rejected save
    // must leave no "changed" event (ADR-0023 audit-on-success, the dialog-row rule).
    await pickThemeOption('Color theme', 'dark');
    await waitFor(
      () => {
        expect(conn.recordedActions).toContainEqual({
          action: 'theme.select',
          panelId: undefined,
          detail: { axis: 'color', value: 'theme.dark' },
        });
      },
      { timeout: 3000 }
    );
  });

  it('opens the theme editor from the Themes button', async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    fireEvent.click(screen.getByRole('button', { name: 'Themes' }));
    // The editor (rendered in the modal portal) shows its New theme action.
    expect(await screen.findByText('New theme')).toBeInTheDocument();
  });

  it('records theme.* audit actions when a theme is created + saved in the editor', async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    fireEvent.click(screen.getByRole('button', { name: 'Themes' }));
    fireEvent.click(await screen.findByText('New theme'));
    fireEvent.click(screen.getByText('Save'));

    await waitFor(() => {
      expect(conn.recordedActions.some((a) => a.action === 'theme.save')).toBe(true);
    });
    expect(conn.recordedActions.some((a) => a.action === 'theme.create')).toBe(true);
  });
});

describe('AppShell — intent resolver (#69)', () => {
  const lastIntentRaise = (conn: ReturnType<typeof makeConnection>) =>
    conn.recordedActions.filter((a) => a.action === 'intent.raise').at(-1)?.detail;

  const clickAction = (container: HTMLElement, name: string): void => {
    fireEvent.click(container.querySelector(`[data-action="${name}"]`) as HTMLElement);
  };

  it('resolves a single-handler intent: opens the handler panel and audits it resolved', async () => {
    const conn = makeConnection();
    const { container } = render(
      <AppShell model={parseAppModel(METADATA_INTENT)} connection={conn.client} />
    );
    clickAction(container, 'raise-news');
    await waitFor(() => {
      expect(lastIntentRaise(conn)).toMatchObject({
        intent: 'ViewNews',
        outcome: 'resolved',
        selectedPanelId: 'panel.news',
        candidateCount: 1,
      });
    });
    // The single handler opened directly — no picker, and the panel open is itself audited.
    expect(
      conn.recordedActions.some((a) => a.action === 'panel.open' && a.panelId === 'panel.news')
    ).toBe(true);
  });

  it('disambiguates a multi-handler intent through the picker, then opens the chosen panel', async () => {
    const conn = makeConnection();
    const { container } = render(
      <AppShell model={parseAppModel(METADATA_INTENT)} connection={conn.client} />
    );
    clickAction(container, 'raise-chart');
    // Two handlers ⇒ the picker (portaled to <body>) lists both; the raise is not yet audited as resolved.
    await waitFor(() => {
      expect(document.querySelector('[data-intent-handler="panel.chart-b"]')).not.toBeNull();
    });
    fireEvent.click(document.querySelector('[data-intent-handler="panel.chart-b"]') as HTMLElement);
    await waitFor(() => {
      expect(lastIntentRaise(conn)).toMatchObject({
        intent: 'ViewChart',
        outcome: 'disambiguated',
        selectedPanelId: 'panel.chart-b',
        candidateCount: 2,
      });
    });
    expect(
      conn.recordedActions.some((a) => a.action === 'panel.open' && a.panelId === 'panel.chart-b')
    ).toBe(true);
  });

  it('warns and audits no-handler for an unhandled intent, opening nothing', async () => {
    const conn = makeConnection();
    const { container } = render(
      <AppShell model={parseAppModel(METADATA_INTENT)} connection={conn.client} />
    );
    clickAction(container, 'raise-nope');
    await waitFor(() => {
      expect(lastIntentRaise(conn)).toMatchObject({
        intent: 'Nope',
        outcome: 'no-handler',
        candidateCount: 0,
      });
    });
    expect(conn.recordedActions.some((a) => a.action === 'panel.open')).toBe(false);
  });

  it('closes an open disambiguation picker on a live metadata refresh (#69, Codex)', async () => {
    const conn = makeConnection();
    const { container } = render(
      <AppShell model={parseAppModel(METADATA_INTENT)} connection={conn.client} />
    );
    clickAction(container, 'raise-chart');
    await waitFor(() => {
      expect(document.querySelector('[data-intent-handler="panel.chart-b"]')).not.toBeNull();
    });
    // A metadata update whose panels no longer handle ViewChart adopts live → the now-stale picker must
    // close, so a pick can't open a panel the new metadata no longer maps to this intent (V2 has no intents).
    conn.setDefinition(METADATA_V2);
    conn.emitMetadataUpdate();
    await waitFor(() => {
      expect(document.querySelector('[data-intent-handler]')).toBeNull();
    });
    // The interrupted raise is audited exactly once, as force-closed — never a silent unresolved raise.
    expect(lastIntentRaise(conn)).toMatchObject({
      intent: 'ViewChart',
      outcome: 'metadata-refresh',
      candidateCount: 2,
    });
  });
});

// The OQ5 restore flow (layout-manager.md §Multi-window v2, #34 slice 2): the main window offers
// saved secondary windows in a non-modal prompt; dismiss tombstones + prunes; a #swpRestoreKey
// boot restores that window's OWN fragment from the shared document.
describe('AppShell — multi-window restore (OQ5)', () => {
  /** Capture a real serialized layout by opening a panel and reading the autosaved v2 doc. */
  async function captureMainDocument(): Promise<{
    windows: {
      key: string;
      layout: unknown;
      viewState: Record<string, unknown>;
      panelFramework: Record<string, unknown>;
    }[];
  }> {
    const first = makeConnection();
    const view = render(<AppShell model={parseAppModel(METADATA)} connection={first.client} />);
    await waitFor(() => {
      expect(first.loadCount()).toBe(2);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(first.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );
    const doc = JSON.parse(first.saves.at(-1)?.document ?? '{}') as {
      windows: {
        key: string;
        layout: unknown;
        viewState: Record<string, unknown>;
        panelFramework: Record<string, unknown>;
      }[];
    };
    view.unmount();
    return doc;
  }

  /** The window keys in the most recently saved document. */
  const savedKeysOf = (conn: ReturnType<typeof makeConnection>): string[] =>
    (
      JSON.parse(conn.saves.at(-1)?.document ?? '{"windows":[]}') as {
        windows: { key: string }[];
      }
    ).windows.map((w) => w.key);

  it('does NOT offer — or retain — a saved secondary that holds nothing (#171)', async () => {
    // Now that a scratch window publishes its fragment on boot, a second window that is opened,
    // left empty and closed leaves a legitimate zero-panel entry. Offering "Reopen — 0 panels" is
    // an invitation to restore nothing, and merely HIDING it would be worse than showing it: the
    // only route to `dismissWindow` is the prompt, so the document would accumulate one entry per
    // empty-window session with no way for the user to remove any of them. So it must be pruned as
    // well as hidden — both halves are asserted here.
    const doc = await captureMainDocument();
    doc.windows.push({ key: 'w-empty', layout: {}, viewState: {}, panelFramework: {} });

    const second = makeConnection(JSON.stringify(doc));
    render(<AppShell model={parseAppModel(METADATA)} connection={second.client} />);
    await waitFor(() => {
      expect(second.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices'); // a real change, so the saver writes
    await waitFor(
      () => {
        expect(second.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );

    expect(screen.queryByTestId('restore-window-w-empty')).toBeNull();
    expect(savedKeysOf(second)).not.toContain('w-empty');
  });

  it('RETAINS a saved secondary that holds no panels but still carries link state', async () => {
    // The prune is "holds nothing at all", not "has no panels". A closed window's entry can carry
    // `panelFramework` — instance ids and the edges pointing at them — with an empty layout, and
    // that is precisely what the cut/replay protocol reads while the window is away. An earlier
    // version of this pruned on panel count and deleted it.
    const doc = await captureMainDocument();
    doc.windows.push({
      key: 'w-closed',
      layout: {},
      viewState: {},
      panelFramework: { 'panel.prices': { instanceId: 'i-keep' } },
    });

    const second = makeConnection(JSON.stringify(doc));
    render(<AppShell model={parseAppModel(METADATA)} connection={second.client} />);
    await waitFor(() => {
      expect(second.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(second.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );

    expect(savedKeysOf(second)).toContain('w-closed');
  });

  it('offers saved secondary windows in the prompt; dismiss tombstones and prunes on save', async () => {
    const doc = await captureMainDocument();
    const mainEntry = doc.windows[0];
    expect(mainEntry).toBeDefined();
    doc.windows.push({
      key: 'w-abc',
      layout: mainEntry?.layout,
      viewState: {},
      panelFramework: {},
    });

    const second = makeConnection(JSON.stringify(doc));
    render(<AppShell model={parseAppModel(METADATA)} connection={second.client} />);
    await waitFor(
      () => {
        expect(screen.getByTestId('restore-prompt')).toBeTruthy();
      },
      { timeout: 3000 }
    );
    expect(screen.getByTestId('restore-window-w-abc').textContent).toContain('1 panel');
    // The main also asked live windows to publish (a surviving secondary may hold the saver —
    // its fragment reply clears its prompt entry; Codex !285).
    const broadcasts = (second.client.broadcastToWindows as ReturnType<typeof vi.fn>).mock.calls;
    expect(broadcasts).toContainEqual([expect.objectContaining({ swpRegistry: 'announce' })]);

    const savesBefore = second.saves.length;
    fireEvent.click(screen.getByTestId('dismiss-window-w-abc'));
    expect(screen.queryByTestId('restore-prompt')).toBeNull(); // last entry dismissed
    await waitFor(
      () => {
        expect(second.saves.length).toBeGreaterThan(savesBefore); // the prune save
      },
      { timeout: 3000 }
    );
    const pruned = JSON.parse(second.saves.at(-1)?.document ?? '{}') as {
      windows: { key: string }[];
    };
    expect(pruned.windows.map((w) => w.key)).toEqual(['w-main']); // tombstone pruned w-abc
  });

  it('a #swpRestoreKey boot restores THAT window fragment (no prompt, no defaults)', async () => {
    const doc = await captureMainDocument();
    const mainEntry = doc.windows[0];
    expect(mainEntry).toBeDefined();
    // The secondary reuses the captured layout but carries its OWN view state (a distinct sort).
    doc.windows.push({
      key: 'w-abc',
      layout: mainEntry?.layout,
      viewState: { 'panel.prices/view0': { sort: [{ column: 'price', dir: 'desc' }] } },
      panelFramework: {},
    });

    window.location.hash = '#swpRestoreKey=w-abc';
    try {
      const second = makeConnection(JSON.stringify(doc));
      render(<AppShell model={firstRun(METADATA, ['panel.prices'])} connection={second.client} />);
      await waitFor(
        () => {
          expect(second.subscribeSpecs.length).toBeGreaterThan(0);
        },
        { timeout: 3000 }
      );
      // The restored fragment's sort — NOT the default (symbol asc) and NOT w-main's state.
      expect(second.subscribeSpecs[0]?.sort).toEqual([{ column: 'price', dir: 'desc' }]);
      // Secondaries never prompt (and defaults were skipped: exactly the fragment's panel).
      expect(screen.queryByTestId('restore-prompt')).toBeNull();
    } finally {
      window.location.hash = '';
    }
  });
});

describe("AppShell — the saver's link bookkeeping (ADR-0031)", () => {
  /**
   * A v2 document with one retained (saved-but-not-live) window holding an edge.
   *
   * Both endpoints live in the RETAINED window, so the edge can never be pruned: its source is in
   * the document, which is the union pruning measures against. That isolates what these tests are
   * about — the cut — from the prune, which has its own test above.
   */
  function docWithRetainedEdge(): string {
    return JSON.stringify({
      version: 2,
      windows: [
        { key: MAIN_WINDOW_KEY, layout: {}, viewState: {}, panelFramework: {} },
        {
          key: 'w-closed',
          layout: {},
          viewState: {},
          panelFramework: {
            'panel.prices': { instanceId: 'i-source' },
            'panel.top-movers': { instanceId: 'i-sink', linkSources: ['i-source'] },
          },
        },
      ],
    });
  }

  const savedWindows = (
    conn: ReturnType<typeof makeConnection>
  ): {
    key: string;
    panelFramework: Record<string, { instanceId?: string; linkSources?: string[] }>;
  }[] =>
    (
      JSON.parse(conn.saves.at(-1)?.document ?? '{"windows":[]}') as {
        windows: {
          key: string;
          panelFramework: Record<string, { instanceId?: string; linkSources?: string[] }>;
        }[];
      }
    ).windows;

  it('does NOT prune an edge on the first merge that cannot see its source', async () => {
    // The gate that had to exist: the first merge after a boot runs before this window's own panels
    // are restored, so every edge pointing at them looks orphaned for exactly one merge. Without two
    // consecutive merges, reopening a saved window came back with its links gone — measured, not
    // theorised.
    const conn = makeConnection(
      JSON.stringify({
        version: 2,
        windows: [
          { key: MAIN_WINDOW_KEY, layout: {}, viewState: {}, panelFramework: {} },
          {
            key: 'w-closed',
            layout: {},
            viewState: {},
            // A genuinely dangling edge: nothing in the document holds `i-nowhere`.
            panelFramework: {
              'panel.top-movers': { instanceId: 'i-sink', linkSources: ['i-nowhere'] },
            },
          },
        ],
      })
    );
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices'); // a change, so a merge runs

    await waitFor(
      () => {
        expect(conn.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );
    const retained = savedWindows(conn).find((w) => w.key === 'w-closed');
    expect(retained?.panelFramework['panel.top-movers']?.linkSources).toEqual(['i-nowhere']);
  });

  it('prunes an edge once its source has been missing for TWO merges', async () => {
    // The ACCEPT direction of the prune. Its sibling above proves the gate holds on the first merge;
    // without this one the whole prune loop is deletable with a green suite, and a dead edge would
    // accumulate in every document forever.
    const conn = makeConnection(
      JSON.stringify({
        version: 2,
        windows: [
          { key: MAIN_WINDOW_KEY, layout: {}, viewState: {}, panelFramework: {} },
          {
            key: 'w-closed',
            layout: {},
            viewState: {},
            panelFramework: {
              'panel.top-movers': { instanceId: 'i-sink', linkSources: ['i-nowhere'] },
            },
          },
        ],
      })
    );
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();

    await openViaCatalog('Prices'); // merge 1: seen missing, not yet pruned
    await waitFor(
      () => {
        expect(conn.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );
    await openViaCatalog('Notifications'); // merge 2: missing again ⇒ pruned

    await waitFor(
      () => {
        const retained = savedWindows(conn).find((w) => w.key === 'w-closed');
        expect(retained?.panelFramework['panel.top-movers']?.linkSources).toBeUndefined();
        // The SURVIVOR too, so the assertion cannot pass vacuously: `linkSources` reads undefined
        // both when the edge is pruned and when the window or its entry has vanished from the save.
        expect(retained?.panelFramework['panel.top-movers']?.instanceId).toBe('i-sink');
      },
      { timeout: 3000 }
    );
  });

  it('replays an unlink over a window that is not running', async () => {
    // The half of the cut protocol with nobody to receive it. A live peer applies a cut as a
    // message; an edge held by a saved-but-not-live window has no listener, and that window restores
    // the edge the moment it reopens — so the saver has to rewrite the retained fragment.
    const conn = makeConnection(docWithRetainedEdge());
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(conn.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );

    // Another window cuts the source instance.
    conn.emitWindowMessage('w-other', {
      swpLink: 'cut',
      scope: 'dev-harness:default',
      cut: { instanceId: 'i-source', by: 'w-other', at: Date.now() },
    });

    await waitFor(
      () => {
        const retained = savedWindows(conn).find((w) => w.key === 'w-closed');
        expect(retained?.panelFramework['panel.top-movers']?.linkSources).toBeUndefined();
      },
      { timeout: 3000 }
    );
  });

  it('a RE-LINK broadcast discharges the cut, so the retained edge survives', async () => {
    // The discharge is cluster state: a window-local delete left the predicate alive in the saver,
    // which then deleted the edge the user had just re-drawn. Both halves of the broadcast — the
    // send and the receive — were deletable with a green suite until this test existed, in the one
    // subsystem where every round of review has found a defect.
    const conn = makeConnection(docWithRetainedEdge());
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(conn.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );

    const at = Date.now();
    conn.emitWindowMessage('w-other', {
      swpLink: 'cut',
      scope: 'dev-harness:default',
      cut: { instanceId: 'i-source', by: 'w-other', at },
    });
    // A third window re-links to the same source: the predicate has been answered.
    conn.emitWindowMessage('w-third', {
      swpLink: 'relink',
      scope: 'dev-harness:default',
      instanceId: 'i-source',
      at: at + 1,
    });
    await openViaCatalog('Notifications'); // force a merge

    await waitFor(
      () => {
        expect(conn.saves.length).toBeGreaterThan(1);
      },
      { timeout: 3000 }
    );
    const retained = savedWindows(conn).find((w) => w.key === 'w-closed');
    // The edge SURVIVES — and non-vacuously: the entry is still there to hold it.
    expect(retained?.panelFramework['panel.top-movers']?.linkSources).toEqual(['i-source']);
    expect(retained?.panelFramework['panel.top-movers']?.instanceId).toBe('i-sink');
    // …and nothing was recorded as unlinked, because nothing was.
    expect(conn.recordedActions.filter((a) => a.action === 'panel.unlink')).toHaveLength(0);
  });

  it('a STALE discharge does not answer a newer cut', async () => {
    // An unstamped relink cannot be told from one issued BEFORE the cut, so a discharge already in
    // flight would silently spare an instance the user has just cut.
    const conn = makeConnection(docWithRetainedEdge());
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(conn.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );

    const at = Date.now();
    conn.emitWindowMessage('w-other', {
      swpLink: 'cut',
      scope: 'dev-harness:default',
      cut: { instanceId: 'i-source', by: 'w-other', at },
    });
    conn.emitWindowMessage('w-third', {
      swpLink: 'relink',
      scope: 'dev-harness:default',
      instanceId: 'i-source',
      at: at - 5_000, // predates the cut: it answers an older one
    });
    await openViaCatalog('Notifications');

    await waitFor(
      () => {
        const retained = savedWindows(conn).find((w) => w.key === 'w-closed');
        expect(retained?.panelFramework['panel.top-movers']?.linkSources).toBeUndefined();
      },
      { timeout: 3000 }
    );
  });

  it('audits a replayed cut only once the write LANDS', async () => {
    // The audits ride the save that carries them. Draining them on whichever save resolved next
    // attributed them to a PRE-cut document — and if the follow-up never landed, permanently.
    const conn = makeConnection(docWithRetainedEdge());
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(conn.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );

    conn.emitWindowMessage('w-other', {
      swpLink: 'cut',
      scope: 'dev-harness:default',
      cut: { instanceId: 'i-source', by: 'w-other', at: Date.now() },
    });

    await waitFor(
      () => {
        const unlinks = conn.recordedActions.filter((a) => a.action === 'panel.unlink');
        expect(unlinks).toHaveLength(1);
        expect(unlinks[0]?.detail).toMatchObject({ source: 'i-source', window: 'w-closed' });
      },
      { timeout: 3000 }
    );
    // Attributed to the window that ASKED, not the one that applied it: the initiator cannot
    // enumerate edges held by windows it cannot see, so the trail has to carry them.
    const unlink = conn.recordedActions.find((a) => a.action === 'panel.unlink');
    expect((unlink?.detail as { by?: string } | undefined)?.by).toBe('w-other');
  });

  it('ignores a cut from another app on the shared bus', async () => {
    const conn = makeConnection(docWithRetainedEdge());
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(conn.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );

    conn.emitWindowMessage('w-other', {
      swpLink: 'cut',
      scope: 'someone-else:default', // a different app/workspace sharing the origin
      cut: { instanceId: 'i-source', by: 'w-other', at: Date.now() },
    });
    await openViaCatalog('Notifications'); // force another merge

    await waitFor(
      () => {
        expect(conn.saves.length).toBeGreaterThan(1);
      },
      { timeout: 3000 }
    );
    const retained = savedWindows(conn).find((w) => w.key === 'w-closed');
    expect(retained?.panelFramework['panel.top-movers']?.linkSources).toEqual(['i-source']);
  });
});

describe('AppShell — a move this window cannot take (ADR-0031)', () => {
  it('COALESCES onto its own copy and still acks — refusing here would leave the panel in both windows', async () => {
    // A drag onto a window that already shows the panel is a deliberate merge: the target keeps its
    // own copy, the source's closes, one panel survives (pinned end-to-end by drag-failure-paths).
    // The moved copy is discarded and its identity ends with it — the same loss as closing a panel,
    // and consistent with "a link lives as long as both its endpoints do". This test exists because
    // the ADR-0031 review argued for refusing here, which reads well from the code alone and would
    // have broken the behaviour: the panel would stay in the source and the drag would do nothing.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices'); // this window now hosts panel.prices

    conn.emitWindowMessage('w-source', {
      swpMove: 'panelOpen',
      adoptId: 'a-collide',
      capture: {
        panelId: 'panel.prices',
        viewState: {},
        instanceId: 'i-from-elsewhere',
      },
    });

    await waitFor(() => {
      const sent = (conn.client.sendToWindow as ReturnType<typeof vi.fn>).mock.calls.map(
        (c) => c[1] as { swpMove?: string; adoptId?: string }
      );
      expect(sent.some((p) => p.swpMove === 'panelAdopted' && p.adoptId === 'a-collide')).toBe(
        true
      );
    });
    const sent = (conn.client.sendToWindow as ReturnType<typeof vi.fn>).mock.calls.map(
      (c) => c[1] as { swpMove?: string }
    );
    expect(sent.some((p) => p.swpMove === 'panelRefused')).toBe(false);
    // And the incoming identity did NOT overwrite the live panel's own — the capture is discarded
    // whole, not merged field by field.
    expect(document.querySelectorAll('[data-sc-panel="panel.prices"]')).toHaveLength(1);
  });

  it('refuses instead of falling silent when it is mid-move itself', async () => {
    // This window cannot adopt while its own move is pending (its fragment publish is suppressed).
    // It used to return without a word, which the source cannot tell from a lost ack: it waits out
    // the full timeout and then re-mints the panel's identity, orphaning every panel following it.
    // Refusing says "I definitely did not take it", so the source reopens it unchanged, at once.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');

    // Put this window mid-move: pop the panel out into a (stubbed) new window and leave the move
    // pending — no adoptReady ever arrives.
    const openStub = vi.fn(() => ({ closed: false }) as unknown as Window);
    vi.stubGlobal('open', openStub);
    try {
      fireEvent.click(screen.getByTestId('popout-panel.prices'));
      await waitFor(() => {
        expect(openStub).toHaveBeenCalled();
      });

      conn.emitWindowMessage('w-other', {
        swpMove: 'panelOpen',
        adoptId: 'a-midmove',
        capture: { panelId: 'panel.top-movers', viewState: {} },
      });

      await waitFor(() => {
        const sent = (conn.client.sendToWindow as ReturnType<typeof vi.fn>).mock.calls.map(
          (c) => c[1] as { swpMove?: string; adoptId?: string }
        );
        expect(sent.some((p) => p.swpMove === 'panelRefused' && p.adoptId === 'a-midmove')).toBe(
          true
        );
      });
    } finally {
      vi.unstubAllGlobals();
    }
  });
});

describe('AppShell — a panel identity across a move (ADR-0031)', () => {
  /** Open Prices, let it autosave, and return the identity it was minted. */
  async function openPricesAndReadId(conn: ReturnType<typeof makeConnection>): Promise<string> {
    await waitFor(() => {
      expect(conn.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(conn.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );
    const id = idInSave(conn, 'panel.prices');
    expect(id).toBeDefined();
    return id as string;
  }

  function idInSave(conn: ReturnType<typeof makeConnection>, panelId: string): string | undefined {
    const saved = conn.saves.at(-1)?.document ?? '{"windows":[]}';
    return (
      JSON.parse(saved) as {
        windows: { panelFramework: Record<string, { instanceId?: string }> }[];
      }
    ).windows[0]?.panelFramework[panelId]?.instanceId;
  }

  it('a REFUSED move reopens the panel here with the identity it left with, and saves again', async () => {
    // The whole point of the refusal: the target said it definitely did not take the panel, so
    // nothing following this panel needs to be orphaned. The third assertion is the load-bearing
    // one — a refusal handler that forgets to delete the pending move leaves this window unable to
    // publish or save for the rest of its session, which looks like nothing at all going wrong.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    const before = await openPricesAndReadId(conn);

    const openStub = vi.fn(() => ({ closed: false }) as unknown as Window);
    vi.stubGlobal('open', openStub);
    try {
      fireEvent.click(screen.getByTestId('popout-panel.prices'));
      await waitFor(() => {
        expect(openStub).toHaveBeenCalled();
      });
      // A pop-out has not messaged anyone yet — the nonce travels in the new window's URL hash,
      // which is the only place it exists until that window boots and announces itself.
      const opened = (openStub.mock.calls as unknown[][])[0]?.[0];
      const url = typeof opened === 'string' ? opened : '';
      const adoptId = new URLSearchParams(url.slice(url.indexOf('#') + 1)).get('swpAdopt');
      expect(adoptId).toBeTruthy();

      const savesBeforeRefusal = conn.saves.length;
      conn.emitWindowMessage('w-target', { swpMove: 'panelRefused', adoptId });

      await waitFor(() => {
        expect(document.querySelectorAll('[data-sc-panel="panel.prices"]')).toHaveLength(1);
      });
      // BOTH assertions have to observe a save written AFTER the refusal, and for the same reason:
      // `conn.saves.at(-1)` still holds the pre-move document, so an assertion that merely reads the
      // id back is satisfied on its first tick and never sees what the refusal did. Pinned that way
      // the test passes even with the refusal path flipped to 're-mint', which is the one behaviour
      // that distinguishes a refusal from a timeout — i.e. it would pin nothing at all.
      //
      // The save also has to HAPPEN: a pending move gates publishFragment, saveWorkspace and
      // scheduleSave, so a handler that forgets to delete it wedges this window for the session, and
      // that failure is visible only as the absence of a write.
      await waitFor(
        () => {
          expect(conn.saves.length).toBeGreaterThan(savesBeforeRefusal);
          expect(idInSave(conn, 'panel.prices')).toBe(before);
        },
        { timeout: 3000 }
      );
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('a TIMED-OUT move reopens the panel with a DIFFERENT identity', async () => {
    // Silence is ambiguous: the target may have adopted the panel and merely lost its ack, so a
    // second live panel may be carrying that id right now. Two panels on one link channel is the
    // failure this identity exists to prevent, so the reopened copy takes a fresh one and its
    // followers are the price.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    const before = await openPricesAndReadId(conn);

    const openStub = vi.fn(() => ({ closed: false }) as unknown as Window);
    vi.stubGlobal('open', openStub);
    vi.useFakeTimers({ shouldAdvanceTime: true });
    try {
      fireEvent.click(screen.getByTestId('popout-panel.prices'));
      await waitFor(() => {
        expect(openStub).toHaveBeenCalled();
      });
      // No adoption ever arrives. Drive the 10s timeout with fake timers rather than sleeping
      // through it: #167 was one test spending 4.8s on two DOM queries, and adding a deliberate
      // ten-second wait days later would be the same debt with a better excuse.
      // `shouldAdvanceTime` keeps `waitFor`'s own polling alive while the move clock is under our
      // control.
      await act(async () => {
        vi.advanceTimersByTime(MOVE_TIMEOUT_MS + 100);
        await Promise.resolve();
      });
      await waitFor(() => {
        expect(document.querySelectorAll('[data-sc-panel="panel.prices"]')).toHaveLength(1);
      });
      await waitFor(
        () => {
          const now = idInSave(conn, 'panel.prices');
          expect(now).toBeDefined();
          expect(now).not.toBe(before);
        },
        { timeout: 5000 }
      );
    } finally {
      vi.useRealTimers();
      vi.unstubAllGlobals();
    }
  });

  it('an ADOPTED move carries the identity in the capture, so the panel stays who it was', async () => {
    // The single line the "a move does not change who the panel is" claim rests on. Without it the
    // target mints a new identity on arrival and every panel following this one is orphaned by a
    // drag — with nothing visibly wrong.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();

    conn.emitWindowMessage('w-source', {
      swpMove: 'panelOpen',
      adoptId: 'a-adopt',
      capture: { panelId: 'panel.prices', viewState: {}, instanceId: 'i-carried' },
    });

    await waitFor(() => {
      expect(document.querySelectorAll('[data-sc-panel="panel.prices"]')).toHaveLength(1);
    });
    await waitFor(
      () => {
        expect(idInSave(conn, 'panel.prices')).toBe('i-carried');
      },
      { timeout: 3000 }
    );
  });

  const KEPT = { view0: [{ type: 'fdc3.instrument', values: { 'id.ticker': 'SIM7' } }] };
  function keptInSave(conn: ReturnType<typeof makeConnection>, panelId: string): unknown {
    const saved = conn.saves.at(-1)?.document ?? '{"windows":[]}';
    return (
      JSON.parse(saved) as {
        windows: { panelFramework: Record<string, { linkKept?: unknown }> }[];
      }
    ).windows[0]?.panelFramework[panelId]?.linkKept;
  }

  it('an ADOPTED move carries the kept link values into the target (ADR-0050 D5)', async () => {
    // Mutation: drop linkKept in openFromCapture → the adopted panel's save holds none.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();

    conn.emitWindowMessage('w-source', {
      swpMove: 'panelOpen',
      adoptId: 'a-kept',
      capture: { panelId: 'panel.prices', viewState: {}, instanceId: 'i-kept', linkKept: KEPT },
    });

    await waitFor(
      () => {
        expect(keptInSave(conn, 'panel.prices')).toEqual(KEPT);
      },
      { timeout: 3000 }
    );
  });

  it('the SOURCE captures the kept link values: a refused move reopens the panel with them (ADR-0050 D5)', async () => {
    // A restored document carries linkKept (the restore loop names it); the pop-out captures it; the
    // refusal reopens from that capture after the closed panel's entry was reconciled away. Mutation:
    // drop linkKept from the capture builder → the reopened panel's save holds none.
    const first = makeConnection();
    const view = render(<AppShell model={parseAppModel(METADATA)} connection={first.client} />);
    await waitFor(() => {
      expect(first.loadCount()).toBeGreaterThan(0);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(
      () => {
        expect(first.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );
    const doc = JSON.parse(first.saves.at(-1)?.document ?? '') as {
      windows: { panelFramework: Record<string, Record<string, unknown>> }[];
    };
    const framework = doc.windows[0]?.panelFramework ?? {};
    framework['panel.prices'] = { ...framework['panel.prices'], linkKept: KEPT };
    view.unmount();

    const conn = makeConnection(JSON.stringify(doc));
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(document.querySelectorAll('[data-sc-panel="panel.prices"]')).toHaveLength(1);
    });
    await flushMicrotasks();

    const openStub = vi.fn(() => ({ closed: false }) as unknown as Window);
    vi.stubGlobal('open', openStub);
    try {
      fireEvent.click(screen.getByTestId('popout-panel.prices'));
      await waitFor(() => {
        expect(openStub).toHaveBeenCalled();
      });
      const opened = (openStub.mock.calls as unknown[][])[0]?.[0];
      const url = typeof opened === 'string' ? opened : '';
      const adoptId = new URLSearchParams(url.slice(url.indexOf('#') + 1)).get('swpAdopt');
      const savesBefore = conn.saves.length;
      conn.emitWindowMessage('w-target', { swpMove: 'panelRefused', adoptId });

      await waitFor(
        () => {
          expect(conn.saves.length).toBeGreaterThan(savesBefore);
          expect(keptInSave(conn, 'panel.prices')).toEqual(KEPT);
        },
        { timeout: 3000 }
      );
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('a refusal that arrives AFTER the panel is reopened here leaves the live panel alone', async () => {
    // The window between `panelOpen` and `panelRefused` is a worker round trip, and the user can
    // reopen the panel inside it. Restoring the capture over that live panel would overwrite the
    // identity it was just minted — dangling every edge naming it — along with its view state and
    // its panel-scope overrides. A capture never touches a panel this window already shows.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    const before = await openPricesAndReadId(conn);

    const openStub = vi.fn(() => ({ closed: false }) as unknown as Window);
    vi.stubGlobal('open', openStub);
    try {
      fireEvent.click(screen.getByTestId('popout-panel.prices'));
      await waitFor(() => {
        expect(openStub).toHaveBeenCalled();
      });
      const opened = (openStub.mock.calls as unknown[][])[0]?.[0];
      const url = typeof opened === 'string' ? opened : '';
      const adoptId = new URLSearchParams(url.slice(url.indexOf('#') + 1)).get('swpAdopt');

      // The user reopens it here before the target answers: a NEW panel, with a new identity.
      await openViaCatalog('Prices');
      await waitFor(() => {
        expect(document.querySelectorAll('[data-sc-panel="panel.prices"]')).toHaveLength(1);
      });

      const savesBefore = conn.saves.length;
      conn.emitWindowMessage('w-target', { swpMove: 'panelRefused', adoptId });

      await waitFor(
        () => {
          expect(conn.saves.length).toBeGreaterThan(savesBefore);
          const now = idInSave(conn, 'panel.prices');
          expect(now).toBeDefined();
          expect(now).not.toBe(before); // the reopened panel's own id, not the moved copy's
        },
        { timeout: 3000 }
      );
      expect(document.querySelectorAll('[data-sc-panel="panel.prices"]')).toHaveLength(1);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('refuses a capture whose identity collides with a DIFFERENT panel already here', async () => {
    // The panel-id collision seen from the other side: adopting would put two panels on one
    // `panel:<I>` channel, which is exactly what the identity exists to prevent.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA_V2)} connection={conn.client} />);
    const mine = await openPricesAndReadId(conn);

    conn.emitWindowMessage('w-source', {
      swpMove: 'panelOpen',
      adoptId: 'a-dup',
      capture: { panelId: 'panel.top-movers', viewState: {}, instanceId: mine },
    });

    await waitFor(() => {
      const sent = (conn.client.sendToWindow as ReturnType<typeof vi.fn>).mock.calls.map(
        (c) => c[1] as { swpMove?: string; adoptId?: string }
      );
      expect(sent.some((p) => p.swpMove === 'panelRefused' && p.adoptId === 'a-dup')).toBe(true);
    });
    expect(document.querySelectorAll('[data-sc-panel="panel.top-movers"]')).toHaveLength(0);
  });
});

describe('AppShell — cross-window drag source (#102/#104)', () => {
  // The pending-drop-cleared-on-close interleaving lives inside the 250ms drop fallback by
  // DESIGN, so it cannot be pinned reliably at e2e altitude (either side of the race can win
  // under load). Here it is deterministic: emitWindowMessage delivers the drop synchronously,
  // and the panel close runs in the same synchronous turn — the fallback timer cannot fire in
  // between on a single thread.
  it('clears a recorded pending drop when the dragged panel closes — the deferred drop never executes', async () => {
    // jsdom has no DragEvent; the shell gates cross-window drag on `instanceof DragEvent`.
    vi.stubGlobal('DragEvent', class extends Event {});
    try {
      const conn = makeConnection();
      render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
      await openViaCatalog('Prices');
      const tab = await waitFor(() => {
        const el = document.querySelector<HTMLElement>('.dv-tab');
        expect(el).not.toBeNull();
        return el as HTMLElement;
      });

      // A native tab drag begins: the shell broadcasts start — its dragId correlates the drag.
      fireEvent(tab, new DragEvent('dragstart', { bubbles: true, cancelable: true }));
      const broadcastCalls = (): unknown[][] =>
        (conn.client.broadcastToWindows as ReturnType<typeof vi.fn>).mock.calls;
      const start = broadcastCalls()
        .map((c) => c[0] as { swpDrag?: string; dragId?: string })
        .find((p) => p.swpDrag === 'start');
      expect(start?.dragId).toBeDefined();

      // The drop arrives BEFORE dragend → the source records it as the pending deferred drop…
      conn.emitWindowMessage('w-target', {
        swpDrag: 'drop',
        scope: 'dev-harness:default',
        dragId: start?.dragId,
        panelId: 'panel.prices',
      });
      // …and the panel closes in the SAME synchronous turn (Dockview's tab close control):
      // the close-cancel must clear the recorded drop and broadcast the end.
      // hideClose really reached the real DockviewDefaultTab: its own close control is gone
      // (otherwise the tab would have TWO close paths — the #118 review's unpinned regression).
      expect(tab.querySelectorAll('.dv-default-tab-action')).toHaveLength(0);
      fireEvent.click(tab.querySelector('.sc-tab-close') as HTMLElement);
      await waitFor(() => {
        const ended = broadcastCalls()
          .map((c) => c[0] as { swpDrag?: string; dragId?: string })
          .some((p) => p.swpDrag === 'end' && p.dragId === start?.dragId);
        expect(ended).toBe(true);
      });

      // Past the fallback tick AND through a late dragend: the deferred drop must never run —
      // no panelOpen adoption is ever sent, and the closed panel stays closed.
      await new Promise((resolve) => setTimeout(resolve, DROP_FALLBACK_MS + 150));
      fireEvent(window, new DragEvent('dragend', { bubbles: true }));
      const sends = (conn.client.sendToWindow as ReturnType<typeof vi.fn>).mock.calls;
      expect(sends.filter((c) => (c[1] as { swpMove?: string }).swpMove === 'panelOpen')).toEqual(
        []
      );
      expect(document.querySelector('.dv-tab')).toBeNull();
    } finally {
      vi.unstubAllGlobals();
    }
  });
});

describe('AppShell — a window that boots as a SCRATCH secondary joins the registry (#171)', () => {
  /**
   * Reaching this branch at all needs a denying lock manager. jsdom has no `navigator.locks`, so
   * `claimWindowIdentity` takes its always-grant path and EVERY other shell test in this file goes
   * down the main-window-granted branch — which is exactly why the scratch branch went unwalked
   * long enough to ship invisible to its peers.
   *
   * `localStorage` does exist in jsdom, so the epoch minted here is ≥ 1 and publishing is genuinely
   * enabled. That matters: the whole defect was a publish that ran while the epoch was still 0 and
   * silently did nothing, so a stub that left it at 0 would assert the bug rather than the fix.
   */
  beforeEach(() => {
    Object.defineProperty(navigator, 'locks', {
      configurable: true,
      value: {
        request: (name: string, _options: unknown, callback: (lock: unknown) => unknown) => {
          // The two lock kinds are refused DIFFERENTLY, because the code reads them differently
          // and a stub that gets this wrong quietly grants what it means to deny:
          //
          //  - the identity claim asks `ifAvailable`, so a refusal is the callback being invoked
          //    with `null` — which `claimWindowIdentity` checks;
          //  - `acquireSaverRole` QUEUES, and calls `onAccession()` unconditionally inside its
          //    callback without looking at the argument. A real held lock simply never invokes the
          //    callback. So refusing the saver means never calling it — passing `null` accedes.
          //
          // That distinction is the whole point here: an acceding saver broadcasts its own
          // announce, and the first version of this test was unknowingly observing THAT. It passed
          // with the scratch announce deleted.
          if (name.endsWith(':saver')) {
            return new Promise<void>(() => undefined); // held elsewhere; our request just queues
          }
          return Promise.resolve(callback(name.endsWith(':window:w-main') ? null : {}));
        },
      },
    });
  });
  afterEach(() => {
    Reflect.deleteProperty(navigator, 'locks');
  });

  const broadcastsOf = (conn: ReturnType<typeof makeConnection>): { swpRegistry?: string }[] =>
    (conn.client.broadcastToWindows as ReturnType<typeof vi.fn>).mock.calls.map(
      (call) => call[0] as { swpRegistry?: string }
    );

  it('ANNOUNCES, so its peers publish back and its own mirror stops being empty', async () => {
    // With the saver lock denied above, accession cannot fire — so the only announce this window
    // can broadcast is the one this branch sends.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(broadcastsOf(conn).some((m) => m.swpRegistry === 'announce')).toBe(true);
    });
  });

  it('PUBLISHES its own fragment, so its peers can see it exists', async () => {
    // The half that shipped broken and looked fixed. The calls were made outside the identity
    // claim, one microtask before the epoch and saved key were assigned — and `publishFragment`
    // bails on exactly those, so it was not stale, it was SILENT. The announce half worked, which
    // made the window's own mirror fill and the symptom disappear; nothing told the OTHER windows
    // this one existed, so "Move to window…" could not offer a freshly-opened empty window.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    const fragment = await waitFor(() => {
      const found = (
        broadcastsOf(conn) as { swpRegistry?: string; fragment?: WindowFragment }[]
      ).find((m) => m.swpRegistry === 'fragment');
      expect(found).toBeDefined();
      return found as { fragment: WindowFragment };
    });
    // Under a SCRATCH key, never `w-main` — publishing an empty fragment for a key someone else
    // holds is how a saver peer gets told to erase that window's saved layout.
    expect(fragment.fragment.savedKey).not.toBe(MAIN_WINDOW_KEY);
    // A real epoch: `publishFragment` gates on `epoch !== 0`, so a stub that left it at 0 would
    // make every assertion here vacuous.
    expect(fragment.fragment.windowEpoch).toBeGreaterThan(0);
  });
});

describe('AppShell — pick mode, the windows that did NOT start it (ADR-0031 slice 5)', () => {
  /**
   * The requester's half needs a rendered panel header — the `Link to…` control is where a pick
   * begins — and the action strip does not render under this harness's metadata, so that half is
   * pinned at e2e altitude (`dev-harness/e2e/pick-mode.spec.ts`). What lives here is everything a
   * window is put THROUGH by someone else's pick, which is where the mode's failures actually are:
   * an overlay with no owner, an overlay that cannot be dismissed, and one that outlives its pick.
   */
  const startFrom = (
    conn: ReturnType<typeof makeConnection>,
    pickId: string,
    beat = false
  ): void => {
    conn.emitWindowMessage('w-picker', {
      swpPick: 'start',
      scope: 'dev-harness:default',
      pickId,
      panelId: 'panel.prices',
      ...(beat ? { beat: true } : {}),
    });
  };
  const overlay = (): HTMLElement | null => document.querySelector('[data-testid="pick-overlay"]');
  const broadcastsOf = (
    conn: ReturnType<typeof makeConnection>
  ): { swpPick?: string; pickId?: string }[] =>
    (conn.client.broadcastToWindows as ReturnType<typeof vi.fn>).mock.calls.map(
      (call) => call[0] as { swpPick?: string; pickId?: string }
    );

  it("raises a labelled overlay for another window's pick, and makes the shell inert", async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await openViaCatalog('Prices');
    expect(overlay()).toBeNull();

    startFrom(conn, 'p1');
    const el = await waitFor(() => {
      const found = overlay();
      expect(found).not.toBeNull();
      return found as HTMLElement;
    });
    // A REGION, not a dialog: focus is deliberately not moved in a window whose user did not act,
    // and an `aria-modal` that never receives focus would be a lie about what the user can reach.
    expect(el.getAttribute('role')).toBe('region');
    expect(el.getAttribute('aria-modal')).toBeNull();
    // Titled from OUR OWN catalog — the message carries a panel id, never a title.
    expect(el.getAttribute('aria-label')).toBe('Pick a panel for Prices to follow');

    // The shell root is inert, and — the half that is easy to get wrong — the OVERLAY is not, which
    // is only true because it renders as a sibling rather than a child. `inert` is inherited by a
    // whole subtree and cannot be un-set on a descendant, so an overlay inside the inerted node
    // would have its own Cancel button silently dead.
    const root = document.querySelector<HTMLElement>('.sc-app-shell');
    // The root's EXISTENCE first. `root?.inert` is `undefined` both when the shell is not inert and
    // when the shell is not mounted, so a teardown race between tests reads as an inert failure —
    // which is exactly how this line failed once in a full-workspace run and passed on its own.
    // Two assertions cost nothing and name the actual problem next time (#181).
    expect(root).not.toBeNull();
    expect(root?.inert).toBe(true);
    expect(el.closest('[inert]')).toBeNull();
  });

  it('Cancel in a window that did NOT start the pick broadcasts an end — the requester honours it', async () => {
    // The load-bearing claim of the whole termination design. A window-local dismissal would not
    // even hold: `pickOverlayDecision` installs a heartbeat into an empty slot, so the overlay this
    // window just closed would come back within one beat and the requester would still be waiting.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await openViaCatalog('Prices');
    startFrom(conn, 'p1');
    const cancel = await waitFor(() => {
      const el = document.querySelector<HTMLElement>('[data-testid="pick-cancel"]');
      expect(el).not.toBeNull();
      return el as HTMLElement;
    });

    fireEvent.click(cancel);
    await waitFor(() => {
      expect(overlay()).toBeNull();
    });
    expect(broadcastsOf(conn)).toContainEqual(
      expect.objectContaining({ swpPick: 'end', pickId: 'p1' })
    );
    // And the shell is interactive again — an `inert` that outlives the overlay is a dead window.
    expect(document.querySelector<HTMLElement>('.sc-app-shell')?.inert).toBe(false);
  });

  // NOT here, and neither is "a click resolves the VISIBLE panel rather than the keep-alive one
  // hidden behind it". Both are decided by LAYOUT, and jsdom has none: every `getBoundingClientRect`
  // is 0×0 and `getComputedStyle().visibility` answers about a page that was never laid out, so both
  // assertions pass with the code they protect deleted — verified by mutation. Stubbing rects would
  // pin the stub. They live in `dev-harness/e2e/pick-mode.spec.ts`, against a real layout.

  it('takes focus into the overlay in the REQUESTING window and gives it back when the pick ends', async () => {
    // The ADR promises this, and it is what the previous review round found claimed-but-absent — so
    // it gets pinned rather than trusted. `windowId()` is 'test-window' in this harness, so a start
    // stamped with it is an OWN pick: the window that asked.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await openViaCatalog('Prices');

    const before = document.createElement('button');
    document.body.appendChild(before);
    before.focus();
    expect(document.activeElement).toBe(before);

    conn.emitWindowMessage('test-window', {
      swpPick: 'start',
      scope: 'dev-harness:default',
      pickId: 'p-own',
      panelId: 'panel.prices',
    });
    const cancel = await waitFor(() => {
      const el = document.querySelector<HTMLElement>('[data-testid="pick-cancel"]');
      expect(el).not.toBeNull();
      return el as HTMLElement;
    });
    // Focus moved IN: this user just acted, and the overlay is the only live surface. POLLED, not
    // asserted once: the move happens in a passive effect, which flushes after the commit that put
    // the button in the DOM — so there is a window where `waitFor` has already found it and focus
    // has not moved yet. Asserting immediately passes alone and fails under load.
    await waitFor(() => {
      expect(document.activeElement).toBe(cancel);
    });
    // …and it is a dialog here, not a region — modal semantics are honest only where focus goes.
    expect(overlay()?.getAttribute('role')).toBe('dialog');

    fireEvent.click(cancel);
    await waitFor(() => {
      expect(overlay()).toBeNull();
    });
    // Focus is BACK. Without the restore, unmounting the focused button strands the user on
    // `document.body` — in the window where they just acted from a panel header.
    await waitFor(() => {
      expect(document.activeElement).toBe(before);
    });
    before.remove();
  });

  it('refuses a `picked` that arrives when no pick is live — no edge, and the clicker is TOLD', async () => {
    // The headline race: a cancel in one window and a click in another. The late `picked` carries a
    // perfectly MATCHING pickId, so a nonce comparison alone would accept it and draw an edge for a
    // pick the user already cancelled. The guard has to be "is there a live pick".
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await openViaCatalog('Prices');

    conn.emitWindowMessage('w-clicker', {
      swpPick: 'picked',
      scope: 'dev-harness:default',
      pickId: 'p-gone',
      instanceId: 'i-9',
    });

    await waitFor(() => {
      expect((conn.client.sendToWindow as ReturnType<typeof vi.fn>).mock.calls).toContainEqual([
        'w-clicker',
        expect.objectContaining({ swpPick: 'ack', pickId: 'p-gone', outcome: 'refused' }),
      ]);
    });
    // …and no edge: the clicking window is told, and nothing joins the bus. `panel:` filters out
    // the panel's own channel, which every linkable panel joins on mount regardless of any pick.
    expect(conn.linkJoins.filter(([, channel]) => channel === 'panel:i-9')).toEqual([]);
  });

  it('a window opened MID-pick joins the mode off the heartbeat, and its Cancel works', async () => {
    // A window that boots after the `start` was broadcast never saw it. The heartbeat is what lets
    // it join — and its Cancel must then be a real termination, not a local dismissal that the next
    // beat undoes.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await openViaCatalog('Prices');

    startFrom(conn, 'p1', true); // a BEAT, not the initial start — all this window will ever see
    const cancel = await waitFor(() => {
      const el = document.querySelector<HTMLElement>('[data-testid="pick-cancel"]');
      expect(el).not.toBeNull();
      return el as HTMLElement;
    });

    fireEvent.click(cancel);
    await waitFor(() => {
      expect(overlay()).toBeNull();
    });
    expect(broadcastsOf(conn)).toContainEqual(
      expect.objectContaining({ swpPick: 'end', pickId: 'p1' })
    );
  });

  it('an inbound `end` for a pick this window does not own still clears its overlay', async () => {
    // The requester's happy-path cleanup. Guarded on the id, so a stale end cannot clear a newer
    // pick's overlay — that half is pinned by the stale-heartbeat test below.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await openViaCatalog('Prices');
    startFrom(conn, 'p1');
    await waitFor(() => {
      expect(overlay()).not.toBeNull();
    });

    conn.emitWindowMessage('w-picker', {
      swpPick: 'end',
      scope: 'dev-harness:default',
      pickId: 'p1',
    });
    // Both inside the wait: the overlay leaves at the commit, but `inert` is cleared by the overlay
    // effect's CLEANUP, a passive effect React may flush after that commit. Asserting it on the next
    // line raced the flush and failed under a loaded parallel run.
    await waitFor(() => {
      expect(overlay()).toBeNull();
      expect(document.querySelector<HTMLElement>('.sc-app-shell')?.inert).toBe(false);
    });
  });

  it('a heartbeat still IN FLIGHT cannot resurrect a pick this window just cancelled', async () => {
    // `end` is authoritative, but it races the beat: the requester can broadcast `start{beat}`
    // microseconds before it processes the cancel, so that beat lands AFTER every window cleared.
    // `pickOverlayDecision` installs a beat into an empty slot by design — that is what lets a
    // window opened mid-pick join — so the overlay came back up with no owner and only the 15s
    // lease took it down. The user pressed Cancel and got the overlay back for fifteen seconds.
    // Found by the full e2e suite under load; pinned here, where it is deterministic.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await openViaCatalog('Prices');
    startFrom(conn, 'p1');
    const cancel = await waitFor(() => {
      const el = document.querySelector<HTMLElement>('[data-testid="pick-cancel"]');
      expect(el).not.toBeNull();
      return el as HTMLElement;
    });

    fireEvent.click(cancel);
    await waitFor(() => {
      expect(overlay()).toBeNull();
    });

    // The in-flight beat arrives now, for the pick that was just cancelled.
    startFrom(conn, 'p1', true);
    await flushMicrotasks();
    expect(overlay()).toBeNull();

    // …and so does a non-beat `start` for it, which a slow requester could also still emit.
    startFrom(conn, 'p1');
    await flushMicrotasks();
    expect(overlay()).toBeNull();

    // A genuinely NEW pick is unaffected — the guard is per-pick, not a mode-wide latch.
    startFrom(conn, 'p2');
    await waitFor(() => {
      expect(overlay()).not.toBeNull();
    });
  });

  it('drops the overlay as soon as the picking window closes GRACEFULLY, not on the lease', async () => {
    // The lease would clear it in fifteen seconds. The drag already declined to ship that, and a
    // click-eating overlay whose owner is provably gone is worse here: the user cannot reach the
    // control that would cancel it, because it is under the overlay.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await openViaCatalog('Prices');
    startFrom(conn, 'p1');
    await waitFor(() => {
      expect(overlay()).not.toBeNull();
    });

    // Host-stamped sender IS the closing window — identity never comes from the payload.
    conn.emitWindowMessage('w-picker', {
      swpRegistry: 'windowClosed',
      scope: 'dev-harness:default',
      savedKey: 'w-picker-key',
    });
    await waitFor(() => {
      expect(overlay()).toBeNull();
    });
  });

  it('ignores a stale heartbeat from an older pick once a newer one owns the slot', async () => {
    // Broadcast ordering is not guaranteed. Without this the user is told to pick a panel for a
    // request that is no longer live, and the newer requester waits out its full lease.
    //
    // The second pick names `panel.top-movers`, which this window's metadata does NOT declare — so
    // it doubles as the unknown-panel case. A pick can legitimately come from a window running
    // ahead on metadata, and the label must degrade to the id rather than render "undefined".
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await openViaCatalog('Prices');
    startFrom(conn, 'p-old');
    await waitFor(() => {
      expect(overlay()).not.toBeNull();
    });
    conn.emitWindowMessage('w-second', {
      swpPick: 'start',
      scope: 'dev-harness:default',
      pickId: 'p-new',
      panelId: 'panel.top-movers',
    });
    await waitFor(() => {
      expect(overlay()?.getAttribute('aria-label')).toBe(
        'Pick a panel for panel.top-movers to follow'
      );
    });

    // The older pick's delayed beat arrives now. It must not retarget the overlay.
    startFrom(conn, 'p-old', true);
    await flushMicrotasks();
    expect(overlay()?.getAttribute('aria-label')).toBe(
      'Pick a panel for panel.top-movers to follow'
    );

    // …and the older pick's `end` must not clear the NEWER overlay either.
    conn.emitWindowMessage('w-picker', {
      swpPick: 'end',
      scope: 'dev-harness:default',
      pickId: 'p-old',
    });
    await flushMicrotasks();
    expect(overlay()).not.toBeNull();
  });
});

describe('AppShell — detached dialog windows (ADR-0022 slice 4)', () => {
  const SCOPE = 'dev-harness:default';

  beforeEach(() => {
    localStorage.clear();
    location.hash = '';
  });

  it('#swpDialog boots the dialog-only root: content + switcher, NO shell chrome', async () => {
    location.hash = '#swpDialog=dialog.sc-settings';
    try {
      const conn = makeConnection();
      render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
      const root = document.querySelector('[data-dialog-window="dialog.sc-settings"]');
      expect(root).not.toBeNull();
      // The settings content renders full-page…
      await waitFor(() => {
        expect(document.querySelector('[data-settings-dialog]')).not.toBeNull();
      });
      // …and none of the main shell exists: no menubar, no topbar, no dock, no workspace load.
      expect(screen.queryByRole('navigation', { name: 'Application menu' })).toBeNull();
      expect(document.querySelector('.sc-app-shell')).toBeNull();
      // The switcher marks `window` active and offers the in-page presentations.
      expect(
        document.querySelector('[data-present-as="window"]')?.getAttribute('aria-pressed')
      ).toBe('true');
      expect(document.querySelector('[data-present-as="drawer-right"]')).not.toBeNull();
    } finally {
      location.hash = '';
    }
  });

  it('the detached switcher hands back in-page: broadcasts represent and closes itself', async () => {
    location.hash = '#swpDialog=dialog.sc-settings';
    const closeSpy = vi.spyOn(window, 'close').mockImplementation(() => undefined);
    try {
      const conn = makeConnection();
      render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
      await waitFor(() => {
        expect(document.querySelector('[data-present-as="drawer-right"]')).not.toBeNull();
      });
      fireEvent.click(document.querySelector('[data-present-as="drawer-right"]') as Element);
      const broadcasts = (conn.client.broadcastToWindows as ReturnType<typeof vi.fn>).mock.calls;
      expect(broadcasts).toContainEqual([
        {
          swpDialog: 'represent',
          scope: SCOPE,
          id: 'dialog.sc-settings',
          presentation: 'drawer-right',
        },
      ]);
      expect(closeSpy).toHaveBeenCalled();
    } finally {
      closeSpy.mockRestore();
      location.hash = '';
    }
  });

  it('a main shell answers dialog liveness pings with a pong', async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await flushMicrotasks();
    conn.emitWindowMessage('w-dialog', { swpDialog: 'ping', scope: SCOPE, id: 'dialog.sc-themes' });
    const broadcasts = (conn.client.broadcastToWindows as ReturnType<typeof vi.fn>).mock.calls;
    expect(broadcasts).toContainEqual([{ swpDialog: 'pong', scope: SCOPE }]);
  });

  it('switching an open dialog to `window` opens the named detached window; represent re-opens in-page', async () => {
    const fakeWin = {
      location: { href: 'about:blank' },
      focus: vi.fn(),
      close: vi.fn(),
      closed: false,
    };
    const openSpy = vi.spyOn(window, 'open').mockReturnValue(fakeWin as unknown as Window);
    try {
      const conn = makeConnection();
      render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
      // Open Settings (floating default), then switch it to the window presentation.
      fireEvent.click(screen.getByRole('button', { name: 'Settings' }));
      await waitFor(() => {
        expect(document.querySelector('[data-present-as="window"]')).not.toBeNull();
      });
      fireEvent.click(document.querySelector('[data-present-as="window"]') as Element);
      await waitFor(() => {
        expect(openSpy).toHaveBeenCalledWith('', `sc-dialog-dialog.sc-settings:${SCOPE}`);
      });
      // The named window was fresh (about:blank): navigated to the #swpDialog boot URL.
      expect(fakeWin.location.href).toContain('swpDialog=dialog.sc-settings');
      expect(fakeWin.focus).toHaveBeenCalled();
      // No in-page surface remains for the window-presented dialog.
      await waitFor(() => {
        expect(document.querySelector('[data-settings-dialog]')).toBeNull();
      });

      // The detached window's switcher chooses drawer-right: the launcher adopts it in-page.
      conn.emitWindowMessage('w-dialog', {
        swpDialog: 'represent',
        scope: SCOPE,
        id: 'dialog.sc-settings',
        presentation: 'drawer-right',
      });
      await waitFor(() => {
        expect(document.querySelector('.ant-drawer-right')).not.toBeNull();
      });
      expect(document.querySelector('[data-settings-dialog]')).not.toBeNull();
    } finally {
      openSpy.mockRestore();
    }
  });

  it('changing the presentation ROW inside the detached window closes it (no duplicate copies)', async () => {
    location.hash = '#swpDialog=dialog.sc-settings';
    const closeSpy = vi.spyOn(window, 'close').mockImplementation(() => undefined);
    try {
      const conn = makeConnection();
      render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
      await waitFor(() => {
        expect(document.querySelector('[data-settings-dialog]')).not.toBeNull();
      });
      // The dialog's own Settings content lists its presentation declaration as a normal row.
      // An external write syncing in (identical to the row's own commit, #99) that leaves
      // `window` must close this detached copy — the launcher re-presents in-page.
      act(() => {
        conn.emitResourceChange(
          'app:dev-harness',
          JSON.stringify({ 'dialog.sc-settings.presentation': 'drawer-right' })
        );
      });
      await waitFor(() => {
        expect(closeSpy).toHaveBeenCalled();
      });
      // The close rides the FULL represent handoff — the row's own commit is a debounced local
      // write a bare close would lose, so the launcher must be told to persist + re-present.
      const broadcasts = (conn.client.broadcastToWindows as ReturnType<typeof vi.fn>).mock.calls;
      expect(broadcasts).toContainEqual([
        {
          swpDialog: 'represent',
          scope: SCOPE,
          id: 'dialog.sc-settings',
          presentation: 'drawer-right',
        },
      ]);
    } finally {
      closeSpy.mockRestore();
      location.hash = '';
    }
  });

  it('a popup gone because the dialog RE-PRESENTED is not a user close: the poll spares the in-page surface', async () => {
    const fakeWin = {
      location: { href: 'about:blank' },
      focus: vi.fn(),
      close: vi.fn(),
      closed: false,
    };
    const openSpy = vi.spyOn(window, 'open').mockReturnValue(fakeWin as unknown as Window);
    try {
      const conn = makeConnection();
      render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
      fireEvent.click(screen.getByRole('button', { name: 'Settings' }));
      await waitFor(() => {
        expect(document.querySelector('[data-present-as="window"]')).not.toBeNull();
      });
      fireEvent.click(document.querySelector('[data-present-as="window"]') as Element);
      expect(openSpy).toHaveBeenCalled();
      // Let the switcher's own app-scope write flush (500 ms debounce) — a pending local write
      // suppresses external adoption, and in reality the child's flip comes seconds later.
      await act(async () => {
        await new Promise((resolve) => setTimeout(resolve, 700));
      });
      // The detached copy's Settings row leaves `window`: the write syncs in, the launcher
      // re-presents in-page, and the child self-closes its popup.
      act(() => {
        conn.emitResourceChange(
          'app:dev-harness',
          JSON.stringify({ 'dialog.sc-settings.presentation': 'drawer-right' })
        );
      });
      await waitFor(() => {
        expect(document.querySelector('.ant-drawer-right')).not.toBeNull();
      });
      fakeWin.closed = true;
      // Let the 1s user-close poll fire (real time) — it must DROP tracking, not close the
      // re-presented drawer.
      await act(async () => {
        await new Promise((resolve) => setTimeout(resolve, 2500));
      });
      expect(document.querySelector('.ant-drawer-right')).not.toBeNull();
      expect(document.querySelector('[data-settings-dialog]')).not.toBeNull();
    } finally {
      openSpy.mockRestore();
    }
  });

  it('the represent handoff is a BROADCAST (no targeted silent-drop mode)', async () => {
    location.hash = '#swpDialog=dialog.sc-settings';
    const closeSpy = vi.spyOn(window, 'close').mockImplementation(() => undefined);
    try {
      const conn = makeConnection();
      render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
      await waitFor(() => {
        expect(document.querySelector('[data-present-as="drawer-right"]')).not.toBeNull();
      });
      // Even with a known-alive launcher (its pong just arrived), the handoff broadcasts —
      // a targeted send to a window that closed a moment ago would be silently dropped and
      // the switch lost; every receiver persists idempotently instead.
      conn.emitWindowMessage('w-A', { swpDialog: 'pong', scope: SCOPE });
      fireEvent.click(document.querySelector('[data-present-as="drawer-right"]') as Element);
      expect((conn.client.sendToWindow as ReturnType<typeof vi.fn>).mock.calls).toEqual([]);
      const broadcasts = (conn.client.broadcastToWindows as ReturnType<typeof vi.fn>).mock.calls;
      expect(broadcasts).toContainEqual([
        {
          swpDialog: 'represent',
          scope: SCOPE,
          id: 'dialog.sc-settings',
          presentation: 'drawer-right',
        },
      ]);
      expect(closeSpy).toHaveBeenCalled();
    } finally {
      closeSpy.mockRestore();
      location.hash = '';
    }
  });

  it('a represent arriving BEFORE the settings load settles is queued, not written pre-load', async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    // Emit IMMEDIATELY — no microtask flush, so settingsService.load() has not resolved. A
    // pre-load app-scope write would start from an unseeded scope document (partial-save risk);
    // the shell must queue the adoption and drain it once loaded.
    act(() => {
      conn.emitWindowMessage('w-dialog', {
        swpDialog: 'represent',
        scope: SCOPE,
        id: 'dialog.sc-settings',
        presentation: 'drawer-left',
      });
    });
    await flushMicrotasks(); // load settles → the queued adoption persists
    fireEvent.click(screen.getByRole('button', { name: 'Settings' }));
    await waitFor(() => {
      expect(document.querySelector('.ant-drawer-left [data-settings-dialog]')).not.toBeNull();
    });
  });

  it('a represent reaching a NON-tracking shell persists the choice without opening the dialog', async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await flushMicrotasks();
    // This window never launched/reused the popup; the broadcast fallback still reaches it. It
    // must persist the choice (the detached window's own write dies with the popup) but NOT
    // open an in-page copy.
    act(() => {
      conn.emitWindowMessage('w-dialog', {
        swpDialog: 'represent',
        scope: SCOPE,
        id: 'dialog.sc-settings',
        presentation: 'drawer-right',
      });
    });
    await flushMicrotasks();
    expect(document.querySelector('[data-settings-dialog]')).toBeNull(); // not opened
    // The persisted choice governs the NEXT open: Settings comes up as a right drawer.
    fireEvent.click(screen.getByRole('button', { name: 'Settings' }));
    await waitFor(() => {
      expect(document.querySelector('.ant-drawer-right [data-settings-dialog]')).not.toBeNull();
    });
  });

  it('a blocked popup falls back in-page and raises the client toast; the choice is not rewritten', async () => {
    const openSpy = vi.spyOn(window, 'open').mockReturnValue(null);
    const toasts: ToastView[] = [];
    const notifier: ToastNotifier = {
      show: (view) => {
        toasts.push(view);
      },
      showOverflow: () => undefined,
      dismissOverflow: () => undefined,
    };
    try {
      const conn = makeConnection();
      render(
        <AppShell
          model={parseAppModel(METADATA)}
          connection={conn.client}
          notificationBackends={{ notifier, player: { play: () => undefined } }}
        />
      );
      fireEvent.click(screen.getByRole('button', { name: 'Settings' }));
      await waitFor(() => {
        expect(document.querySelector('[data-present-as="window"]')).not.toBeNull();
      });
      fireEvent.click(document.querySelector('[data-present-as="window"]') as Element);
      // Fallback = floating (first non-window in canonical order): the Modal stays up.
      await waitFor(() => {
        expect(toasts.some((t) => t.title === 'Pop-up blocked')).toBe(true);
      });
      expect(document.querySelector('.ant-modal')).not.toBeNull();
      expect(document.querySelector('[data-settings-dialog]')).not.toBeNull();
      // Two attempts: the switcher drive + the watch echo of its own setting write (both
      // blocked). The same-key toast coalesces, and the stored choice was never rewritten.
      expect(openSpy).toHaveBeenCalledTimes(2);
    } finally {
      openSpy.mockRestore();
    }
  });
});

describe('AppShell — topbar pinning (ADR-0023)', () => {
  beforeEach(() => {
    localStorage.clear();
    location.hash = '';
  });

  it("renders the default pin strip: theme axes + the Themes action (today's topbar shape)", async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    const strip = document.querySelector('[data-topbar-pins]');
    expect(strip).not.toBeNull();
    await waitFor(() => {
      expect(strip?.querySelectorAll('[data-theme-switcher]')).toHaveLength(2);
    });
    expect(strip?.querySelector('[data-action="chrome.themes"]')).not.toBeNull();
  });

  it('the Settings dialog offers pin toggles; toggling persists chrome.topbar.pins', async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await flushMicrotasks();
    fireEvent.click(screen.getByRole('button', { name: 'Settings' }));
    await waitFor(() => {
      expect(document.querySelector('[data-settings-dialog]')).not.toBeNull();
    });
    // theme.color rows in the Appearance group with a pin toggle, currently PINNED (default).
    const pin = document.querySelector('[data-pin="theme.color"]');
    expect(pin).not.toBeNull();
    expect(pin?.getAttribute('aria-pressed')).toBe('true');
    fireEvent.click(pin as HTMLElement);
    // Unpinning removes the axis from the strip (the write is optimistic-synchronous).
    await waitFor(() => {
      const strip = document.querySelector('[data-topbar-pins]');
      expect(strip?.querySelectorAll('[data-theme-switcher]')).toHaveLength(1);
    });
    // Re-pin: appends at the END of the list.
    fireEvent.click(document.querySelector('[data-pin="theme.color"]') as HTMLElement);
    await waitFor(() => {
      expect(
        document.querySelector('[data-topbar-pins]')?.querySelectorAll('[data-theme-switcher]')
      ).toHaveLength(2);
    });
  });

  it('a Global-tab toggle edits the GLOBAL list even when an app-scope override shadows it', async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await flushMicrotasks();
    // Another window pinned ONLY theme.color at APP scope: the strip (app cascade) shadows.
    act(() => {
      conn.emitResourceChange(
        'app:dev-harness',
        JSON.stringify({ 'chrome.topbar.pins': JSON.stringify(['theme.color']) })
      );
    });
    await waitFor(() => {
      expect(
        document.querySelector('[data-topbar-pins]')?.querySelectorAll('[data-theme-switcher]')
      ).toHaveLength(1);
    });
    fireEvent.click(screen.getByRole('button', { name: 'Settings' }));
    await waitFor(() => {
      expect(document.querySelector('[data-pin="theme.density"]')).not.toBeNull();
    });
    // The GLOBAL tab reflects the GLOBAL list (the framework default — density still pinned
    // there), NOT the app-shadowed copy.
    expect(document.querySelector('[data-pin="theme.density"]')?.getAttribute('aria-pressed')).toBe(
      'true'
    );
    fireEvent.click(document.querySelector('[data-pin="theme.density"]') as HTMLElement);
    await flushMicrotasks();
    // Unpinning density on the Global tab left the rest of the GLOBAL list intact: chrome.themes
    // stays pressed (a corrupting write-back of the app copy would have dropped it) …
    expect(document.querySelector('[data-pin="chrome.themes"]')?.getAttribute('aria-pressed')).toBe(
      'true'
    );
    // … and the strip still renders the APP-scoped list untouched.
    expect(
      document.querySelector('[data-topbar-pins]')?.querySelectorAll('[data-theme-switcher]')
    ).toHaveLength(1);
  });

  it("a settings-row pin toggle does NOT delete the document's ACTION pins (ADR-0029 §6)", async () => {
    // The blocker, pinned at the WIRING rather than at the pattern. `pin-policy.test.ts` builds
    // `pinnableIn` itself and so proves only that the function is right; reverting THIS call site to
    // the settings-only predicate left that test — and the whole suite — green. Both writers of the
    // list have to be exercised through the shell for the regression to be visible.
    const withAction = JSON.parse(METADATA) as Record<string, unknown>;
    withAction['metadataVersion'] = '1.9';
    withAction['actions'] = [
      {
        name: 'save',
        label: 'Save Workspace',
        target: { builtin: 'settings' },
        toolbars: { topbar: 'pinned' },
      },
    ];
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(JSON.stringify(withAction))} connection={conn.client} />);
    await flushMicrotasks();
    const strip = (): Element | null => document.querySelector('[data-topbar-pins]');
    await waitFor(() => {
      expect(strip()?.querySelector('[data-action="save"]')).not.toBeNull();
    });

    // Toggle an UNRELATED settings row on the App tab — the write rewrites the whole list.
    fireEvent.click(screen.getByRole('button', { name: 'Settings' }));
    await waitFor(() => {
      expect(document.querySelector('[data-settings-dialog]')).not.toBeNull();
    });
    fireEvent.click(screen.getByRole('tab', { name: /^App:/ }));
    // Scoped to the ACTIVE panel: AntD keeps the inactive one mounted, so an unscoped query can
    // silently address the wrong tab — and therefore the wrong write scope.
    // A row that actually exists on the APP tab: the theme axes are global-scoped, so an earlier
    // version of this test clicked the GLOBAL tab's `theme.color` — and at global scope `prune`
    // deliberately preserves non-framework ids, which made it blind to the very defect it exists
    // for. It passed against the reverted call site until a probe inside `prune` showed the scope.
    const appPin = (): HTMLElement =>
      document.querySelector(
        '.ant-tabs-tabpane-active [data-pin="chrome.topbar.labelStyle"]'
      ) as HTMLElement;
    await waitFor(() => {
      expect(appPin()).not.toBeNull();
    });
    fireEvent.click(appPin());
    await flushMicrotasks();

    // The action pin survives. With a settings-only predicate it was pruned here, on a user's FIRST
    // toggle, whether or not they had ever opened the pin editor.
    expect(strip()?.querySelector('[data-action="save"]')).not.toBeNull();
  });

  it('the Settings dialog Themes ACTION row opens the themes dialog', async () => {
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await flushMicrotasks();
    fireEvent.click(screen.getByRole('button', { name: 'Settings' }));
    await waitFor(() => {
      expect(document.querySelector('[data-settings-dialog]')).not.toBeNull();
    });
    fireEvent.click(
      document.querySelector('[data-settings-dialog] [data-action="chrome.themes"]') as HTMLElement
    );
    // The themes dialog opens (displacing settings from the floating slot).
    await waitFor(() => {
      expect(screen.getByText('theme.light')).toBeInTheDocument();
    });
  });
});

/**
 * View captions (#131, layout-and-windowing T15–T19): a MULTI-view panel names each of its regions
 * from the view's DECLARED title. The gap this closes was user-visible — the demo-system gauges
 * panel rendered two unlabelled dials.
 */
describe('AppShell — view captions (#131)', () => {
  beforeEach(() => {
    localStorage.clear();
  });

  /** A definition whose `panel.split` holds two leaves with the given declared titles. */
  function splitMetadata(
    titles: (string | number | null | undefined)[],
    opts: { single?: boolean; version?: string } = {}
  ): string {
    const leaf = (title: (typeof titles)[number], i: number): Record<string, unknown> => ({
      id: `v${String(i)}`,
      type: 'table',
      table: 'prices',
      ...(title === undefined ? {} : { title }),
      config: { columns: [{ ref: 'symbol' }] },
    });
    const views = titles.map(leaf);
    return JSON.stringify({
      metadataVersion: '1.0',
      app: { id: 'dev-harness', version: opts.version ?? '0.1.0', title: 'Dev Harness' },
      tables: [
        {
          id: 'prices',
          type: 'source',
          key: ['symbol'],
          columns: [{ id: 'symbol', type: 'string' }],
        },
      ],
      panels: [
        {
          id: 'panel.split',
          title: 'Split',
          ...(opts.single === true
            ? { view: views[0] }
            : { layout: { direction: 'row', children: views.map((view) => ({ size: 1, view })) } }),
        },
      ],
      menus: [{ id: 'menu.main', title: 'Market', items: [] }],
    });
  }

  /** Two GAUGE leaves (the System Gauges shape) — the type that draws its own name (#132). */
  function gaugeSplitMetadata(titles: string[], opts: { dropBinding?: boolean } = {}): string {
    return JSON.stringify({
      metadataVersion: '1.5',
      app: { id: 'dev-harness', version: '0.1.0', title: 'Dev Harness' },
      tables: [
        {
          id: 'cpu',
          type: 'source',
          key: ['core'],
          columns: [
            { id: 'core', type: 'string' },
            { id: 'percent', type: 'float64' },
          ],
        },
      ],
      panels: [
        {
          id: 'panel.split',
          title: 'Split',
          layout: {
            direction: 'row',
            children: titles.map((title, i) => ({
              size: 1,
              view: {
                id: `v${String(i)}`,
                title,
                type: 'chart',
                table: 'cpu',
                config: {
                  chartType: 'gauge',
                  ...(opts.dropBinding === true
                    ? {}
                    : { gauge: { keyValue: 'total', column: 'percent', min: 0, max: 100 } }),
                },
              },
            })),
          },
        },
      ],
      menus: [{ id: 'menu.main', title: 'Market', items: [] }],
    });
  }

  function captions(): string[] {
    return [...document.querySelectorAll('.sc-view-caption')].map((el) => el.textContent);
  }

  async function openSplit(definition: string): Promise<ReturnType<typeof makeConnection>> {
    const conn = makeConnection();
    conn.setDefinition(definition);
    render(<AppShell model={parseAppModel(definition)} connection={conn.client} />);
    await openViaCatalog('Split');
    const layout = parseAppModel(definition).panels.get('panel.split')?.layout;
    const leaves = layout?.kind === 'split' ? layout.children.length : 1;
    await waitFor(() => {
      expect(document.querySelectorAll('.sc-panel-view')).toHaveLength(leaves);
    });
    return conn;
  }

  it('captions each declared leaf of a multi-view panel and names it as an ARIA region', async () => {
    await openSplit(splitMetadata(['Quotes', 'Order']));

    expect(captions()).toEqual(['Quotes', 'Order']);
    const leaf = document.querySelector('.sc-panel-view[data-view="v0"]');
    const band = leaf?.querySelector<HTMLElement>('.sc-view-caption');
    expect(leaf?.getAttribute('role')).toBe('group');
    expect(leaf?.getAttribute('aria-labelledby')).toBe(band?.id);
    expect(band?.id).toBe('sc-view-caption:panel.split/v0');
    // The full name stays readable when the band ellipsizes.
    expect(band?.title).toBe('Quotes');
    // FIRST child of the leaf: the view toolbar + content hosts follow it (caption → toolbar →
    // content), so the content box shrinks by the band rather than sitting under it.
    expect(leaf?.firstElementChild).toBe(band);
  });

  it('renders NO band for an undeclared, blank, or non-string title — never an empty caption', async () => {
    await openSplit(splitMetadata([undefined, '   ', 123]));

    expect(captions()).toEqual([]);
    for (const viewId of ['v0', 'v1', 'v2']) {
      const leaf = document.querySelector(`.sc-panel-view[data-view="${viewId}"]`);
      // An uncaptioned leaf keeps bare-div semantics rather than becoming an unlabelled group.
      expect(leaf?.getAttribute('role')).toBeNull();
      expect(leaf?.getAttribute('aria-labelledby')).toBeNull();
    }
  });

  it('captions only the DECLARED leaves — a partly-named panel keeps the others bare (T17)', async () => {
    await openSplit(splitMetadata(['Quotes', undefined]));
    expect(captions()).toEqual(['Quotes']);
  });

  it('never captions a SINGLE-view panel — its tab already names it (T15)', async () => {
    await openSplit(splitMetadata(['Quotes'], { single: true }));
    expect(captions()).toEqual([]);
    expect(document.querySelector('.sc-panel-view')?.getAttribute('role')).toBeNull();
  });

  it('a live METADATA_UPDATE renames the caption in place, with no reload badge (T19)', async () => {
    const conn = await openSplit(splitMetadata(['Quotes', 'Order']));

    conn.setDefinition(splitMetadata(['Bids', 'Order'], { version: '0.2.0' }));
    act(() => {
      conn.emitMetadataUpdate();
    });

    await waitFor(() => {
      expect(captions()).toEqual(['Bids', 'Order']);
    });
    expect(document.querySelector<HTMLElement>('.sc-view-caption')?.title).toBe('Bids');
    // A title-only change touches CHROME, not view content: the leaf never runs through readopt
    // (which a table view would refuse), so the panel keeps running unbadged — the badge banner
    // stays display:none, as it is always present in the DOM.
    expect(document.querySelector<HTMLElement>('.sc-panel-reload')?.style.display).toBe('none');
  });

  it('a gauge CLAIMS its name: the band keeps text + ARIA but takes no height (#132)', async () => {
    // Two gauge leaves — the demo-system System Gauges shape, which is what #132 was reported on.
    const definition = gaugeSplitMetadata(['CPU', 'Memory']);
    const conn = makeConnection();
    conn.setDefinition(definition);
    render(<AppShell model={parseAppModel(definition)} connection={conn.client} />);
    await openViaCatalog('Split');
    await waitFor(() => {
      expect(document.querySelectorAll('.sc-panel-view')).toHaveLength(2);
    });

    await waitFor(() => {
      const band = document.querySelector<HTMLElement>('.sc-view-caption');
      expect(band?.style.position).toBe('absolute');
    });
    const band = document.querySelector<HTMLElement>('.sc-view-caption');
    // Clipped, NOT display:none/visibility:hidden — those drop it from the accessibility tree and
    // would undo #131's region naming, which is the whole reason the node survives at all.
    expect(band?.style.display).not.toBe('none');
    expect(band?.style.visibility).not.toBe('hidden');
    expect(band?.style.clipPath).toBe('inset(50%)');
    expect(band?.style.height).toBe('1px'); // out of flow: the leaf's content gets the region
    // The name and its ARIA wiring are untouched — the dial draws the same string on canvas.
    expect(band?.textContent).toBe('CPU');
    const leaf = document.querySelector('.sc-panel-view[data-view="v0"]');
    expect(leaf?.getAttribute('role')).toBe('group');
    expect(leaf?.getAttribute('aria-labelledby')).toBe(band?.id);
  });

  it('a TERMINAL reject releases the claim — the errored region gets its visible band back', async () => {
    const definition = gaugeSplitMetadata(['CPU', 'Memory']);
    const conn = makeConnection();
    conn.setDefinition(definition);
    render(<AppShell model={parseAppModel(definition)} connection={conn.client} />);
    await openViaCatalog('Split');
    await waitFor(() => {
      expect(document.querySelectorAll('.sc-panel-view')).toHaveLength(2);
    });
    // Claimed while the dial draws: band hidden.
    await waitFor(() => {
      expect(document.querySelector<HTMLElement>('.sc-view-caption')?.style.position).toBe(
        'absolute'
      );
    });

    // The subscription is rejected terminally: the chart swaps itself for an error card, so
    // NOTHING is drawing the name any more. The band must come back, or the user is left with two
    // unlabelled error cards — the exact anonymous-region failure #131/#132 exist to prevent.
    act(() => {
      conn.emitTerminalReject();
    });

    await waitFor(() => {
      expect(document.querySelectorAll('.sc-chart-error').length).toBeGreaterThan(0);
    });
    await waitFor(() => {
      const band = document.querySelector<HTMLElement>('.sc-view-caption');
      expect(band?.style.position).not.toBe('absolute');
    });
    const band = document.querySelector<HTMLElement>('.sc-view-caption');
    expect(band?.textContent).toBe('CPU');
    expect(band?.style.clipPath).toBe('');
  });

  it('a gauge with NO binding never claims — the visible band stays (never an anonymous region)', async () => {
    // A dropped binding renders the awaiting dial; nothing draws the name, so the band must show.
    const definition = gaugeSplitMetadata(['CPU', 'Memory'], { dropBinding: true });
    const conn = makeConnection();
    conn.setDefinition(definition);
    render(<AppShell model={parseAppModel(definition)} connection={conn.client} />);
    await openViaCatalog('Split');
    await waitFor(() => {
      expect(document.querySelectorAll('.sc-panel-view')).toHaveLength(2);
    });
    const band = document.querySelector<HTMLElement>('.sc-view-caption');
    expect(band?.textContent).toBe('CPU');
    expect(band?.style.position).not.toBe('absolute');
    expect(band?.style.clipPath).toBe('');
  });

  it('HOLDS its caption when the panel leaves the live model — a running region never goes anonymous', async () => {
    const conn = await openSplit(splitMetadata(['Quotes', 'Order']));

    // A breaking update drops the panel entirely; the open panel keeps running on its prior
    // definition. Stripping the names (and their ARIA labels) off those still-rendered regions is
    // the exact anonymous state #131 exists to prevent — worst at the moment the user needs them.
    conn.setDefinition(
      JSON.stringify({
        metadataVersion: '1.0',
        app: { id: 'dev-harness', version: '0.2.0', title: 'Dev Harness' },
        tables: [
          {
            id: 'prices',
            type: 'source',
            key: ['symbol'],
            columns: [{ id: 'symbol', type: 'string' }],
          },
        ],
        panels: [{ id: 'panel.other', title: 'Other', view: { type: 'table', table: 'prices' } }],
        menus: [{ id: 'menu.main', title: 'Market', items: [] }],
      })
    );
    act(() => {
      conn.emitMetadataUpdate();
    });

    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Add Panel' })).toBeInTheDocument();
    });
    expect(captions()).toEqual(['Quotes', 'Order']);
    expect(
      document.querySelector('.sc-panel-view[data-view="v0"]')?.getAttribute('aria-labelledby')
    ).toBe('sc-view-caption:panel.split/v0');
  });

  it('a live update that ADDS or REMOVES a title adds or removes the band with its ARIA wiring', async () => {
    const conn = await openSplit(splitMetadata([undefined, 'Order']));
    expect(captions()).toEqual(['Order']);

    // Add a title to the bare leaf, drop the other's.
    conn.setDefinition(splitMetadata(['Quotes', undefined], { version: '0.2.0' }));
    act(() => {
      conn.emitMetadataUpdate();
    });

    await waitFor(() => {
      expect(captions()).toEqual(['Quotes']);
    });
    const gained = document.querySelector('.sc-panel-view[data-view="v0"]');
    const lost = document.querySelector('.sc-panel-view[data-view="v1"]');
    expect(gained?.getAttribute('aria-labelledby')).toBe('sc-view-caption:panel.split/v0');
    expect(lost?.getAttribute('role')).toBeNull();
    expect(lost?.getAttribute('aria-labelledby')).toBeNull();
  });
});

describe('sound overrides are applied to the sound map (ADR-0027, #145)', () => {
  // `SoundMap.setOverride` had no callers before #145: a user could set a sound and nothing
  // happened. These are behavioural — set the setting, fire the event, assert WHICH asset played —
  // because the previous state of the world passed every unit test the sound map had.
  const soundModel = (): ReturnType<typeof parseAppModel> =>
    parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        sounds: [{ event: 'notification.fill', default: 'fill.ogg' }],
      })
    );
  const notifier: ToastNotifier = {
    show: () => undefined,
    showOverflow: () => undefined,
    dismissOverflow: () => undefined,
  };
  /** The sound engine throttles a class to one play per second off `performance.now()`. */
  const advanceSoundClock = (): { restore: () => void; tick: () => void } => {
    let now = 0;
    const spy = vi.spyOn(performance, 'now').mockImplementation(() => now);
    return {
      restore: () => {
        spy.mockRestore();
      },
      tick: () => {
        now += 5_000;
      },
    };
  };
  const fill = {
    kind: 'notification' as const,
    id: 's1',
    severity: 'info' as const,
    title: 'Filled',
    body: '',
    eventClass: 'notification.fill',
    actions: [],
    ts: 0,
  };

  it('an override committed in another window takes effect live', async () => {
    // The external cross-window path (#99), and the one that proves the subscription is wired.
    const hasFocus = vi.spyOn(document, 'hasFocus').mockReturnValue(true);
    const conn = makeConnection();
    const played: string[] = [];
    render(
      <AppShell
        model={soundModel()}
        connection={conn.client}
        notificationBackends={{ notifier, player: { play: (ref) => played.push(ref) } }}
      />
    );
    const clock = advanceSoundClock();
    conn.emitNotification(fill);
    await waitFor(() => {
      expect(played).toEqual(['fill.ogg']); // the declaration, before any override
    });

    act(() => {
      conn.emitResourceChange(
        'global',
        JSON.stringify({ 'sound.notification.fill': 'custom.ogg' })
      );
    });
    clock.tick(); // past the per-class throttle, or the second play is dropped as a storm
    conn.emitNotification({ ...fill, id: 's2' });
    await waitFor(() => {
      expect(played).toEqual(['fill.ogg', 'custom.ogg']);
    });
    clock.restore();
    hasFocus.mockRestore();
  });

  it("'none' silences the class rather than playing a file called none", async () => {
    const hasFocus = vi.spyOn(document, 'hasFocus').mockReturnValue(true);
    const conn = makeConnection();
    const played: string[] = [];
    render(
      <AppShell
        model={soundModel()}
        connection={conn.client}
        notificationBackends={{ notifier, player: { play: (ref) => played.push(ref) } }}
      />
    );
    act(() => {
      conn.emitResourceChange('global', JSON.stringify({ 'sound.notification.fill': 'none' }));
    });
    conn.emitNotification(fill);
    // Nothing to wait FOR, so let the notification path settle and assert silence.
    await waitFor(() => {
      expect(document.body).toBeTruthy();
    });
    expect(played).toEqual([]);
    hasFocus.mockRestore();
  });

  it('a metadata update does not lose the override', async () => {
    // `map.configure()` replaces declarations; the overrides live in a separate map and must survive.
    const hasFocus = vi.spyOn(document, 'hasFocus').mockReturnValue(true);
    const conn = makeConnection();
    const played: string[] = [];
    render(
      <AppShell
        model={soundModel()}
        connection={conn.client}
        notificationBackends={{ notifier, player: { play: (ref) => played.push(ref) } }}
      />
    );
    const clock = advanceSoundClock();
    act(() => {
      conn.emitResourceChange(
        'global',
        JSON.stringify({ 'sound.notification.fill': 'custom.ogg' })
      );
    });
    conn.emitNotification(fill);
    await waitFor(() => {
      expect(played).toEqual(['custom.ogg']);
    });

    conn.setDefinition(
      JSON.stringify({
        app: { id: 'a' },
        sounds: [{ event: 'notification.fill', default: 'fill-v2.ogg' }],
      })
    );
    act(() => {
      conn.emitMetadataUpdate();
    });
    clock.tick();
    conn.emitNotification({ ...fill, id: 's3' });
    await waitFor(() => {
      expect(played).toEqual(['custom.ogg', 'custom.ogg']); // still the override, not fill-v2
    });
    clock.restore();
    hasFocus.mockRestore();
  });

  it('a rebuilt runtime keeps the override — the case a subscription alone misses', async () => {
    // The runtime effect is keyed on the connection and the injected backends, so a reconnect builds
    // a BRAND-NEW SoundMap seeded from declarations only. Nothing "changes" in settings at that
    // moment, so a subscription alone would never re-apply: this is why the effect applies
    // explicitly as well as subscribing. (Removing that explicit apply fails only this test.)
    const hasFocus = vi.spyOn(document, 'hasFocus').mockReturnValue(true);
    const conn = makeConnection();
    const before: string[] = [];
    const after: string[] = [];
    const model = soundModel();
    const { rerender } = render(
      <AppShell
        model={model}
        connection={conn.client}
        notificationBackends={{ notifier, player: { play: (ref) => before.push(ref) } }}
      />
    );
    const clock = advanceSoundClock();
    act(() => {
      conn.emitResourceChange(
        'global',
        JSON.stringify({ 'sound.notification.fill': 'custom.ogg' })
      );
    });
    conn.emitNotification(fill);
    await waitFor(() => {
      expect(before).toEqual(['custom.ogg']);
    });

    // A new player identity rebuilds the runtime, exactly as a reconnect would.
    rerender(
      <AppShell
        model={model}
        connection={conn.client}
        notificationBackends={{ notifier, player: { play: (ref) => after.push(ref) } }}
      />
    );
    clock.tick();
    conn.emitNotification({ ...fill, id: 's5' });
    await waitFor(() => {
      expect(after).toEqual(['custom.ogg']); // NOT fill.ogg — the fresh map got the override back
    });
    clock.restore();
    hasFocus.mockRestore();
  });

  it('an APP-scoped override plays, not just a global one', async () => {
    // These settings declare ['global','app'], and an accessor with an empty context skips the app
    // scope entirely — a value saved on the App tab would persist, display, and never play.
    const hasFocus = vi.spyOn(document, 'hasFocus').mockReturnValue(true);
    const conn = makeConnection();
    conn.seedResource(
      'settings',
      'app:a',
      JSON.stringify({ 'sound.notification.fill': 'app-scoped.ogg' })
    );
    const played: string[] = [];
    render(
      <AppShell
        model={soundModel()}
        connection={conn.client}
        notificationBackends={{ notifier, player: { play: (ref) => played.push(ref) } }}
      />
    );
    await waitFor(() => {
      expect(screen.getByLabelText('Color theme')).toBeEnabled();
    });
    conn.emitNotification(fill);
    await waitFor(() => {
      expect(played).toEqual(['app-scoped.ogg']);
    });
    hasFocus.mockRestore();
  });

  it("the 'default' sentinel plays the declaration, so Default is a real choice", async () => {
    const hasFocus = vi.spyOn(document, 'hasFocus').mockReturnValue(true);
    const conn = makeConnection();
    const played: string[] = [];
    render(
      <AppShell
        model={soundModel()}
        connection={conn.client}
        notificationBackends={{ notifier, player: { play: (ref) => played.push(ref) } }}
      />
    );
    act(() => {
      conn.emitResourceChange('global', JSON.stringify({ 'sound.notification.fill': 'default' }));
    });
    conn.emitNotification(fill);
    await waitFor(() => {
      expect(played).toEqual(['fill.ogg']); // the declaration, not a file called `default`
    });
    hasFocus.mockRestore();
  });

  it('the override survives a reload — applied at startup, not only on change', async () => {
    // The path a subscription alone would miss: SettingsService.onChange does not fire on subscribe,
    // so without an explicit initial apply the feature looks wired and does nothing until touched.
    const hasFocus = vi.spyOn(document, 'hasFocus').mockReturnValue(true);
    const conn = makeConnection();
    // A value already persisted before this window ever ran — nothing will "change" to trigger a
    // listener, so only an explicit startup apply can pick it up.
    conn.seedResource(
      'settings',
      'global',
      JSON.stringify({ 'sound.notification.fill': 'custom.ogg' })
    );
    const played: string[] = [];
    render(
      <AppShell
        model={soundModel()}
        connection={conn.client}
        notificationBackends={{ notifier, player: { play: (ref) => played.push(ref) } }}
      />
    );
    // Wait for boot to finish before firing: a sound plays once, so a notification racing the
    // settings load would play the declaration and the assertion could never recover.
    await waitFor(() => {
      expect(screen.getByLabelText('Color theme')).toBeEnabled();
    });
    conn.emitNotification(fill);
    await waitFor(() => {
      expect(played).toEqual(['custom.ogg']); // NOT fill.ogg — applied without anyone touching it
    });
    hasFocus.mockRestore();
  });
});

describe('panel-scope settings lifecycle (ADR-0028, #146)', () => {
  // The service resolves panel values from its OWN map keyed by panelId, so pruning the workspace
  // document is not enough: without clearing the service too, a panel closed and reopened in the same
  // session still resolves overrides the document has already discarded — persisted and live state
  // disagreeing, which is worse than either policy on its own.
  it('clearing a panel scope through applyExternal makes the override stop resolving', () => {
    const svc = new SettingsService();
    svc.register({
      id: 'chrome.panel-header.labelStyle',
      title: 'Panel header label style',
      type: 'enum',
      default: 'both',
      values: ['icon', 'text', 'both'],
      scopes: ['global', 'app', 'panel'],
    });
    svc.applyExternal('panel', 'panel.p', [
      { id: 'chrome.panel-header.labelStyle', value: 'icon' },
    ]);
    const acc = svc.accessor({ appId: 'a', panelId: 'panel.p' });
    expect(acc.get('chrome.panel-header.labelStyle')).toBe('icon');

    // What the shell does when reconcile prunes a closed panel.
    svc.applyExternal('panel', 'panel.p', []);
    expect(acc.get('chrome.panel-header.labelStyle')).toBe('both'); // back to the inherited value
  });

  it('a panel-scope write through the SHELL reaches the workspace document', async () => {
    // The store test pins the ordering PATTERN; this pins that the shell actually follows it.
    // `SettingsService.write()` notifies before awaiting `store.save()`, so a subscription that
    // samples the framework map synchronously sees pre-write state, schedules nothing, and the
    // override is lost on reload. Mutating the shell back to a synchronous sample fails HERE and
    // nowhere else — which is why this exists alongside the pattern test.
    const conn = makeConnection();
    render(<AppShell model={parseAppModel(METADATA)} connection={conn.client} />);
    await waitFor(() => {
      expect(conn.loadCount()).toBe(2);
    });
    await flushMicrotasks();
    await openViaCatalog('Prices');
    await waitFor(() => {
      expect(conn.saves.length).toBeGreaterThan(0);
    });

    // The gear is on the opened panel's header.
    const trigger = await waitFor(() => {
      const el = document.querySelector('[data-panel-settings-trigger]');
      expect(el, 'the panel gear should be present').not.toBeNull();
      return el as Element;
    });
    fireEvent.click(trigger);
    const row = await waitFor(() => {
      const el = document.querySelector('[data-panel-settings] [data-setting-row] .ant-select');
      expect(el, 'the panel settings row should render').not.toBeNull();
      return el as Element;
    });

    // Pick a non-default label style, the way a user would.
    fireEvent.mouseDown(row);
    const option = await waitFor(() => {
      const el = document.querySelector('.ant-select-item-option[title="icon"]');
      expect(el).not.toBeNull();
      return el as Element;
    });
    fireEvent.click(option);

    // The workspace document must gain the override — which only happens if the write scheduled a
    // save AND the serializer carries the new field.
    await waitFor(
      () => {
        expect(conn.saves.at(-1)?.document ?? '').toContain('chrome.panel-header.labelStyle');
      },
      { timeout: 5000 }
    );
  });

  // The applicability rule (ADR-0028 §5, #147): a panel-scoped declaration is app-wide, so without a
  // filter every panel offers every panel-scoped setting — including the ones it cannot consume.
  // Driven through the real shell rather than through `panelSettingApplies` directly: the unit test
  // pins the predicate, this pins that the header is actually WIRED to it.
  describe('toggle controls (ADR-0029 §1/§2, #148 slice 1a)', () => {
    // A panel-header toggle bound to a panel-scoped setting, declared the way an app would.
    const TOGGLE_METADATA = JSON.stringify({
      metadataVersion: '1.0',
      app: { id: 'dev-harness', version: '0.1.0', title: 'Dev Harness' },
      tables: [
        {
          id: 'prices',
          type: 'source',
          key: ['symbol'],
          columns: [{ id: 'symbol', type: 'string' }],
        },
      ],
      panels: [
        {
          id: 'panel.prices',
          title: 'Prices',
          actions: [
            {
              name: 'qs',
              label: 'Quick search',
              control: 'toggle',
              icons: { on: 'eye', off: 'eye-off' },
              state: { setting: 'grid.quickSearch' },
              primary: true,
            },
          ],
          view: {
            type: 'table',
            table: 'prices',
            config: {
              columns: [{ ref: 'symbol' }],
              defaultSort: [{ column: 'symbol', dir: 'asc' }],
            },
          },
        },
      ],
      settings: [
        {
          id: 'grid.quickSearch',
          title: 'Quick search bar',
          type: 'boolean',
          default: false,
          scopes: ['global', 'app', 'panel'],
        },
      ],
      menus: [{ id: 'menu.main', title: 'Market', items: [] }],
    });

    const toggleButton = () => document.querySelector<HTMLButtonElement>('[data-action="qs"]');

    it('clicking the toggle WRITES the setting at panel scope and the control follows', async () => {
      // The half a component test cannot reach: PanelHeaderBar takes `invoke` as a prop, so only the
      // real shell proves the click reaches a settings write at all. #145 shipped a feature whose
      // setter had no callers and looked exactly like this from the outside.
      const conn = makeConnection();
      conn.setDefinition(TOGGLE_METADATA);
      render(<AppShell model={parseAppModel(TOGGLE_METADATA)} connection={conn.client} />);
      await waitFor(() => {
        expect(conn.loadCount()).toBe(2);
      });
      await flushMicrotasks();
      await openViaCatalog('Prices');

      const button = await waitFor(() => {
        const el = toggleButton();
        expect(el, 'the toggle should render in the panel header').not.toBeNull();
        return el as HTMLButtonElement;
      });
      expect(button.getAttribute('aria-pressed')).toBe('false');

      fireEvent.click(button);
      await waitFor(() => {
        expect(toggleButton()?.getAttribute('aria-pressed')).toBe('true');
      });

      // ...and it is a real PANEL-scope override, not app or global — the scope the interpreter
      // resolved from where the action was declared.
      await waitFor(
        () => {
          expect(conn.saves.at(-1)?.document ?? '').toContain('grid.quickSearch');
        },
        { timeout: 5000 }
      );
    });

    it('clicking again writes it back off (the target is a set, not an inversion of a stale read)', async () => {
      const conn = makeConnection();
      conn.setDefinition(TOGGLE_METADATA);
      render(<AppShell model={parseAppModel(TOGGLE_METADATA)} connection={conn.client} />);
      await waitFor(() => {
        expect(conn.loadCount()).toBe(2);
      });
      await flushMicrotasks();
      await openViaCatalog('Prices');
      const button = await waitFor(() => {
        const el = toggleButton();
        expect(el).not.toBeNull();
        return el as HTMLButtonElement;
      });
      fireEvent.click(button);
      await waitFor(() => {
        expect(toggleButton()?.getAttribute('aria-pressed')).toBe('true');
      });
      fireEvent.click(toggleButton() as HTMLButtonElement);
      await waitFor(() => {
        expect(toggleButton()?.getAttribute('aria-pressed')).toBe('false');
      });
    });
  });

  describe('panel settings applicability', () => {
    const APPLICABILITY_METADATA = JSON.stringify({
      metadataVersion: '1.0',
      app: { id: 'dev-harness', version: '0.1.0', title: 'Dev Harness' },
      tables: [
        {
          id: 'prices',
          type: 'source',
          key: ['symbol'],
          columns: [
            { id: 'symbol', type: 'string' },
            { id: 'price', type: 'decimal' },
          ],
        },
      ],
      panels: [
        {
          id: 'panel.prices',
          title: 'Prices',
          view: {
            type: 'table',
            table: 'prices',
            config: {
              columns: [{ ref: 'symbol' }, { ref: 'price' }],
              defaultSort: [{ column: 'symbol', dir: 'asc' }],
            },
          },
        },
        {
          id: 'panel.priceChart',
          title: 'Price Chart',
          view: {
            type: 'chart',
            table: 'prices',
            config: {
              chartType: 'gauge',
              gauge: { keyValue: 'AAPL', column: 'price', min: 0, max: 100 },
            },
          },
        },
      ],
      settings: [
        {
          id: 'grid.flashDurationMs',
          title: 'Flash duration',
          type: 'integer',
          default: 400,
          scopes: ['global', 'app', 'panel'],
        },
      ],
      menus: [{ id: 'menu.main', title: 'Market', items: [] }],
    });

    const openGear = async (panelId: string): Promise<void> => {
      const trigger = await waitFor(() => {
        const el = document.querySelector(`[data-panel-settings-trigger="${panelId}"]`);
        expect(el, `the gear for ${panelId} should be present`).not.toBeNull();
        return el as Element;
      });
      fireEvent.click(trigger);
    };
    // Scoped to the PANEL's own popover: antd keeps a closed popover mounted, so an unscoped query
    // returns the previous panel's rows too — and would have reported the chart panel offering the
    // grid setting whether the filter worked or not.
    const popoverRowIds = (panelId: string): string[] =>
      [...document.querySelectorAll(`[data-panel-settings="${panelId}"] [data-setting-row]`)].map(
        (el) => el.getAttribute('data-setting-row') ?? ''
      );

    it('offers a grid setting on a TABLE panel and withholds it from a chart panel', async () => {
      const conn = makeConnection();
      conn.setDefinition(APPLICABILITY_METADATA);
      render(<AppShell model={parseAppModel(APPLICABILITY_METADATA)} connection={conn.client} />);

      await openViaCatalog('Prices');
      await openGear('panel.prices');
      await waitFor(() => {
        expect(popoverRowIds('panel.prices')).toContain('grid.flashDurationMs');
      });
      // The chrome setting is there too — it always applies, whatever the panel hosts.
      expect(popoverRowIds('panel.prices')).toContain('chrome.panel-header.labelStyle');

      await openViaCatalog('Price Chart');
      await openGear('panel.priceChart');
      await waitFor(() => {
        // The gear survives (the chrome setting still applies) — but the grid one is gone.
        expect(popoverRowIds('panel.priceChart')).toContain('chrome.panel-header.labelStyle');
      });
      expect(popoverRowIds('panel.priceChart')).not.toContain('grid.flashDurationMs');
    });

    it('gives the builtin notifications panel no panel settings at all', async () => {
      // Its synthetic catalog entry carries a placeholder leaf with `type: 'table'`, which must NOT be
      // read as "this panel hosts a grid" — it never goes through mountPanel/PanelHeaderBar, so it has
      // no header, no gear, and nothing to consume a grid setting with.
      const conn = makeConnection();
      conn.setDefinition(APPLICABILITY_METADATA);
      render(
        <AppShell
          model={parseAppModel(APPLICABILITY_METADATA)}
          connection={conn.client}
          notificationBackends={{
            notifier: {
              show: () => undefined,
              showOverflow: () => undefined,
              dismissOverflow: () => undefined,
            },
            player: { play: () => undefined },
          }}
        />
      );
      await openViaCatalog('Notifications');
      await waitFor(() => {
        expect(screen.getByLabelText('Severity filter')).toBeInTheDocument();
      });
      expect(
        document.querySelector('[data-panel-settings-trigger="panel.sc-notifications"]')
      ).toBeNull();
    });
  });

  it('two panels keep independent overrides', () => {
    // The property the (window, panelId) identity exists for, at the service level.
    const svc = new SettingsService();
    svc.register({
      id: 'chrome.panel-header.labelStyle',
      title: 'Panel header label style',
      type: 'enum',
      default: 'both',
      values: ['icon', 'text', 'both'],
      scopes: ['global', 'app', 'panel'],
    });
    svc.applyExternal('panel', 'panel.a', [
      { id: 'chrome.panel-header.labelStyle', value: 'icon' },
    ]);
    svc.applyExternal('panel', 'panel.b', [
      { id: 'chrome.panel-header.labelStyle', value: 'text' },
    ]);
    expect(
      svc.accessor({ appId: 'a', panelId: 'panel.a' }).get('chrome.panel-header.labelStyle')
    ).toBe('icon');
    expect(
      svc.accessor({ appId: 'a', panelId: 'panel.b' }).get('chrome.panel-header.labelStyle')
    ).toBe('text');
    expect(
      svc.accessor({ appId: 'a', panelId: 'panel.c' }).get('chrome.panel-header.labelStyle')
    ).toBe('both');
  });
});

/**
 * The framework's **Columns** control (#230): the column chooser, reached from the view toolbar.
 *
 * The chooser itself lives in the grid and is covered there; what this pins is the shell half — the
 * control is offered on a TABLE and only a table, and pressing it reaches THAT view's grid.
 */
describe('AppShell — the Columns control (#230)', () => {
  const columnsButton = (): HTMLElement | null =>
    document.querySelector<HTMLElement>('[data-action="chrome.columns"]');

  /** A one-panel document whose single view is a table or a gauge — the only axis under test. */
  function def(viewType: 'table' | 'chart'): string {
    return JSON.stringify({
      // 1.20 (this issue); the action PIN MODEL needs 1.9+, without which no framework control can be
      // pinned into a view toolbar at all.
      metadataVersion: '1.20',
      app: { id: 'dev-harness', version: '0.1.0', title: 'Dev Harness' },
      tables: [{ id: 'prices', type: 'source', key: ['symbol'], columns: PRICES_COLUMNS }],
      panels: [
        {
          id: 'panel.prices',
          title: 'Prices',
          view:
            viewType === 'table'
              ? {
                  type: 'table',
                  table: 'prices',
                  config: {
                    columns: [{ ref: 'symbol' }, { ref: 'price' }],
                    defaultSort: [{ column: 'symbol', dir: 'asc' }],
                  },
                }
              : {
                  type: 'chart',
                  table: 'prices',
                  config: {
                    chartType: 'gauge',
                    gauge: { keyValue: 'AAPL', column: 'price', min: 0, max: 100 },
                  },
                },
        },
      ],
      menus: [
        { id: 'menu.main', title: 'Market', items: [{ type: 'builtin', action: 'notifications' }] },
      ],
    });
  }

  afterEach(() => {
    document.querySelector('.sc-col-menu')?.remove();
  });

  it('offers Columns on a table view and opens that view’s chooser', async () => {
    const definition = def('table');
    const conn = makeConnection();
    conn.setDefinition(definition);
    const mounted = render(<AppShell model={parseAppModel(definition)} connection={conn.client} />);
    await openViaCatalog('Prices');
    conn.emitSubscribed(PRICES_SCHEMA_ECHO);
    await waitFor(() => {
      expect(columnsButton()).not.toBeNull();
    });

    act(() => {
      columnsButton()?.click();
    });
    // The dispatch reached the VIEW's own grid — the shell never learns a grid or a sub id.
    const rows = [...document.querySelectorAll<HTMLElement>('.sc-col-menu-item[data-col]')];
    expect(rows.map((row) => row.dataset['col'])).toEqual(['symbol', 'price']);
    mounted.unmount();
  });

  /**
   * A chart has no column model, so the control is ABSENT rather than present-and-inert. "Is it a
   * table" is the whole condition — unlike Search, nothing about it needs the live schema, which is
   * why it can be model-derived and right from the first paint.
   */
  it('withholds Columns from a view with no columns', async () => {
    const definition = def('chart');
    const conn = makeConnection();
    conn.setDefinition(definition);
    const mounted = render(<AppShell model={parseAppModel(definition)} connection={conn.client} />);
    await openViaCatalog('Prices');
    conn.emitSubscribed(PRICES_SCHEMA_ECHO);
    expect(columnsButton()).toBeNull();
    mounted.unmount();
  });
});

/**
 * #288: a view's param-control strip renders through the shell's portal registry, keyed per VIEW
 * INSTANCE. A view id is unique only within its panel (it defaults to `view0`), so two panels
 * showing a view with the same id must still get one strip each. Keyed by the bare view id, the
 * second registration displaced the first, and one panel's strip rendered empty.
 */
describe('AppShell — param controls are keyed per panel (#288)', () => {
  beforeEach(() => {
    localStorage.clear();
  });

  const control = {
    kind: 'dropdown',
    label: 'Run',
    from: {
      table: 'runs',
      value: 'runId',
      label: 'name',
      orderBy: { column: 'name', direction: 'asc' },
      limit: 50,
    },
  };
  const tables = [
    {
      id: 'runs',
      type: 'source',
      key: ['runId'],
      columns: [
        { id: 'runId', type: 'string' },
        { id: 'name', type: 'string' },
      ],
      source: 's1',
    },
    {
      id: 'agents',
      type: 'source',
      key: ['agentId'],
      columns: [
        { id: 'agentId', type: 'string' },
        { id: 'runId', type: 'string' },
      ],
      source: 's1',
    },
  ];
  const panel = (id: string, view: Record<string, unknown>): Record<string, unknown> => ({
    id,
    title: id,
    view,
  });

  /** Mount the panels, then assert every one's strip rendered its control: one strip each, none empty. */
  async function expectAStripPerPanel(views: Array<Record<string, unknown>>): Promise<void> {
    const doc = {
      metadataVersion: '1.26',
      app: { id: 'dev-harness', version: '1' },
      dataSources: [{ id: 's1', plugin: 'p', adapterGroup: 'g' }],
      tables,
      panels: views.map((view, i) => panel(`panel.p${String(i)}`, view)),
      defaultWorkspace: { panels: views.map((_, i) => `panel.p${String(i)}`), links: {} },
    };
    const conn = makeConnection();
    conn.setDefinition(JSON.stringify(doc));
    const mounted = render(
      <AppShell model={parseAppModel(JSON.stringify(doc))} connection={conn.client} />
    );
    await waitFor(() => {
      const strips = [...document.querySelectorAll<HTMLElement>('.sc-param-controls')];
      expect(strips).toHaveLength(views.length);
      for (const strip of strips) {
        expect(strip.childElementCount).toBeGreaterThan(0);
      }
    });
    mounted.unmount();
  }

  const tableView = (id: string): Record<string, unknown> => ({
    id,
    type: 'table',
    table: 'agents',
    config: {},
    params: { run: { scopes: 'runId', control } },
  });

  it('the harness renders a strip per panel when the view ids differ (the control case)', async () => {
    // Without this, the two cases below would pass against a harness that renders no strip at all.
    await expectAStripPerPanel([tableView('a'), tableView('b')]);
  });

  it('two scoped TABLE views with the same view id in two panels each render their control', async () => {
    await expectAStripPerPanel([tableView('view0'), tableView('view0')]);
  });

  it('two RECORD views with the same view id in two panels each render their control', async () => {
    const view = {
      id: 'view0',
      type: 'record',
      table: 'runs',
      params: { run: { scopes: 'runId', control } },
    };
    await expectAStripPerPanel([view, view]);
  });
});
