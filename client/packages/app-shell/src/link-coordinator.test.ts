import type { ConnectionClient, Context, PanelRow } from '@soliscode/connection';
import { describe, expect, it, vi } from 'vitest';

import { createLinkCoordinator, wireViewLinking } from './link-coordinator.js';
import { createPanelSelection, type SelectionEvent } from './panel-selection.js';

function fakeConnection() {
  let contextCb: ((context: Context) => void) | undefined;
  const broadcast = vi.fn();
  const connection = {
    linkBus: {
      join: vi.fn(),
      leave: vi.fn(),
      broadcast,
      onContext: (_panelId: string, cb: (context: Context) => void) => {
        contextCb = cb;
        return () => {
          contextCb = undefined;
        };
      },
    },
  } as unknown as ConnectionClient;
  return { connection, broadcast, deliver: (context: Context) => contextCb?.(context) };
}

const row = (fields: Record<string, PanelRow['fields'][string]>): PanelRow => ({
  key: String(fields['symbol'] ?? ''),
  index: 0,
  fields,
});

describe('link coordinator + wireViewLinking', () => {
  it('emit: a reported user selection broadcasts a context built from the field map', () => {
    const { connection, broadcast } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.prices');
    const selection = createPanelSelection();
    wireViewLinking(
      {
        emits: [
          { trigger: 'selection', type: 'fdc3.instrument', fields: { 'id.ticker': 'symbol' } },
        ],
        consumes: [],
      },
      selection,
      coordinator
    );

    selection.report({ rowKey: 'AAPL', row: row({ symbol: 'AAPL', price: 100 }) });

    // The dotted context path becomes a nested object; only the mapped column is read.
    expect(broadcast).toHaveBeenCalledWith('panel.prices', {
      type: 'fdc3.instrument',
      id: { ticker: 'AAPL' },
    });
  });

  it('emit: no-op for a keyless (point) selection with no row', () => {
    const { connection, broadcast } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p');
    const selection = createPanelSelection();
    wireViewLinking(
      {
        emits: [
          { trigger: 'selection', type: 'fdc3.instrument', fields: { 'id.ticker': 'symbol' } },
        ],
        consumes: [],
      },
      selection,
      coordinator
    );
    selection.report({ point: { x: 1 } });
    expect(broadcast).not.toHaveBeenCalled();
  });

  it('consume highlight: an incoming context selects the matching row via applyLink', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.chart');
    const selection = createPanelSelection();
    const applied: SelectionEvent[] = [];
    selection.onApply((s) => applied.push(s));
    wireViewLinking(
      {
        emits: [],
        consumes: [
          { type: 'fdc3.instrument', reaction: 'highlight', fields: { symbol: 'id.ticker' } },
        ],
      },
      selection,
      coordinator
    );

    deliver({ type: 'fdc3.instrument', id: { ticker: 'MSFT' } });

    expect(applied).toEqual([{ rowKey: 'MSFT' }]);
  });

  it('consume: ignores a context whose type matches no consume rule', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p');
    const selection = createPanelSelection();
    const applied: SelectionEvent[] = [];
    selection.onApply((s) => applied.push(s));
    wireViewLinking(
      {
        emits: [],
        consumes: [
          { type: 'fdc3.instrument', reaction: 'highlight', fields: { symbol: 'id.ticker' } },
        ],
      },
      selection,
      coordinator
    );

    deliver({ type: 'fdc3.timeRange', range: '1D' });

    expect(applied).toHaveLength(0);
  });

  it('consume: ignores non-highlight reactions (filter/resubscribe land in slice 5b)', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p');
    const selection = createPanelSelection();
    const applied: SelectionEvent[] = [];
    selection.onApply((s) => applied.push(s));
    wireViewLinking(
      {
        emits: [],
        consumes: [
          { type: 'fdc3.instrument', reaction: 'filter', fields: { symbol: 'id.ticker' } },
        ],
      },
      selection,
      coordinator
    );

    deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } });

    expect(applied).toHaveLength(0); // a filter reaction has no highlight effect yet
  });

  it('emit: skips a mapped column absent from the selected row', () => {
    const { connection, broadcast } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p');
    const selection = createPanelSelection();
    wireViewLinking(
      {
        emits: [
          {
            trigger: 'selection',
            type: 'fdc3.instrument',
            fields: { 'id.ticker': 'symbol', 'id.isin': 'isin' },
          },
        ],
        consumes: [],
      },
      selection,
      coordinator
    );

    selection.report({ rowKey: 'AAPL', row: row({ symbol: 'AAPL' }) }); // no `isin` column

    expect(broadcast).toHaveBeenCalledWith('p', {
      type: 'fdc3.instrument',
      id: { ticker: 'AAPL' },
    });
  });

  it('dispose stops delivering context to consumers', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p');
    const selection = createPanelSelection();
    const applied: SelectionEvent[] = [];
    selection.onApply((s) => applied.push(s));
    wireViewLinking(
      {
        emits: [],
        consumes: [
          { type: 'fdc3.instrument', reaction: 'highlight', fields: { symbol: 'id.ticker' } },
        ],
      },
      selection,
      coordinator
    );

    coordinator.dispose();
    deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } });

    expect(applied).toHaveLength(0);
  });

  it('wireViewLinking is a no-op for a view with no linking', () => {
    const { connection, broadcast } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p');
    const selection = createPanelSelection();
    const dispose = wireViewLinking(undefined, selection, coordinator);
    selection.report({ rowKey: 'AAPL', row: row({ symbol: 'AAPL' }) });
    expect(broadcast).not.toHaveBeenCalled();
    expect(() => {
      dispose();
    }).not.toThrow();
  });
});
