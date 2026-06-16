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

/** A fake ConnectionClient that records subscribe specs and lets the test drive SUBSCRIBED. */
function makeConnection(): {
  client: ConnectionClient;
  subscribeSpecs: SubscribeSpec[];
  emitSubscribed: (info: SubscribedInfo) => void;
} {
  const subscribeSpecs: SubscribeSpec[] = [];
  const subscribedCbs = new Set<(info: SubscribedInfo) => void>();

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
      save: () => Promise.resolve(undefined),
      load: () => Promise.resolve(undefined),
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
  };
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
});
