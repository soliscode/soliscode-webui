import type { GridFilterClause } from '@soliscode/components';
import type { ConnectionClient, Context, PanelRow } from '@soliscode/connection';
import { describe, expect, it, vi } from 'vitest';

import { createLinkCoordinator, wireViewLinking, type KeptPort } from './link-coordinator.js';
import type { KeptEntry } from './link-kept.js';
import type { ConsumeRule } from './interpreter.js';
import { channelForInstance, type PanelLinks } from './panel-links.js';
import { createPanelLinkOverlay } from './panel-link-overlay.js';
import { createPanelSelection, type SelectionEvent } from './panel-selection.js';

function fakeConnection() {
  let contextCb: ((context: Context, cause: string, channel: string) => void) | undefined;
  const broadcast = vi.fn();
  const event = vi.fn();
  const recordMetric = vi.fn();
  const connection = {
    linkBus: {
      join: vi.fn(),
      leave: vi.fn(),
      broadcast,
      event,
      onContext: (
        _panelId: string,
        cb: (context: Context, cause: string, channel: string) => void
      ) => {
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
    event,
    recordMetric,
    /** Deliver a context AS a named source, the way the bus stamps the channel it arrived on. */
    deliver: (context: Context, source = 'i-source') =>
      contextCb?.(context, 'user', channelForInstance(source)),
  };
}

/** A controllable {@link PanelLinks}: one own instance + a mutable source list. */
// `null`, not `undefined`, for "this panel has no identity yet": passing `undefined` to an optional
// parameter selects its DEFAULT, so the no-identity case would silently become the ordinary one.
function fakeLinks(sources: string[] = ['i-source'], ownInstance: string | null = 'i-self') {
  let current = [...sources];
  const subs = new Set<(panelId: string) => void>();
  const links: PanelLinks = {
    ownChannel: () => (ownInstance === null ? undefined : channelForInstance(ownInstance)),
    sources: () => current,
    link: () => undefined,
    unlinkAll: () => undefined,
    applyCut: () => undefined,
    seed: () => undefined,
    reconcile: () => undefined,
    subscribe: (cb) => {
      subs.add(cb);
      return () => subs.delete(cb);
    },
  };
  return {
    links,
    /** Change the source set, as a link/unlink would, and notify. */
    setSources: (next: string[], panelId: string) => {
      current = next;
      for (const cb of subs) {
        cb(panelId);
      }
    },
  };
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
    const coordinator = createLinkCoordinator(connection, 'panel.prices', fakeLinks().links);
    const selection = createPanelSelection();
    wireViewLinking(emitInstrument, selection, createPanelLinkOverlay(), coordinator);

    selection.report({ rowKey: 'AAPL', row: row({ symbol: 'AAPL', price: 100 }) });

    expect(broadcast).toHaveBeenCalledWith('panel.prices', channelForInstance('i-self'), {
      type: 'fdc3.instrument',
      id: { ticker: 'AAPL' },
    });
    expect(recordMetric).toHaveBeenCalledWith('client.link.broadcasts', 1);
  });

  it('emit: a panel with NO SOURCES still broadcasts — it owns its channel (ADR-0031)', () => {
    // Under channels this was the "unlinked, so silent" case. Under direct links a panel's
    // memberships are its INBOUND sources, so the canonical source — a watchlist nobody feeds — has
    // none, and gating emit on them would make it silent forever. The bus retains on its own channel
    // even with no members, so the first panel to link syncs immediately.
    const { connection, broadcast, recordMetric } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeLinks([]).links);
    const selection = createPanelSelection();
    wireViewLinking(emitInstrument, selection, createPanelLinkOverlay(), coordinator);

    selection.report({ rowKey: 'AAPL', row: row({ symbol: 'AAPL' }) });

    expect(broadcast).toHaveBeenCalledWith('p', channelForInstance('i-self'), expect.anything());
    expect(recordMetric).toHaveBeenCalledWith('client.link.broadcasts', 1);
  });

  it('emit: a panel with no IDENTITY yet broadcasts nothing', () => {
    const { connection, broadcast, recordMetric } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeLinks([], null).links);
    const selection = createPanelSelection();
    wireViewLinking(emitInstrument, selection, createPanelLinkOverlay(), coordinator);

    selection.report({ rowKey: 'AAPL', row: row({ symbol: 'AAPL' }) });

    expect(broadcast).not.toHaveBeenCalled();
    expect(recordMetric).not.toHaveBeenCalled();
  });

  it('emit: no-op for a keyless selection / skips a column absent from the row', () => {
    const { connection, broadcast } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeLinks().links);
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
    expect(broadcast).toHaveBeenCalledWith('p', channelForInstance('i-self'), {
      type: 'fdc3.instrument',
      id: { ticker: 'AAPL' },
    });
  });

  it('consume highlight: an incoming context selects the matching row via applyLink', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.chart', fakeLinks().links);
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
    const coordinator = createLinkCoordinator(connection, 'panel.blotter', fakeLinks().links);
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
    const coordinator = createLinkCoordinator(connection, 'panel.chart', fakeLinks().links);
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

  it('unlinking the only source clears the standing filter overlay', () => {
    const { connection, deliver } = fakeConnection();
    const { links, setSources } = fakeLinks(['i-source']);
    const coordinator = createLinkCoordinator(connection, 'panel.blotter', links);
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
    setSources([], 'panel.blotter'); // unlink → the coordinator recomputes from what is left

    expect(applied).toEqual([[{ column: 'symbol', op: 'eq', values: ['AAPL'] }], null]);
  });

  describe('fan-in: several sources at once (ADR-0031)', () => {
    function overlayHarness(sources: string[]) {
      const { connection, deliver } = fakeConnection();
      const { links, setSources } = fakeLinks(sources);
      const coordinator = createLinkCoordinator(connection, 'panel.blotter', links);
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
      return { deliver, setSources, applied };
    }

    it('most recent arrival wins, whichever source it came from', () => {
      const { deliver, applied } = overlayHarness(['i-a', 'i-b']);

      deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } }, 'i-a');
      deliver({ type: 'fdc3.instrument', id: { ticker: 'MSFT' } }, 'i-b');

      expect(applied.at(-1)).toEqual([{ column: 'symbol', op: 'eq', values: ['MSFT'] }]);
    });

    it('unlinking one source falls back to what the OTHERS said — not to nothing', () => {
      // The rule that makes fan-in usable, and the one a naive implementation gets wrong: clearing
      // the overlay and re-joining to trigger the bus replay would arrive in source ADD order rather
      // than recency, and would leave the overlay empty across an async round trip — during which a
      // `resubscribe` chart re-subscribes UNFILTERED, i.e. fetches everything.
      const { deliver, setSources, applied } = overlayHarness(['i-a', 'i-b']);

      deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } }, 'i-a');
      deliver({ type: 'fdc3.instrument', id: { ticker: 'MSFT' } }, 'i-b');
      setSources(['i-a'], 'panel.blotter'); // stop following b

      expect(applied.at(-1)).toEqual([{ column: 'symbol', op: 'eq', values: ['AAPL'] }]);
      // And never blanked on the way: a null in between is the full-history-fetch window.
      expect(applied).not.toContain(null);
    });

    it('clears only when the LAST contributing source goes', () => {
      const { deliver, setSources, applied } = overlayHarness(['i-a']);

      deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } }, 'i-a');
      setSources([], 'panel.blotter');

      expect(applied.at(-1)).toBeNull();
    });

    it('a source that never spoke contributes nothing when it leaves', () => {
      const { deliver, setSources, applied } = overlayHarness(['i-a', 'i-quiet']);

      deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } }, 'i-a');
      const before = applied.length;
      setSources(['i-a'], 'panel.blotter');

      // A recompute still runs, but an UNCHANGED overlay is not re-applied (ADR-0050 D2): a repeat
      // makes a single-series chart re-point, and the server sends no diff to refill it.
      expect(applied.at(-1)).toEqual([{ column: 'symbol', op: 'eq', values: ['AAPL'] }]);
      expect(applied.length).toBe(before);
    });
  });

  it('the overlay UNIONS two types, which single-source behaviour did not', () => {
    // Under channels each context REPLACED the overlay, so a view consuming two types kept only the
    // last to arrive. Computing the overlay from a per-(type, source) table changes that on purpose:
    // both types contribute at once. It is the deliberate behaviour change hiding inside the fan-in
    // rule, and it is invisible in any single-rule test.
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeLinks(['i-a']).links);
    const overlay = createPanelLinkOverlay();
    const applied: (GridFilterClause[] | null)[] = [];
    overlay.onApplyFilter((clauses) => applied.push(clauses));
    wireViewLinking(
      {
        emits: [],
        consumes: [
          { type: 'fdc3.instrument', reaction: 'filter', fields: { symbol: 'id.ticker' } },
          { type: 'fdc3.country', reaction: 'filter', fields: { country: 'id.iso' } },
        ],
      },
      createPanelSelection(),
      overlay,
      coordinator
    );

    deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } }, 'i-a');
    deliver({ type: 'fdc3.country', id: { iso: 'US' } }, 'i-a');

    expect(applied.at(-1)).toEqual([
      { column: 'symbol', op: 'eq', values: ['AAPL'] },
      { column: 'country', op: 'eq', values: ['US'] },
    ]);
  });

  it('a highlight-only view never touches the overlay', () => {
    // `clearsOverlay` guards the recompute. Without it a view that only highlights would push an
    // empty filter over the user's own — a link silently narrowing a grid nobody asked to filter.
    const { connection, deliver } = fakeConnection();
    const { links, setSources } = fakeLinks(['i-a']);
    const coordinator = createLinkCoordinator(connection, 'p', links);
    const overlay = createPanelLinkOverlay();
    const applied: (GridFilterClause[] | null)[] = [];
    overlay.onApplyFilter((clauses) => applied.push(clauses));
    wireViewLinking(
      {
        emits: [],
        consumes: [
          { type: 'fdc3.instrument', reaction: 'highlight', fields: { symbol: 'id.ticker' } },
        ],
      },
      createPanelSelection(),
      overlay,
      coordinator
    );

    deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } }, 'i-a');
    setSources([], 'p');

    expect(applied).toEqual([]);
  });

  it('ignores a source change announced for a DIFFERENT panel', () => {
    // One coordinator per panel, one shared notification stream. Without the panel filter, any other
    // panel's link change would recompute this one's overlay from a source set that is not its own.
    const { connection, deliver } = fakeConnection();
    const { links, setSources } = fakeLinks(['i-a']);
    const coordinator = createLinkCoordinator(connection, 'panel.blotter', links);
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

    deliver({ type: 'fdc3.instrument', id: { ticker: 'AAPL' } }, 'i-a');
    const before = applied.length;
    setSources([], 'panel.someone-else'); // a different panel unlinked everything

    expect(applied).toHaveLength(before); // no recompute here
    expect(applied.at(-1)).toEqual([{ column: 'symbol', op: 'eq', values: ['AAPL'] }]);
  });

  it('consume: ignores a context whose type matches no consume rule', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeLinks().links);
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
    const coordinator = createLinkCoordinator(connection, 'p', fakeLinks().links);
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
    const coordinator = createLinkCoordinator(connection, 'p', fakeLinks().links);
    const selection = createPanelSelection();
    const dispose = wireViewLinking(undefined, selection, createPanelLinkOverlay(), coordinator);
    selection.report({ rowKey: 'AAPL', row: row({ symbol: 'AAPL' }) });
    expect(broadcast).not.toHaveBeenCalled();
    expect(() => {
      dispose();
    }).not.toThrow();
  });
});

describe('the `parameter` reaction (ADR-0033)', () => {
  const consumeParam = (fields: Record<string, string>) => ({
    emits: [],
    consumes: [{ type: 'org.soliscode.process', reaction: 'parameter' as const, fields }],
  });
  /** A sink that records every write, so a test can assert what arrived AND how many times. */
  const sink = (): {
    set: (v: Readonly<Record<string, string>>) => void;
    writes: Record<string, string>[];
  } => {
    const writes: Record<string, string>[] = [];
    return { set: (v) => writes.push({ ...v }), writes };
  };

  it('writes the mapped params from an arriving context', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeLinks().links);
    const params = sink();
    wireViewLinking(
      consumeParam({ pid: 'id.pid' }),
      createPanelSelection(),
      createPanelLinkOverlay(),
      coordinator,
      undefined,
      params
    );

    deliver({ type: 'org.soliscode.process', id: { pid: '4821' } });
    expect(params.writes).toEqual([{ pid: '4821' }]);
  });

  it('reads a NUMERIC context value — a pid arrives as a number in any honest payload', () => {
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeLinks().links);
    const params = sink();
    wireViewLinking(
      consumeParam({ pid: 'id.pid' }),
      createPanelSelection(),
      createPanelLinkOverlay(),
      coordinator,
      undefined,
      params
    );

    // Cast because `Context.id` is typed `Record<string, string>` — the wire is JSON and a producer
    // that writes a number is well within it, which is the case this test exists for.
    deliver({ type: 'org.soliscode.process', id: { pid: 4821 } } as unknown as Context);
    expect(params.writes).toEqual([{ pid: '4821' }]);
  });

  it('applies EVERY mapped param in ONE write — a composite key changes together', () => {
    // Two writes would open a subscription scoped to a half-updated key between them, which matches
    // nothing or, worse, matches the wrong record for one frame.
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeLinks().links);
    const params = sink();
    wireViewLinking(
      consumeParam({ pid: 'id.pid', started: 'id.startTime' }),
      createPanelSelection(),
      createPanelLinkOverlay(),
      coordinator,
      undefined,
      params
    );

    deliver({ type: 'org.soliscode.process', id: { pid: '4821', startTime: '1000' } });
    expect(params.writes).toEqual([{ pid: '4821', started: '1000' }]);
  });

  it('leaves EVERY param unchanged when ONE is unmappable', () => {
    // All-or-nothing, unlike the `filter` reaction beside it, which skips an unreadable field and
    // applies the rest. A filter clause missing from an overlay narrows less; a param missing from a
    // composite key composes a scope out of two different contexts — half of what just arrived and
    // half of what was there before, which is a record that never existed.
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeLinks().links);
    const params = sink();
    wireViewLinking(
      consumeParam({ pid: 'id.pid', started: 'id.startTime' }),
      createPanelSelection(),
      createPanelLinkOverlay(),
      coordinator,
      undefined,
      params
    );

    deliver({ type: 'org.soliscode.process', id: { pid: '4821' } });
    expect(params.writes).toEqual([]);
  });

  it('does NOT withdraw a param when the source that set it goes away', () => {
    // The param is source-agnostic and outlives the link (ADR-0033 §1): cutting a source must not
    // blank the record the user is reading. The overlay reactions beside it do the opposite, and
    // deliberately — this asserts the difference rather than assuming it.
    const { connection, deliver } = fakeConnection();
    const links = fakeLinks();
    const coordinator = createLinkCoordinator(connection, 'p', links.links);
    const params = sink();
    wireViewLinking(
      consumeParam({ pid: 'id.pid' }),
      createPanelSelection(),
      createPanelLinkOverlay(),
      coordinator,
      undefined,
      params
    );

    deliver({ type: 'org.soliscode.process', id: { pid: '4821' } });
    links.setSources([], 'p');
    expect(params.writes).toEqual([{ pid: '4821' }]); // one write, and nothing withdrawing it
  });

  it('is inert when the view supplies no sink — a param rule with nothing to write', () => {
    // The shape a document the server rejected takes on a client that has it anyway: parsed, and
    // then unable to do anything.
    const { connection, deliver } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'p', fakeLinks().links);
    expect(() => {
      wireViewLinking(
        consumeParam({ pid: 'id.pid' }),
        createPanelSelection(),
        createPanelLinkOverlay(),
        coordinator
      );
      deliver({ type: 'org.soliscode.process', id: { pid: '4821' } });
    }).not.toThrow();
  });
});

describe('framework panel events (ADR-0032)', () => {
  const ORIGIN = { viewId: 'grid', tableRef: 'prices', keyColumns: ['sym'] };
  const row = (sym: string): PanelRow => ({ key: `s3:${sym}`, index: 0, fields: { sym } });

  it('emits for a view that declares NO linking at all — the panel this feature exists to observe', () => {
    // The gate that had to move. `wireViewLinking` returned immediately for a view with no
    // `linking` block, and a panel with no declared emits is exactly the one a developer is trying
    // to diagnose. Wiring the framework event inside that early return would have made the feature
    // work only where it was least needed.
    const { connection, event } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.prices', fakeLinks().links);
    const selection = createPanelSelection();
    wireViewLinking(undefined, selection, createPanelLinkOverlay(), coordinator, ORIGIN);

    selection.report({ rowKey: 's3:AAPL', row: row('AAPL') });

    expect(event).toHaveBeenCalledTimes(1);
    const [, , context] = event.mock.calls[0] as [string, string, Record<string, unknown>];
    expect(context['type']).toBe('chrome.panel.selection');
    expect(context['origin']).toEqual({
      panelId: 'panel.prices',
      viewId: 'grid',
      tableRef: 'prices',
    });
  });

  it('reads the declared key columns back, so the payload is not only an opaque encoding', () => {
    // `row.key` is server-internal (`s6:Energy` for an aggregate; a 0x01 delimiter in the SQL
    // plugin). Under "the log shows exactly the payload" a key-only event would teach the reader an
    // encoding rather than a fact.
    const { connection, event } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.prices', fakeLinks().links);
    const selection = createPanelSelection();
    wireViewLinking(undefined, selection, createPanelLinkOverlay(), coordinator, ORIGIN);

    selection.report({ rowKey: 's3:AAPL', row: row('AAPL') });

    const [, , context] = event.mock.calls[0] as [string, string, Record<string, unknown>];
    expect(context['row']).toEqual({ key: 's3:AAPL', fields: { sym: 'AAPL' } });
  });

  it('omits a key column ABSENT from the row rather than guessing it', () => {
    // An aggregate drops a null group column while the key encoding still renders it, so the two
    // genuinely disagree. `row.fields` is a best-effort READING; `row.key` stays the identity.
    const { connection, event } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.prices', fakeLinks().links);
    const selection = createPanelSelection();
    wireViewLinking(undefined, selection, createPanelLinkOverlay(), coordinator, {
      ...ORIGIN,
      keyColumns: ['sym', 'sector'],
    });

    selection.report({ rowKey: 's3:AAPLs0:', row: row('AAPL') });

    const [, , context] = event.mock.calls[0] as [string, string, { row: { fields: unknown } }];
    expect(context.row.fields).toEqual({ sym: 'AAPL' });
  });

  it('omits a BYTES key column, which has no readable representation', () => {
    // ADR-0032 names this case, and it was unpinned. The coercion is an allow-list shared with the
    // context path rather than a `!(x instanceof Uint8Array)` deny-list, so a future `FieldVal`
    // member is omitted rather than rendered as "null" or "[object Object]".
    const { connection, event } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.prices', fakeLinks().links);
    const selection = createPanelSelection();
    wireViewLinking(undefined, selection, createPanelLinkOverlay(), coordinator, {
      ...ORIGIN,
      keyColumns: ['sym', 'blob'],
    });

    selection.report({
      rowKey: 'k',
      row: { key: 'k', index: 0, fields: { sym: 'AAPL', blob: new Uint8Array([1, 2]) } },
    });

    const [, , context] = event.mock.calls[0] as [string, string, { row: { fields: unknown } }];
    expect(context.row.fields).toEqual({ sym: 'AAPL' });
  });

  it('does NOT emit for a link-origin selection — the loop this would otherwise create', () => {
    // `applyLink` never reaches `onReport`, so a linked pair cannot emit at each other forever.
    // That property is structural rather than a check, which is exactly why it needs a test: a
    // refactor that sourced this from the selection SET would echo a panel's own reactions.
    const { connection, event } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.prices', fakeLinks().links);
    const selection = createPanelSelection();
    wireViewLinking(undefined, selection, createPanelLinkOverlay(), coordinator, ORIGIN);

    selection.applyLink({ rowKey: 's3:AAPL', row: row('AAPL') });

    expect(event).not.toHaveBeenCalled();
  });

  it('is not counted by client.link.broadcasts — an event is not a broadcast', () => {
    // Doc 10 carries a note explaining that counter's ONE meaning change at ADR-0031. Folding a
    // much larger population into it would make the note wrong rather than merely incomplete.
    const { connection, event, recordMetric } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.prices', fakeLinks().links);
    const selection = createPanelSelection();
    wireViewLinking(undefined, selection, createPanelLinkOverlay(), coordinator, ORIGIN);

    selection.report({ rowKey: 's3:AAPL', row: row('AAPL') });

    expect(event).toHaveBeenCalledTimes(1);
    // Named rather than "no metric at all": a legitimate `client.link.events` counter in a later
    // slice must not fail this test for the wrong reason.
    expect(recordMetric).not.toHaveBeenCalledWith('client.link.broadcasts', expect.anything());
  });

  it('emits NOTHING when the view is not a table — no origin, no event', () => {
    // The accept direction's mirror: chart and form views pass no origin, and must stay silent
    // rather than emit an event with an empty tableRef.
    const { connection, event } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.chart', fakeLinks().links);
    const selection = createPanelSelection();
    wireViewLinking(undefined, selection, createPanelLinkOverlay(), coordinator);

    selection.report({ rowKey: 's3:AAPL', row: row('AAPL') });

    expect(event).not.toHaveBeenCalled();
  });
});

describe('panel-event teardown and surface (ADR-0032)', () => {
  const ORIGIN2 = { viewId: 'grid', tableRef: 'prices', keyColumns: ['sym'] };
  const row2 = (sym: string): PanelRow => ({ key: `s3:${sym}`, index: 0, fields: { sym } });

  it('stops emitting after dispose, even for a view with NO linking block', () => {
    // The `!binding` path now registers a disposer where it used to return `() => undefined`, so
    // there is something to tear down that there was not before — and nothing tested it.
    const { connection, event } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.prices', fakeLinks().links);
    const selection = createPanelSelection();
    const dispose = wireViewLinking(
      undefined,
      selection,
      createPanelLinkOverlay(),
      coordinator,
      ORIGIN2
    );

    selection.report({ rowKey: 's3:AAPL', row: row2('AAPL') });
    expect(event).toHaveBeenCalledTimes(1);

    dispose();
    selection.report({ rowKey: 's3:MSFT', row: row2('MSFT') });
    expect(event).toHaveBeenCalledTimes(1);
  });

  it('reports an exact row key even when the ROW is absent', () => {
    // An off-window selection (LOCATE/RANGE) has a key and no row. `row.fields` is a best-effort
    // READING of the key; `row.key` is the key, and must not degrade with it.
    const { connection, event } = fakeConnection();
    const coordinator = createLinkCoordinator(connection, 'panel.prices', fakeLinks().links);
    const selection = createPanelSelection();
    wireViewLinking(undefined, selection, createPanelLinkOverlay(), coordinator, ORIGIN2);

    selection.report({ rowKey: 's6:Energy' });

    const [, , context] = event.mock.calls[0] as [
      string,
      string,
      { row: { key: string; fields: unknown } },
    ];
    expect(context.row.key).toBe('s6:Energy');
    expect(context.row.fields).toEqual({});
  });
});

describe('a kept link context (ADR-0050)', () => {
  const ticker = (t: string): Context => ({ type: 'fdc3.instrument', id: { ticker: t } });
  const keepRule: ConsumeRule = {
    type: 'fdc3.instrument',
    reaction: 'resubscribe',
    fields: { symbol: 'id.ticker' },
    onUnlink: 'keep',
  };
  const clauseFor = (t: string) => [{ column: 'symbol', op: 'eq', values: [t] }];

  function harness(
    consumes: ConsumeRule[],
    sources: string[],
    stored?: KeptEntry[],
    withPort = true
  ) {
    const { connection, deliver } = fakeConnection();
    const { links, setSources } = fakeLinks(sources);
    const coordinator = createLinkCoordinator(connection, 'panel.ladder', links);
    const overlay = createPanelLinkOverlay();
    const applied: (GridFilterClause[] | null)[] = [];
    const writes: (KeptEntry[] | undefined)[] = [];
    const port: KeptPort = { stored, write: (next) => writes.push(next) };
    wireViewLinking(
      { emits: [], consumes },
      createPanelSelection(),
      overlay,
      coordinator,
      undefined,
      undefined,
      withPort ? port : undefined
    );
    // The reader registers LATE, as a view does: the overlay replays what it holds.
    overlay.onApplyFilter((clauses) => applied.push(clauses));
    return { deliver, setSources, applied, writes };
  }

  it('cutting the last source of a keep rule leaves the scope, and applies NOTHING new', () => {
    // Mutation: drop the `keep` branch in recompute → the cut applies null.
    // Mutation: drop the apply-on-change comparison → the cut re-applies the same clauses.
    const { deliver, setSources, applied } = harness([keepRule], ['i-a']);
    deliver(ticker('SIM7'), 'i-a');
    const before = applied.length;

    setSources([], 'panel.ladder');

    expect(applied.length).toBe(before);
    expect(applied.at(-1)).toEqual(clauseFor('SIM7'));
  });

  it('a clear rule still clears on the same cut', () => {
    const { deliver, setSources, applied } = harness(
      [{ ...keepRule, onUnlink: undefined }],
      ['i-a']
    );
    deliver(ticker('SIM7'), 'i-a');
    setSources([], 'panel.ladder');
    expect(applied.at(-1)).toBeNull();
  });

  it('applies the STORED values when wired, with no source and no context (views mount after seed)', () => {
    // Mutation: drop the wire-time recompute → nothing is ever applied for an unlinked panel.
    const { applied } = harness(
      [keepRule],
      [],
      [{ type: 'fdc3.instrument', values: { 'id.ticker': 'SIM3' } }]
    );
    expect(applied).toEqual([clauseFor('SIM3')]);
  });

  it('a live context replaces the kept values, and is written once', () => {
    const { deliver, applied, writes } = harness(
      [keepRule],
      ['i-a'],
      [{ type: 'fdc3.instrument', values: { 'id.ticker': 'SIM3' } }]
    );
    deliver(ticker('SIM9'), 'i-a');
    deliver(ticker('SIM9'), 'i-a'); // a repeat: nothing new to apply or write

    expect(applied).toEqual([clauseFor('SIM3'), clauseFor('SIM9')]);
    expect(writes).toEqual([[{ type: 'fdc3.instrument', values: { 'id.ticker': 'SIM9' } }]]);
  });

  it('a replay equal to the stored value writes nothing and applies nothing new', () => {
    const { deliver, applied, writes } = harness(
      [keepRule],
      ['i-a'],
      [{ type: 'fdc3.instrument', values: { 'id.ticker': 'SIM3' } }]
    );
    deliver(ticker('SIM3'), 'i-a');
    expect(applied).toEqual([clauseFor('SIM3')]);
    expect(writes).toEqual([]);
  });

  it('several sources: cutting one falls back to the others, and only the last cut keeps', () => {
    const { deliver, setSources, applied } = harness([keepRule], ['i-a', 'i-b']);
    deliver(ticker('AAA'), 'i-a');
    deliver(ticker('BBB'), 'i-b');
    setSources(['i-a'], 'panel.ladder');
    expect(applied.at(-1)).toEqual(clauseFor('AAA'));
    setSources([], 'panel.ladder');
    expect(applied.at(-1)).toEqual(clauseFor('AAA'));
    expect(applied).not.toContain(null);
  });

  it('one keep and one clear rule on a type: the cut keeps only the keep rule, and persists only its paths', () => {
    const clearRule: ConsumeRule = {
      type: 'fdc3.instrument',
      reaction: 'resubscribe',
      fields: { venue: 'id.venue' },
    };
    const { deliver, setSources, applied, writes } = harness([keepRule, clearRule], ['i-a']);
    deliver({ type: 'fdc3.instrument', id: { ticker: 'SIM7', venue: 'XNAS' } }, 'i-a');
    expect(applied.at(-1)).toEqual([
      ...clauseFor('SIM7'),
      { column: 'venue', op: 'eq', values: ['XNAS'] },
    ]);

    setSources([], 'panel.ladder');

    expect(applied.at(-1)).toEqual(clauseFor('SIM7'));
    expect(writes.at(-1)).toEqual([{ type: 'fdc3.instrument', values: { 'id.ticker': 'SIM7' } }]);
  });

  it('a hostile stored key never touches Object.prototype, and only DECLARED paths are read', () => {
    // Mutation: rebuild a context from the stored keys with setPath → the prototype is polluted.
    const hostile = JSON.parse(
      '{"type":"fdc3.instrument","values":{"__proto__.polluted":"yes","__proto__":"x","id.ticker":"SIM1"}}'
    ) as KeptEntry;
    const { applied } = harness([keepRule], [], [hostile]);
    expect(({} as Record<string, unknown>)['polluted']).toBeUndefined();
    expect(applied).toEqual([clauseFor('SIM1')]);
  });

  it('a winner without the keep paths drops the kept values, so a later cut keeps nothing older', () => {
    // Mutation: keep the old values when the winner lacks the paths → the cut re-scopes to SIM7, an
    // instrument older than the one last shown.
    const { deliver, setSources, applied, writes } = harness([keepRule], ['i-a']);
    deliver(ticker('SIM7'), 'i-a');
    deliver({ type: 'fdc3.instrument', id: {} }, 'i-a');
    expect(applied.at(-1)).toBeNull();
    expect(writes).toHaveLength(2);
    expect(writes[1]).toBeUndefined();
    const before = applied.length;

    setSources([], 'panel.ladder');

    expect(applied.length).toBe(before);
  });

  it('a keep rule with no port behaves as clear', () => {
    const { deliver, setSources, applied } = harness([keepRule], ['i-a'], undefined, false);
    deliver(ticker('SIM7'), 'i-a');
    setSources([], 'panel.ladder');
    expect(applied.at(-1)).toBeNull();
  });
});
