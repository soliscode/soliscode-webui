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
  /** Run the pending harvest timeout (the harness schedules rather than using real timers). */
  fireTimeout: () => void;
  timeoutCancelled: () => boolean;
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
  let timeout: (() => void) | undefined;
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
    fireTimeout: () => timeout?.(),
    timeoutCancelled: () => cancelled,
    schedule: (cb: () => void) => {
      timeout = cb;
      return 1;
    },
    cancel: () => {
      cancelled = true;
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

    harvest.start();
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
    harvest.start();

    expect(harvest.source.get().size).toBe(0);
    expect(seen).toHaveBeenCalled();
  });

  it('reads the same SCOPE as the live subscription (a link overlay filters both)', () => {
    const h = harness();
    const harvest = makeHarvest(h);

    harvest.start('{"all":[{"column":"core","op":"eq","values":["cpu0"]}]}');

    // An unfiltered history read would seed a re-pointed chart with every other scope's past under
    // the same seriesKey values.
    expect(h.specs[0]?.filter).toBe('{"all":[{"column":"core","op":"eq","values":["cpu0"]}]}');
  });

  it('omits the filter entirely when the chart has no scope', () => {
    const h = harness();
    makeHarvest(h).start('');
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
