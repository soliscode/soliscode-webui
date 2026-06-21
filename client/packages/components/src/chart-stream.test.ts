import { PanelStore } from '@soliscode/connection';
import type { DecodedDelta, DecodedRow } from '@soliscode/connection';
import { describe, expect, it } from 'vitest';

import type { ChartViewConfig } from './chart-config.js';
import {
  createFlushScheduler,
  createSeriesFeeds,
  type ChartDatum,
  type ChartTarget,
  type SeriesFeed,
} from './chart-stream.js';

function delta(partial: Partial<DecodedDelta>): DecodedDelta {
  return { upserts: [], patches: [], deletes: [], moves: [], totalRows: 0, ...partial };
}
function row(index: number, key: string, fields: Record<string, string | number> = {}): DecodedRow {
  return { index, key, fields };
}
function immediateRaf(cb: () => void): void {
  cb();
}

describe('createSeriesFeeds', () => {
  it('feeds one (x, y) point per row keyed by the x column (update mode, no inter-row corruption)', () => {
    const store = new PanelStore(immediateRaf);
    const config: ChartViewConfig = {
      chartType: 'line',
      series: [{ id: 's', column: 'px' }],
      xAxis: { column: 'ts', type: 'time' },
      historyDepth: 100,
    };
    const [feed] = createSeriesFeeds(store, config);

    store.applyDelta(
      delta({
        upserts: [row(0, 'a', { ts: 1, px: 10 }), row(1, 'b', { ts: 2, px: 20 })],
        totalRows: 2,
      })
    );
    expect(feed?.dirty).toBe(true);
    expect(feed?.renderData()).toEqual([
      [1, 10],
      [2, 20],
    ]);
    // renderData consumed the dirty flag.
    expect(feed?.dirty).toBe(false);

    // A new timestamp on an existing key appends a point; the old one is retained.
    store.applyDelta(delta({ patches: [row(0, 'a', { ts: 3, px: 11 })], totalRows: 2 }));
    expect(feed?.renderData()).toEqual([
      [1, 10],
      [2, 20],
      [3, 11],
    ]);
  });

  it('skips xy series with no column binding', () => {
    const store = new PanelStore(immediateRaf);
    const feeds = createSeriesFeeds(store, {
      chartType: 'line',
      series: [{ id: 'ok', column: 'v' }, { id: 'bad' }],
      xAxis: { column: 'ts', type: 'time' },
      historyDepth: 10,
    });
    expect(feeds.map((f) => f.id)).toEqual(['ok']);
  });

  it('zips four ohlc buffers into [x, open, close, low, high] items', () => {
    const store = new PanelStore(immediateRaf);
    const [feed] = createSeriesFeeds(store, {
      chartType: 'candlestick',
      series: [{ id: 'bar', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' } }],
      xAxis: { column: 'ts', type: 'time' },
      historyDepth: 100,
    });
    store.applyDelta(
      delta({ upserts: [row(0, 'k', { ts: 1, o: 10, h: 15, l: 8, c: 12 })], totalRows: 1 })
    );
    expect(feed?.renderData()).toEqual([[1, 10, 12, 8, 15]]);
  });
});

/** A SeriesFeed stub whose dirtiness and data are driven by the test. */
class StubFeed implements SeriesFeed {
  data: ChartDatum[] = [];
  private dirtyFlag = false;
  constructor(readonly id: string) {}
  mark(data: ChartDatum[]): void {
    this.data = data;
    this.dirtyFlag = true;
  }
  get dirty(): boolean {
    return this.dirtyFlag;
  }
  renderData(): ChartDatum[] {
    this.dirtyFlag = false;
    return this.data;
  }
  setWindow(): void {
    this.dirtyFlag = true;
  }
}

describe('createFlushScheduler', () => {
  it('coalesces multiple requests before a frame into a single setOption with only dirty feeds', () => {
    const calls: { series: { id: string; data: ChartDatum[] }[] }[] = [];
    const target: ChartTarget = {
      setOption(option) {
        calls.push(option);
      },
    };
    const queue: (() => void)[] = [];
    const raf = (cb: () => void): void => {
      queue.push(cb);
    };
    const a = new StubFeed('a');
    const b = new StubFeed('b');
    const scheduler = createFlushScheduler(target, [a, b], raf);

    a.mark([[1, 2]]);
    scheduler.request();
    scheduler.request(); // coalesced: still one queued frame
    expect(queue).toHaveLength(1);
    expect(calls).toHaveLength(0); // nothing until the frame runs

    queue.splice(0).forEach((cb) => {
      cb();
    });
    expect(calls).toHaveLength(1);
    expect(calls[0]?.series).toEqual([{ id: 'a', data: [[1, 2]] }]); // only the dirty feed

    // No dirty feeds → no setOption.
    scheduler.request();
    queue.splice(0).forEach((cb) => {
      cb();
    });
    expect(calls).toHaveLength(1);
  });

  it('flush() applies pending work synchronously', () => {
    const calls: unknown[] = [];
    const target: ChartTarget = {
      setOption(option) {
        calls.push(option);
      },
    };
    const a = new StubFeed('a');
    a.mark([[0, 0]]);
    const scheduler = createFlushScheduler(target, [a], () => {});
    scheduler.flush();
    expect(calls).toHaveLength(1);
  });

  it('stops flushing after dispose, even with a frame already queued', () => {
    const calls: unknown[] = [];
    const target: ChartTarget = {
      setOption(option) {
        calls.push(option);
      },
    };
    const queue: (() => void)[] = [];
    const a = new StubFeed('a');
    a.mark([[1, 1]]);
    const scheduler = createFlushScheduler(target, [a], (cb) => {
      queue.push(cb);
    });
    scheduler.request();
    scheduler.dispose();
    queue.splice(0).forEach((cb) => {
      cb();
    });
    expect(calls).toHaveLength(0);
    scheduler.request(); // disposed → never schedules again
    expect(queue).toHaveLength(0);
  });
});
