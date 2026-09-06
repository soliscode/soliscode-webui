import type { GridFilterClause } from '@soliscode/components';
import type { ConnectionClient, Context, PanelRow } from '@soliscode/connection';
import type { LinkMembership } from '@soliscode/layout';
import { describe, expect, it, vi } from 'vitest';

import { createLinkCoordinator, wireViewLinking } from './link-coordinator.js';
import { createPanelLinkOverlay } from './panel-link-overlay.js';
import { createPanelSelection, type SelectionEvent } from './panel-selection.js';

function fakeConnection() {
  let contextCb: ((context: Context) => void) | undefined;
  const broadcast = vi.fn();
  const recordMetric = vi.fn();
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
    recordMetric,
  } as unknown as ConnectionClient;
  return {
    connection,
    broadcast,
    recordMetric,
    deliver: (context: Context) => contextCb?.(context),
  };
}

/** A controllable LinkMembership: one current channel + subscribers (drives emit-gating + clear). */
function fakeMembership(initial = 'red') {
  let current = initial;
  const subs = new Set<(panelId: string, channel: string) => void>();
  const membership: LinkMembership = {
    channels: [],
    get: () => current,
    set: (panelId, channel) => {
      current = channel;
      for (const cb of subs) {
        cb(panelId, channel);
      }
    },
    subscribe: (cb) => {
      subs.add(cb);
      return () => subs.delete(cb);
    },
  };
  return membership;
}

const row = (fields: Record<string, PanelRow['fields'][string]>): PanelRow => ({
  key: String(fields['symbol'] ?? ''),
  index: 0,
  fields,
});

const emitInstrument = {
  emits: [{ trigger: 'selection', type: 'fdc3.instrument', fields: { 'id.ticker': 'symbol' } }],
  consumes: [],
};

describe('link coordinator + wireViewLinking', () => {
  it('emit: a reported user selection broadcasts the context and records a metric (when linked)', () => {
    const { connection, broadcast, recordMetric } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.prices', fakeMembership('red'));
    const selection = createPanelSelection();
    wireViewLinking(emitInstrument, selection, createPanelLinkOverlay(), coordinator);

    selection.report({ rowKey: 'AAPL', row: row({ symbol: 'AAPL', price: 100 }) });

    expect(broadcast).toHaveBeenCalledWith('panel.prices', 'red', {
      type: 'fdc3.instrument',
      id: { ticker: 'AAPL' },
    });
    expect(recordMetric).toHaveBeenCalledWith('client.link.broadcasts', 1);
  });

  it('emit: an UNLINKED panel broadcasts nothing (no wire chatter, no metric)', () => {
    const { connection, broadcast, recordMetric } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeMembership('none'));
    const selection = createPanelSelection();
    wireViewLinking(emitInstrument, selection, createPanelLinkOverlay(), coordinator);

    selection.report({ rowKey: 'AAPL', row: row({ symbol: 'AAPL' }) });

    expect(broadcast).not.toHaveBeenCalled();
    expect(recordMetric).not.toHaveBeenCalled();
  });

  it('emit: no-op for a keyless selection / skips a column absent from the row', () => {
    const { connection, broadcast } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeMembership('red'));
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
      createPanelLinkOverlay(),
      coordinator
    );

    selection.report({ point: { x: 1 } });
    expect(broadcast).not.toHaveBeenCalled();

    selection.report({ rowKey: 'AAPL', row: row({ symbol: 'AAPL' }) }); // no `isin` column
    expect(broadcast).toHaveBeenCalledWith('p', 'red', {
      type: 'fdc3.instrument',
      id: { ticker: 'AAPL' },
    });
  });

  it('consume highlight: an incoming context selects the matching row via applyLink', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.chart', fakeMembership('red'));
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
      createPanelLinkOverlay(),
      coordinator
    );

    deliver({ type: 'fdc3.instrument', id: { ticker: 'MSFT' } });

    // The highlight maps to a FIELD match (the consume column ← the context value), not a row key — so
    // it follows on a table keyed by something other than the linked field too.
    expect(applied).toEqual([{ match: { field: 'symbol', value: 'MSFT' } }]);
  });

  it('consume filter: an incoming context applies a link filter overlay (column = context value)', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.blotter', fakeMembership('red'));
    const overlay = createPanelLinkOverlay();
    const applied: (GridFilterClause[] | null)[] = [];
    overlay.onApplyFilter((clauses) => applied.push(clauses));
    wireViewLinking(
      {
        emits: [],
        consumes: [
          { type: 'fdc3.instrument', reaction: 'filter', fields: { symbol: 'id.ticker' } },
        ],
      },
      createPanelSelection(),
      overlay,
      coordinator
    );

    deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } });

    expect(applied).toEqual([[{ column: 'symbol', op: 'eq', values: ['AAPL'] }]]);
  });

  it('consume resubscribe: routes through the overlay too (the chart re-scopes its subscription)', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.chart', fakeMembership('red'));
    const overlay = createPanelLinkOverlay();
    const applied: (GridFilterClause[] | null)[] = [];
    overlay.onApplyFilter((clauses) => applied.push(clauses));
    wireViewLinking(
      {
        emits: [],
        consumes: [
          { type: 'fdc3.instrument', reaction: 'resubscribe', fields: { symbol: 'id.ticker' } },
        ],
      },
      createPanelSelection(),
      overlay,
      coordinator
    );

    deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } });

    expect(applied).toEqual([[{ column: 'symbol', op: 'eq', values: ['AAPL'] }]]);
  });

  it('clear-on-unlink: leaving the channel clears a standing filter overlay', () => {
    const { connection, deliver } = fakeConnection();
    const membership = fakeMembership('red');
    const coordinator = createLinkCoordinator(connection, 'panel.blotter', membership);
    const overlay = createPanelLinkOverlay();
    const applied: (GridFilterClause[] | null)[] = [];
    overlay.onApplyFilter((clauses) => applied.push(clauses));
    wireViewLinking(
      {
        emits: [],
        consumes: [
          { type: 'fdc3.instrument', reaction: 'filter', fields: { symbol: 'id.ticker' } },
        ],
      },
      createPanelSelection(),
      overlay,
      coordinator
    );

    deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } });
    membership.set('panel.blotter', 'none'); // unlink → coordinator fires onClear

    expect(applied).toEqual([[{ column: 'symbol', op: 'eq', values: ['AAPL'] }], null]);
  });

  it('consume: ignores a context whose type matches no consume rule', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeMembership('red'));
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
      createPanelLinkOverlay(),
      coordinator
    );

    deliver({ type: 'fdc3.timeRange', range: '1D' });

    expect(applied).toHaveLength(0);
  });

  it('dispose stops delivering context to consumers', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeMembership('red'));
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
      createPanelLinkOverlay(),
      coordinator
    );

    coordinator.dispose();
    deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } });

    expect(applied).toHaveLength(0);
  });

  it('wireViewLinking is a no-op for a view with no linking', () => {
    const { connection, broadcast } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeMembership('red'));
    const selection = createPanelSelection();
    const dispose = wireViewLinking(undefined, selection, createPanelLinkOverlay(), coordinator);
    selection.report({ rowKey: 'AAPL', row: row({ symbol: 'AAPL' }) });
    expect(broadcast).not.toHaveBeenCalled();
    expect(() => {
      dispose();
    }).not.toThrow();
  });
});
