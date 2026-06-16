import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import type {
  ConnectionClient,
  SubscribeSpec,
  SubscribedInfo,
  SubscriptionChannel,
} from '@soliscode/connection';
import { describe, expect, it, vi } from 'vitest';

import { AppShell } from './app-shell.js';
import { interpret } from './interpreter.js';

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
  views: [
    {
      id: 'view.prices',
      title: 'Prices',
      panelType: 'table',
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
  ],
  menus: [
    { id: 'menu.main', title: 'Market', items: [{ type: 'open-view', view: 'view.prices' }] },
  ],
});

interface SavedWorkspace {
  id: string;
  name: string;
  document: string;
}

/** A fake ConnectionClient that records subscribe specs + workspace ops and drives SUBSCRIBED. */
function makeConnection(savedDocument?: string): {
  client: ConnectionClient;
  subscribeSpecs: SubscribeSpec[];
  emitSubscribed: (info: SubscribedInfo) => void;
  saves: SavedWorkspace[];
  loadCount: () => number;
} {
  const subscribeSpecs: SubscribeSpec[] = [];
  const subscribedCbs = new Set<(info: SubscribedInfo) => void>();
  const saves: SavedWorkspace[] = [];
  let loads = 0;

  const client: ConnectionClient = {
    onStatus: () => () => {},
    status: () => ({ state: 'connected' }),
    onAuth: () => () => {},
    authState: () => 'authenticated',
    login: () => Promise.resolve(),
    logout: () => {},
    getMetadata: () =>
      Promise.resolve({ appId: '', version: '', etag: '', notModified: true, definition: '' }),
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
    subscribe: (spec: SubscribeSpec): SubscriptionChannel => {
      subscribeSpecs.push(spec);
      return {
        subId: subscribeSpecs.length,
        onSubscribed: (cb) => {
          subscribedCbs.add(cb);
          return () => subscribedCbs.delete(cb);
        },
        onDelta: () => () => {},
        onReject: () => () => {},
        onStatus: () => () => {},
        setViewport: vi.fn(),
        updateSort: vi.fn(),
        unsubscribe: vi.fn(),
      };
    },
  };

  return {
    client,
    subscribeSpecs,
    emitSubscribed: (info) => {
      for (const cb of subscribedCbs) {
        cb(info);
      }
    },
    saves,
    loadCount: () => loads,
  };
}

/** Flush queued microtasks (e.g. the workspaces.load().then that wires autosave). */
function flushMicrotasks(): Promise<void> {
  return new Promise((resolve) => {
    setTimeout(resolve, 0);
  });
}

describe('AppShell', () => {
  it('renders the menu bar and view catalog from the model', () => {
    const { client } = makeConnection();
    render(<AppShell model={interpret(METADATA)} connection={client} />);

    expect(screen.getByRole('navigation', { name: 'Application menu' })).toBeInTheDocument();
    expect(screen.getByText('Market')).toBeInTheDocument();
    expect(screen.getByRole('complementary', { name: 'View catalog' })).toBeInTheDocument();
    // Both the menu item and the catalog list reference the view by its title.
    expect(screen.getAllByRole('button', { name: 'Prices' }).length).toBeGreaterThanOrEqual(2);
  });

  it('opens a table view: subscribes with the view spec and builds the grid from its columns', async () => {
    const { client, subscribeSpecs, emitSubscribed } = makeConnection();
    render(<AppShell model={interpret(METADATA)} connection={client} />);

    const openButton = screen.getAllByRole('button', { name: 'Prices' })[0];
    expect(openButton).toBeDefined();

    // Click immediately — before Dockview's onReady has wired the controller. The shell queues the
    // request and flushes it on ready, so a single eager click still opens the view (no dropped click).
    fireEvent.click(openButton as HTMLElement);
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
    render(<AppShell model={interpret(METADATA)} connection={client} />);
    await waitFor(() => {
      expect(loadCount()).toBe(1);
    });
  });

  it('autosaves the layout after a view is opened, and restores it on a fresh shell', async () => {
    // Phase 1: open a view and capture the autosaved workspace document.
    const first = makeConnection();
    const view = render(<AppShell model={interpret(METADATA)} connection={first.client} />);
    await waitFor(() => {
      expect(first.loadCount()).toBe(1);
    });
    await flushMicrotasks(); // let the load().then wire autosave before we make a change

    const openButton = screen.getAllByRole('button', { name: 'Prices' })[0];
    fireEvent.click(openButton as HTMLElement);

    await waitFor(
      () => {
        expect(first.saves.length).toBeGreaterThan(0);
      },
      { timeout: 3000 }
    );
    const savedDocument = first.saves.at(-1)?.document ?? '';
    // The persisted layout is the serialized dock tree carrying the opened view's content id.
    expect(savedDocument).toContain('view.prices');
    view.unmount();

    // Phase 2: a fresh shell handed that saved document restores the view — no click needed.
    const second = makeConnection(savedDocument);
    render(<AppShell model={interpret(METADATA)} connection={second.client} />);
    await waitFor(
      () => {
        expect(second.subscribeSpecs.map((s) => s.tableRef)).toContain('prices');
      },
      { timeout: 3000 }
    );
  });
});
