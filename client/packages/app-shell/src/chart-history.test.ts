import type { ChartViewConfig } from '@soliscode/components';
import type {
  ConnectionClient,
  DecodedDelta,
  SubscribeRejection,
  SubscribedInfo,
  SubscribeSpec,
  SubscriptionChannel,
} from '@soliscode/connection';
import { describe, expect, it, vi } from 'vitest';

import { backfillRowCount, createChartHistoryHarvest } from './chart-history.js';
import type { ChartHistoryBinding } from './interpreter.js';

const BINDING: ChartHistoryBinding = {
  table: 'cpu-history',
  orderColumn: 'sampleTime',
  xColumn: 'sampleTime',
  seriesKeyColumn: 'core',
  columnFor: { percent: 'percent' },
};

const CONFIG = {
  chartType: 'line',
  xAxis: { column: 'sampleTime', type: 'time' },
  seriesKey: 'core',
  series: [{ id: 's.percent', column: 'percent' }],
  historyDepth: 600,
  seriesCap: 129,
} as unknown as ChartViewConfig;

interface Harness {
  connection: ConnectionClient;
  specs: SubscribeSpec[];
  unsubscribe: ReturnType<typeof vi.fn>;
  emitSubscribed: (info: SubscribedInfo) => void;
  emitDelta: (delta: DecodedDelta) => void;
  emitReject: (rejection: SubscribeRejection) => void;
  /** Fire the HARVEST timeout (the long one) — the "server never finished" path. */
  fireTimeout: () => void;
  /** Fire the soonest-due timer: the page-settle debounce. Never the harvest timeout. */
  fireNext: () => void;
  timeoutCancelled: () => boolean;
  /** The viewports the harvest paged through, after the initial subscribe. */
  viewports: [number, number][];
  /** The injected timer seam, so a test drives the timeout deterministically. */
  schedule: (cb: () => void, ms: number) => unknown;
  cancel: (handle: unknown) => void;
}

function harness(): Harness {
  const specs: SubscribeSpec[] = [];
  const unsubscribe = vi.fn();
  let onSubscribed: ((info: SubscribedInfo) => void) | undefined;
  let onDelta: ((delta: DecodedDelta) => void) | undefined;
  let onReject: ((rejection: SubscribeRejection) => void) | undefined;
  // Keyed by id, carrying the DELAY: firing must follow delay order, not scheduling order, or the
  // 5s harvest timeout would beat the 100ms page-settle and no page would ever advance.
  const timers = new Map<number, { cb: () => void; ms: number }>();
  let nextTimer = 1;
  const viewports: [number, number][] = [];
  let cancelled = false;

  const channel = {
    subId: 1,
    onSubscribed: (cb: (info: SubscribedInfo) => void) => {
      onSubscribed = cb;
      return () => {
        onSubscribed = undefined;
      };
    },
    onDelta: (cb: (delta: DecodedDelta) => void) => {
      onDelta = cb;
      return () => {
        onDelta = undefined;
      };
    },
    onReject: (cb: (rejection: SubscribeRejection) => void) => {
      onReject = cb;
      return () => {
        onReject = undefined;
      };
    },
    setViewport: (first: number, last: number) => {
      viewports.push([first, last]);
    },
    unsubscribe,
  } as unknown as SubscriptionChannel;

  return {
    connection: {
      subscribe: (spec: SubscribeSpec) => {
        specs.push(spec);
        return channel;
      },
    } as unknown as ConnectionClient,
    specs,
    unsubscribe,
    emitSubscribed: (info) => onSubscribed?.(info),
    emitDelta: (delta) => onDelta?.(delta),
    emitReject: (rejection) => onReject?.(rejection),
    fireTimeout: () => {
      // The LONGEST-delay pending timer is the harvest timeout — the "server never finished" path.
      [...timers.entries()].sort((a, b) => b[1].ms - a[1].ms)[0]?.[1].cb();
    },
    fireNext: () => {
      // The soonest-due one: the page-settle debounce. Firing every timer instead would let the 5s
      // harvest timeout settle the read after the first page and no second page would ever go out.
      [...timers.entries()].sort((a, b) => a[1].ms - b[1].ms || a[0] - b[0])[0]?.[1].cb();
    },
    timeoutCancelled: () => cancelled,
    viewports,
    schedule: (cb: () => void, ms: number) => {
      const id = nextTimer++;
      timers.set(id, { cb, ms });
      return id;
    },
    cancel: (handle: unknown) => {
      cancelled = true;
      timers.delete(handle as number);
    },
  };
}

function makeHarvest(h: Harness, rowCount = 1000): ReturnType<typeof createChartHistoryHarvest> {
  return createChartHistoryHarvest(h.connection, CONFIG, BINDING, rowCount, h.schedule, h.cancel);
}

function row(
  core: string,
  sampleTime: number,
  percent: number,
  index = 0
): DecodedDelta['upserts'][number] {
  return {
    index,
    key: `${core}@${String(sampleTime)}`,
    fields: { sampleId: `${core}@${String(sampleTime)}`, core, percent, sampleTime },
  };
}

const EMPTY: Pick<DecodedDelta, 'patches' | 'deletes' | 'moves'> = {
  patches: [],
  deletes: [],
  moves: [],
};

describe('backfillRowCount', () => {
  it('asks for what the chart could draw — the server clamps it down to its own cap', () => {
    // maxViewportRows is 1,000 by default and mapViewport CLAMPS rather than rejects, so asking for
    // the ideal is how the backfill automatically deepens if a deployment raises the cap.
    expect(backfillRowCount(CONFIG, 64)).toBe(5000); // 600 × 129, bounded by the client ceiling
    expect(backfillRowCount({ ...CONFIG, historyDepth: 10, seriesCap: 4 }, 64)).toBe(40);
  });
});

describe('createChartHistoryHarvest (#136)', () => {
  it('reads the newest rows once and unsubscribes — it never streams the history table', () => {
    const h = harness();
    const harvest = makeHarvest(h);
    harvest.start();

    expect(h.specs[0]).toEqual({
      tableRef: 'cpu-history',
      sort: [{ column: 'sampleTime', dir: 'desc' }],
      first: 0,
      last: 999,
    });

    h.emitSubscribed({ schema: [], totalRows: 3 });
    h.emitDelta({
      ...EMPTY,
      upserts: [row('cpu0', 300, 3), row('cpu0', 100, 1), row('total', 200, 2)],
      totalRows: 3,
    });

    // Unsubscribed the moment the window is in hand: a continuous subscription here would emit a
    // Move per rank-shifted row on every tick, which is what makes this a one-shot read.
    expect(h.unsubscribe).toHaveBeenCalledTimes(1);
    const harvested = harvest.source.get();
    expect([...harvested.keys()].sort()).toEqual(['cpu0', 'total']);
    expect(harvested.get('cpu0')).toHaveLength(2);
  });

  it('projects history rows into the CHART’s column namespace', () => {
    const h = harness();
    const harvest = createChartHistoryHarvest(
      h.connection,
      { ...CONFIG, xAxis: { column: 'ts', type: 'time' } },
      { ...BINDING, xColumn: 'sampleTime', columnFor: { load: 'percent' } },
      10,
      h.schedule,
      h.cancel
    );
    harvest.start();
    h.emitSubscribed({ schema: [], totalRows: 1 });
    h.emitDelta({ ...EMPTY, upserts: [row('cpu0', 100, 42)], totalRows: 1 });

    // The feed layer reads the config's column names; the rename lives here so it never has to.
    expect(harvest.source.get().get('cpu0')?.[0]?.fields).toEqual({ ts: 100, load: 42 });
  });

  it('notifies listeners on the start invalidation and again when the harvest completes', () => {
    const h = harness();
    const harvest = makeHarvest(h);
    const seen = vi.fn();
    harvest.source.onChange(seen);

    harvest.start({ invalidate: true });
    expect(seen).toHaveBeenCalledTimes(1); // the invalidation — consumers must drop the old rows
    h.emitSubscribed({ schema: [], totalRows: 1 });
    expect(seen).toHaveBeenCalledTimes(1); // nothing to report until rows land
    h.emitDelta({ ...EMPTY, upserts: [row('cpu0', 100, 1)], totalRows: 1 });

    expect(seen).toHaveBeenCalledTimes(2);
  });

  it('settles on the timeout with whatever arrived, rather than hanging', () => {
    const h = harness();
    const harvest = makeHarvest(h);
    harvest.start();
    h.emitSubscribed({ schema: [], totalRows: 500 }); // more rows than will ever arrive
    h.emitDelta({ ...EMPTY, upserts: [row('cpu0', 100, 1)], totalRows: 500 });

    expect(harvest.source.get().size).toBe(0); // still waiting
    h.fireTimeout();

    expect(harvest.source.get().get('cpu0')).toHaveLength(1);
    expect(h.unsubscribe).toHaveBeenCalledTimes(1);
  });

  it('completes immediately on an empty history table', () => {
    const h = harness();
    const harvest = makeHarvest(h);
    harvest.start();

    h.emitSubscribed({ schema: [], totalRows: 0 });

    expect(h.unsubscribe).toHaveBeenCalledTimes(1);
    expect(harvest.source.get().size).toBe(0);
  });

  it('seeds nothing on a rejected read — the chart just accrues live, as it did before', () => {
    const h = harness();
    const harvest = makeHarvest(h);
    harvest.start();

    h.emitReject({ code: 7, message: 'forbidden', terminal: true, stale: false });

    expect(harvest.source.get().size).toBe(0);
    expect(h.unsubscribe).toHaveBeenCalledTimes(1);
  });

  it('supersedes an in-flight harvest on restart (a gap re-snapshot re-reads the epoch)', () => {
    const h = harness();
    const harvest = makeHarvest(h);
    harvest.start();
    harvest.start();

    expect(h.specs).toHaveLength(2);
    expect(h.unsubscribe).toHaveBeenCalledTimes(1); // the first was closed, not left open
  });

  it('cancels an in-flight harvest on retarget, so it cannot finish through the new shape', () => {
    const h = harness();
    const harvest = makeHarvest(h);
    harvest.start();

    harvest.retarget(CONFIG, { ...BINDING, seriesKeyColumn: 'other' }, 10);
    // `finish` reads the CURRENT binding, so an in-flight harvest completing after a retarget would
    // group the old shape's rows by the new shape's column.
    h.emitSubscribed({ schema: [], totalRows: 1 });
    h.emitDelta({ ...EMPTY, upserts: [row('cpu0', 100, 1)], totalRows: 1 });

    expect(harvest.source.get().size).toBe(0);
    expect(h.unsubscribe).toHaveBeenCalledTimes(1);
  });

  it('cancels an in-flight harvest on dispose', () => {
    const h = harness();
    const harvest = makeHarvest(h);
    harvest.start();
    harvest.dispose();

    expect(h.unsubscribe).toHaveBeenCalledTimes(1);
    expect(h.timeoutCancelled()).toBe(true);
  });

  it('DROPS the previous harvest before the new one lands (epoch/scope invalidation)', () => {
    const h = harness();
    const harvest = makeHarvest(h);
    harvest.start();
    h.emitSubscribed({ schema: [], totalRows: 1 });
    h.emitDelta({ ...EMPTY, upserts: [row('cpu0', 100, 1)], totalRows: 1 });
    expect(harvest.source.get().size).toBe(1);

    // A gap re-snapshot or a link re-point restarts the harvest. Until the new rows land the source
    // must report NOTHING: a feed built meanwhile would otherwise seed from the old scope/epoch, and
    // SeriesBuffer.seed merges, so those points could never be taken back.
    const seen = vi.fn();
    harvest.source.onChange(seen);
    harvest.start({ invalidate: true });

    expect(harvest.source.get().size).toBe(0);
    expect(seen).toHaveBeenCalled();
  });

  it('reads the same SCOPE as the live subscription (a link overlay filters both)', () => {
    const h = harness();
    const harvest = makeHarvest(h);

    harvest.start({ filter: '{"all":[{"col":"core","op":"eq","values":["cpu0"]}]}' });

    // An unfiltered history read would seed a re-pointed chart with every other scope's past under
    // the same seriesKey values.
    expect(h.specs[0]?.filter).toBe('{"all":[{"col":"core","op":"eq","values":["cpu0"]}]}');
  });

  it('omits the filter entirely when the chart has no scope', () => {
    const h = harness();
    makeHarvest(h).start({ filter: '' });
    expect(h.specs[0]).not.toHaveProperty('filter');
  });

  it('does not complete before SUBSCRIBED, when no row count is known yet', () => {
    const h = harness();
    const harvest = makeHarvest(h);
    harvest.start();

    h.emitDelta({ ...EMPTY, upserts: [row('cpu0', 100, 1)], totalRows: 1 });

    expect(h.unsubscribe).not.toHaveBeenCalled();
    expect(harvest.source.get().size).toBe(0);
  });
});

describe('createChartHistoryHarvest — the window rides the subscription (T25, #137)', () => {
  const WINDOW = { from: 700_000, to: 1_000_000, span: 300 };

  it('ANDs the window onto the subscription as gte/lte clauses in WIRE units', () => {
    const h = harness();
    makeHarvest(h).start({ window: WINDOW });

    // `col` (not `column`) and STRING values are what FilterCodec accepts; a timestamp literal is
    // decimal epoch micros, never an ISO instant.
    expect(JSON.parse(h.specs[0]?.filter ?? '{}')).toEqual({
      v: 1,
      all: [
        { col: 'sampleTime', op: 'gte', values: ['700000'] },
        { col: 'sampleTime', op: 'lte', values: ['1000000'] },
      ],
    });
  });

  it('MERGES the window into the scope rather than replacing it', () => {
    const h = harness();
    makeHarvest(h).start({
      filter: '{"v":1,"all":[{"col":"core","op":"eq","values":["cpu0"]}]}',
      window: WINDOW,
    });

    // A link-overlaid chart must read its instrument AND its window — not whichever was written last.
    const parsed = JSON.parse(h.specs[0]?.filter ?? '{}') as { all: unknown[] };
    expect(parsed.all).toHaveLength(3);
    expect(parsed.all[0]).toEqual({ col: 'core', op: 'eq', values: ['cpu0'] });
  });

  it('reports the requested span so the caller can re-read only on a WIDENING', () => {
    const h = harness();
    const harvest = makeHarvest(h);
    expect(harvest.requestedSpan()).toBeUndefined();
    harvest.start({ window: WINDOW });
    expect(harvest.requestedSpan()).toBe(300);
    harvest.start({});
    expect(harvest.requestedSpan()).toBeUndefined();
  });

  it('KEEPS the rows it has on a widening, and drops them only on an invalidating start', () => {
    const h = harness();
    const harvest = makeHarvest(h);
    harvest.start({ window: WINDOW });
    h.emitSubscribed({ schema: [], totalRows: 1 });
    h.emitDelta({ ...EMPTY, upserts: [row('cpu0', 100, 1)], totalRows: 1 });
    expect(harvest.source.get().size).toBe(1);

    // Widening: the rows it has are still correct, just fewer than wanted — blanking the chart for
    // the round-trip would be a worse answer than showing less history for a moment.
    harvest.start({ window: { from: 0, to: 1_000_000, span: 1000 } });
    expect(harvest.source.get().size).toBe(1);

    // A scope/epoch change is different: those rows are no longer about the same thing.
    harvest.start({ window: WINDOW, invalidate: true });
    expect(harvest.source.get().size).toBe(0);
  });

  it('pages by RANK once a page settles, sized by what the server actually served', () => {
    const h = harness();
    const harvest = makeHarvest(h, 5000);
    harvest.start({ window: WINDOW });
    h.emitSubscribed({ schema: [], totalRows: 7 });

    // The server clamped the 5000-row ask to 3: page 0 is ranks 0..2, delivered across TWO batches
    // (which is why page completion is debounced rather than read off one batch).
    h.emitDelta({ ...EMPTY, upserts: [row('a', 300, 1, 0), row('a', 290, 1, 1)], totalRows: 7 });
    h.emitDelta({ ...EMPTY, upserts: [row('a', 280, 1, 2)], totalRows: 7 });
    expect(h.viewports).toHaveLength(0); // nothing paged until the page settles

    h.fireNext();
    expect(h.viewports[0]).toEqual([3, 5]);

    h.emitDelta({
      ...EMPTY,
      upserts: [row('a', 270, 1, 3), row('a', 260, 1, 4), row('a', 250, 1, 5)],
      totalRows: 7,
    });
    h.fireNext();
    expect(h.viewports[1]).toEqual([6, 8]);
  });

  it('stops paging the moment the window is covered', () => {
    const h = harness();
    const harvest = makeHarvest(h, 5000);
    harvest.start({ window: WINDOW });
    h.emitSubscribed({ schema: [], totalRows: 2 });
    h.emitDelta({ ...EMPTY, upserts: [row('a', 300, 1, 0), row('a', 290, 1, 1)], totalRows: 2 });

    expect(h.viewports).toHaveLength(0);
    expect(h.unsubscribe).toHaveBeenCalledTimes(1);
    expect(harvest.source.get().get('a')).toHaveLength(2);
  });
});
