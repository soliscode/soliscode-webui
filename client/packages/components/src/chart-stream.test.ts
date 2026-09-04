import { FRAME_FALLBACK_MS, PanelStore } from '@soliscode/connection';
import type { DecodedDelta, DecodedRow, PanelRow } from '@soliscode/connection';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { ChartViewConfig } from './chart-config.js';
import { buildChartOption, volumeSeriesId } from './chart-options.js';
import { gaugeLabelWidth } from './chart-options.js';
import {
  createFlushScheduler,
  createGaugeFeed,
  createPieFeed,
  createSeriesFeeds,
  createSeriesKeyController,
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

  it('converts micros x to millis on the CANDLESTICK (ohlc) binds too (#111) — a mixed-unit zip would NaN', () => {
    const store = new PanelStore(immediateRaf);
    const config: ChartViewConfig = {
      chartType: 'candlestick',
      series: [{ id: 'c', ohlc: { open: 'o', high: 'h', low: 'l', close: 'cl' } }],
      xAxis: { column: 'ts', type: 'time', microsToMillis: true },
      historyDepth: 100,
    };
    const [feed] = createSeriesFeeds(store, config);
    store.applyDelta(
      delta({
        upserts: [row(0, 'a', { ts: 3_000_000, o: 1, h: 4, l: 0.5, cl: 3 })],
        totalRows: 1,
      })
    );
    // All four buffers share the CONVERTED x, so the zip stays aligned: [x, open, close, low, high].
    expect(feed?.renderData()).toEqual([[3_000, 1, 3, 0.5, 4]]);
  });

  it('converts micros x to millis when the axis is flagged (#111) — static path', () => {
    const store = new PanelStore(immediateRaf);
    const config: ChartViewConfig = {
      chartType: 'line',
      series: [{ id: 's', column: 'px' }],
      xAxis: { column: 'ts', type: 'time', microsToMillis: true },
      historyDepth: 100,
    };
    const [feed] = createSeriesFeeds(store, config);
    store.applyDelta(delta({ upserts: [row(0, 'a', { ts: 2_000_000, px: 10 })], totalRows: 1 }));
    expect(feed?.renderData()).toEqual([[2_000, 10]]);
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

  it('pairs a volume bar feed for a candlestick template with a volume column', () => {
    const store = new PanelStore(immediateRaf);
    const config: ChartViewConfig = {
      chartType: 'candlestick',
      series: [{ id: 'bar', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' }, volume: 'vol' }],
      xAxis: { column: 'ts', type: 'time' },
      historyDepth: 100,
    };
    const feeds = createSeriesFeeds(store, config);
    expect(feeds.map((f) => f.id)).toEqual(['bar', volumeSeriesId('bar')]);

    // The feed ids cover exactly the registered series ids (no orphan flush to an unknown id).
    const seriesIds = (buildChartOption(config).series as { id: string }[]).map((s) => s.id);
    expect(new Set(feeds.map((f) => f.id))).toEqual(new Set(seriesIds));

    // An up bar (close 12 ≥ open 10) → direction dimension 1; a down bar (close < open) → 0. The volume
    // series' per-bar itemStyle reads that dimension to tint the bar (issue #55).
    store.applyDelta(
      delta({
        upserts: [
          row(0, 'up', { ts: 1, o: 10, h: 15, l: 8, c: 12, vol: 99 }),
          row(1, 'dn', { ts: 2, o: 20, h: 22, l: 14, c: 15, vol: 40 }),
        ],
        totalRows: 2,
      })
    );
    const volumeFeed = feeds.find((f) => f.id === volumeSeriesId('bar'));
    expect(volumeFeed?.renderData()).toEqual([
      [1, 99, 1], // up: close ≥ open
      [2, 40, 0], // down: close < open
    ]);
  });

  it('creates no volume feed for a candlestick template with volume but no ohlc (issue #55)', () => {
    const store = new PanelStore(immediateRaf);
    const feeds = createSeriesFeeds(store, {
      chartType: 'candlestick',
      series: [{ id: 'c', volume: 'vol' }], // volume, no ohlc → no candle and no volume feed
      xAxis: { column: 'ts', type: 'time' },
      historyDepth: 100,
    });
    expect(feeds.map((f) => f.id)).toEqual([]);
  });

  it('builds only the first candle template’s volume feed when several declare it (issue #55)', () => {
    const store = new PanelStore(immediateRaf);
    const feeds = createSeriesFeeds(store, {
      chartType: 'candlestick',
      series: [
        { id: 'a', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' }, volume: 'va' },
        { id: 'b', ohlc: { open: 'o2', high: 'h2', low: 'l2', close: 'c2' }, volume: 'vb' },
      ],
      xAxis: { column: 'ts', type: 'time' },
      historyDepth: 100,
    });
    // Both candles, but only the FIRST template's volume (a::vol) — b's volume is suppressed (overlap).
    expect(feeds.map((f) => f.id)).toEqual(['a', volumeSeriesId('a'), 'b']);
  });
});

describe('createSeriesKeyController', () => {
  it('converts micros x to millis when the axis is flagged (#111) — fan-out path', () => {
    const store = new PanelStore(immediateRaf);
    const config: ChartViewConfig = {
      chartType: 'line',
      series: [{ id: 's', column: 'px' }],
      xAxis: { column: 'ts', type: 'time', microsToMillis: true },
      seriesKey: 'sym',
      seriesCap: 2,
      historyDepth: 100,
    };
    const controller = createSeriesKeyController(store, config);
    store.applyDelta(
      delta({ upserts: [row(0, 'a', { sym: 'A', ts: 5_000_000, px: 42 })], totalRows: 1 })
    );
    controller.reconcile();
    store.applyDelta(
      delta({ patches: [row(0, 'a', { sym: 'A', ts: 6_000_000, px: 43 })], totalRows: 1 })
    );
    expect(controller.feeds[0]?.renderData()).toEqual([
      [5_000, 42],
      [6_000, 43],
    ]);
  });

  function lineConfig(overrides: Partial<ChartViewConfig> = {}): ChartViewConfig {
    return {
      chartType: 'line',
      series: [{ id: 'px', column: 'price' }],
      xAxis: { column: 'ts', type: 'time' },
      seriesKey: 'symbol',
      historyDepth: 100,
      ...overrides,
    };
  }

  it('instantiates one series per distinct key value, each an append-mode time series per key', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, lineConfig());

    store.applyDelta(
      delta({
        upserts: [
          row(0, 'AAA', { symbol: 'AAA', ts: 1, price: 10 }),
          row(1, 'BBB', { symbol: 'BBB', ts: 1, price: 20 }),
        ],
        totalRows: 2,
      })
    );
    const fresh = controller.reconcile().added;
    // One instance per distinct value; id/name are the bare value for a single template.
    expect(fresh.map((i) => i.id)).toEqual(['AAA', 'BBB']);
    expect(fresh.map((i) => i.name)).toEqual(['AAA', 'BBB']);
    expect(controller.feeds.map((f) => f.id)).toEqual(['AAA', 'BBB']);

    // Each feed is scoped to its key (keyFilter) and ACCUMULATES across ticks (append, not replace).
    store.applyDelta(
      delta({ patches: [row(0, 'AAA', { symbol: 'AAA', ts: 2, price: 11 })], totalRows: 2 })
    );
    const [aaa, bbb] = controller.feeds;
    expect(aaa?.renderData()).toEqual([
      [1, 10],
      [2, 11],
    ]);
    expect(bbb?.renderData()).toEqual([[1, 20]]); // BBB untouched, only its own point
  });

  it('downsamples each per-key append series with LTTB to the render budget', () => {
    const store = new PanelStore(immediateRaf);
    // maxPoints 3 is the render budget (no setWindow called → it governs); push 5 advancing ticks.
    const controller = createSeriesKeyController(store, lineConfig({ maxPoints: 3 }));
    store.applyDelta(
      delta({ upserts: [row(0, 'AAA', { symbol: 'AAA', ts: 1, price: 10 })], totalRows: 1 })
    );
    controller.reconcile();
    for (let ts = 2; ts <= 5; ts++) {
      store.applyDelta(
        delta({ patches: [row(0, 'AAA', { symbol: 'AAA', ts, price: 10 + ts })], totalRows: 1 })
      );
    }
    const [feed] = controller.feeds;
    // ChartDatum widened for the gauge's scalar datum (#123): narrow back to the point tuples here.
    const data = (feed?.renderData() ?? []).filter((d): d is number[] => Array.isArray(d));
    expect(data).toHaveLength(3); // 5 raw points → LTTB to the 3-point budget
    expect(data[0]?.[0]).toBe(1); // first kept
    expect(data[data.length - 1]?.[0]).toBe(5); // last kept
  });

  it('reconcile is incremental: returns only newly-seen values, accumulating instances()', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, lineConfig());

    store.applyDelta(
      delta({ upserts: [row(0, 'AAA', { symbol: 'AAA', ts: 1, price: 10 })], totalRows: 1 })
    );
    expect(controller.reconcile().added.map((i) => i.id)).toEqual(['AAA']);
    expect(controller.reconcile().added).toEqual([]); // nothing new

    store.applyDelta(
      delta({ upserts: [row(1, 'BBB', { symbol: 'BBB', ts: 1, price: 20 })], totalRows: 2 })
    );
    expect(controller.reconcile().added.map((i) => i.id)).toEqual(['BBB']); // only the new value
    expect(controller.instances().map((i) => i.id)).toEqual(['AAA', 'BBB']);
  });

  it('caps distinct values at seriesCap, dropping overflow in server-index order', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, lineConfig({ seriesCap: 2 }));
    store.applyDelta(
      delta({
        upserts: [
          row(0, 'A', { symbol: 'A', ts: 1, price: 1 }),
          row(1, 'B', { symbol: 'B', ts: 1, price: 2 }),
          row(2, 'C', { symbol: 'C', ts: 1, price: 3 }),
        ],
        totalRows: 3,
      })
    );
    expect(controller.reconcile().added.map((i) => i.id)).toEqual(['A', 'B']); // C dropped (over cap)
    expect(controller.instances()).toHaveLength(2);
  });

  it('namespaces id and labels name per template when there are several templates', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(
      store,
      lineConfig({
        series: [
          { id: 'bid', column: 'bid' },
          { id: 'ask', name: 'Ask', column: 'ask' },
        ],
      })
    );
    store.applyDelta(
      delta({ upserts: [row(0, 'AAA', { symbol: 'AAA', bid: 1, ask: 2, ts: 1 })], totalRows: 1 })
    );
    const fresh = controller.reconcile().added;
    expect(fresh.map((i) => i.id)).toEqual(['bid:AAA', 'ask:AAA']);
    expect(fresh.map((i) => i.name)).toEqual(['AAA bid', 'AAA Ask']);
  });

  it('falls back to the row key when the seriesKey column is absent', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, lineConfig({ seriesKey: 'missing' }));
    store.applyDelta(delta({ upserts: [row(0, 'ROWKEY', { ts: 1, price: 10 })], totalRows: 1 }));
    expect(controller.reconcile().added.map((i) => i.id)).toEqual(['ROWKEY']);
  });

  it('fans out candlestick series per key in update mode', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(
      store,
      lineConfig({
        chartType: 'candlestick',
        series: [{ id: 'bar', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' } }],
      })
    );
    store.applyDelta(
      delta({
        upserts: [row(0, 'AAA', { symbol: 'AAA', ts: 1, o: 10, h: 15, l: 8, c: 12 })],
        totalRows: 1,
      })
    );
    controller.reconcile();
    const [feed] = controller.feeds;
    expect(feed?.id).toBe('AAA');
    expect(feed?.renderData()).toEqual([[1, 10, 12, 8, 15]]);
  });

  it('fans out a paired volume feed for a single-key candlestick fan-out (issue #55)', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(
      store,
      lineConfig({
        chartType: 'candlestick',
        seriesCap: 1, // single-key ⇒ volume renders; a multi-key fan-out suppresses it (overlap)
        series: [
          { id: 'bar', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' }, volume: 'vol' },
        ],
      })
    );
    store.applyDelta(
      delta({
        upserts: [row(0, 'AAA', { symbol: 'AAA', ts: 1, o: 1, h: 2, l: 0, c: 1, vol: 9 })],
        totalRows: 1,
      })
    );
    controller.reconcile();
    // The candle key gets a paired volume feed (id = volumeSeriesId(candleId)); it is NOT a separate
    // instance — the chart wrapper emits its series skeleton alongside the candle's.
    expect(new Set(controller.feeds.map((f) => f.id))).toEqual(
      new Set(['AAA', volumeSeriesId('AAA')])
    );
    expect(controller.instances().map((i) => i.id)).toEqual(['AAA']);
    // The volume feed carries the direction dimension [x, vol, dir]: o=1, c=1 → up (dir 1).
    expect(controller.feeds.find((f) => f.id === volumeSeriesId('AAA'))?.renderData()).toEqual([
      [1, 9, 1],
    ]);

    // Evicting the key disposes the paired volume feed too (it rides the value's feed set).
    store.applyDelta(delta({ deletes: [{ index: 0, key: 'AAA' }], totalRows: 0 }));
    controller.reconcile();
    expect(controller.feeds.map((f) => f.id)).toEqual([]);
  });

  it('suppresses volume for a multi-key candlestick fan-out (would overlap; issue #55)', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(
      store,
      // Default cap (>1) ⇒ many keys, whose volume bars would overlap the one grid → no volume feed.
      lineConfig({
        chartType: 'candlestick',
        series: [
          { id: 'bar', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' }, volume: 'vol' },
        ],
      })
    );
    store.applyDelta(
      delta({
        upserts: [
          row(0, 'AAA', { symbol: 'AAA', ts: 1, o: 1, h: 2, l: 0, c: 1, vol: 9 }),
          row(1, 'BBB', { symbol: 'BBB', ts: 1, o: 3, h: 4, l: 2, c: 3, vol: 5 }),
        ],
        totalRows: 2,
      })
    );
    controller.reconcile();
    expect(controller.feeds.map((f) => f.id)).toEqual(['AAA', 'BBB']); // candles only, no `::vol` feeds
  });

  it('evicts (disposes) a value feed when its row leaves the window', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, lineConfig());
    store.applyDelta(
      delta({ upserts: [row(0, 'AAA', { symbol: 'AAA', ts: 1, price: 10 })], totalRows: 1 })
    );
    controller.reconcile();
    const aaaFeed = controller.feeds.find((f) => f.id === 'AAA');
    expect(aaaFeed?.renderData()).toEqual([[1, 10]]);

    // Delete AAA's row → reconcile evicts its value (representative key gone).
    store.applyDelta(delta({ deletes: [{ index: 0, key: 'AAA' }], totalRows: 0 }));
    const { added, evicted } = controller.reconcile();
    expect(added).toEqual([]);
    expect(evicted).toEqual(['AAA']);
    expect(controller.feeds).toEqual([]);
    expect(controller.instances()).toEqual([]);

    // The evicted feed is unsubscribed: re-adding AAA + ticking it leaves the OLD feed frozen.
    store.applyDelta(
      delta({ upserts: [row(0, 'AAA', { symbol: 'AAA', ts: 2, price: 99 })], totalRows: 1 })
    );
    controller.reconcile(); // creates a fresh AAA feed
    store.applyDelta(
      delta({ patches: [row(0, 'AAA', { symbol: 'AAA', ts: 3, price: 100 })], totalRows: 1 })
    );
    expect(aaaFeed?.renderData()).toEqual([[1, 10]]); // old feed stayed frozen (disposed)
  });

  it('frees a cap slot on eviction so a new value is admitted', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, lineConfig({ seriesCap: 1 }));
    store.applyDelta(
      delta({ upserts: [row(0, 'A', { symbol: 'A', ts: 1, price: 1 })], totalRows: 1 })
    );
    expect(controller.reconcile().added.map((i) => i.id)).toEqual(['A']);

    // B can't be admitted while A holds the only slot.
    store.applyDelta(
      delta({ upserts: [row(1, 'B', { symbol: 'B', ts: 1, price: 2 })], totalRows: 2 })
    );
    expect(controller.reconcile().added).toEqual([]);

    // Delete A → its slot frees → B is admitted on the next reconcile (lifetime cap, with eviction).
    store.applyDelta(delta({ deletes: [{ index: 0, key: 'A' }], totalRows: 1 }));
    const { added, evicted } = controller.reconcile();
    expect(evicted).toEqual(['A']);
    expect(added.map((i) => i.id)).toEqual(['B']);
  });

  it('evicts a candlestick value, disposing all four OHLC buffer feeds', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(
      store,
      lineConfig({
        chartType: 'candlestick',
        series: [{ id: 'bar', ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' } }],
      })
    );
    store.applyDelta(
      delta({
        upserts: [row(0, 'AAA', { symbol: 'AAA', ts: 1, o: 1, h: 2, l: 0, c: 1 })],
        totalRows: 1,
      })
    );
    controller.reconcile();
    const feed = controller.feeds.find((f) => f.id === 'AAA');
    expect(feed?.renderData()).toEqual([[1, 1, 1, 0, 2]]);

    store.applyDelta(delta({ deletes: [{ index: 0, key: 'AAA' }], totalRows: 0 }));
    expect(controller.reconcile().evicted).toEqual(['AAA']);
    expect(controller.feeds).toEqual([]);

    // Re-add AAA + tick all four OHLC columns: the evicted feed stays frozen (its 4 feeds disposed).
    store.applyDelta(
      delta({
        upserts: [row(0, 'AAA', { symbol: 'AAA', ts: 2, o: 9, h: 9, l: 9, c: 9 })],
        totalRows: 1,
      })
    );
    controller.reconcile();
    store.applyDelta(
      delta({
        patches: [row(0, 'AAA', { symbol: 'AAA', ts: 3, o: 5, h: 6, l: 4, c: 5 })],
        totalRows: 1,
      })
    );
    expect(feed?.renderData()).toEqual([[1, 1, 1, 0, 2]]); // old quad frozen (all four unsubscribed)
  });

  it('re-points a non-key value to the next carrier when its representative row leaves (issue #55)', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, lineConfig({ seriesKey: 'grp' }));
    // Two rows share grp 'X'; the first (ord1) is the representative the series binds to.
    store.applyDelta(
      delta({
        upserts: [
          row(0, 'ord1', { grp: 'X', ts: 1, price: 1 }),
          row(1, 'ord2', { grp: 'X', ts: 1, price: 2 }),
        ],
        totalRows: 2,
      })
    );
    expect(controller.reconcile().added.map((i) => i.id)).toEqual(['X']); // one series for value X

    // Delete the representative ord1; ord2 still carries X. True group-by: the series SURVIVES, re-pointed
    // to ord2 with NO evict/add churn (same series id — the ECharts series stays registered; only the
    // append buffer restarts from the new representative). Under the prior evict-then-re-add, X churned
    // and could lose its cap slot to a new value processed before ord2.
    store.applyDelta(delta({ deletes: [{ index: 0, key: 'ord1' }], totalRows: 1 }));
    const { added, evicted } = controller.reconcile();
    expect(evicted).toEqual([]); // not dropped
    expect(added).toEqual([]); // not re-added — same id, re-pointed in place
    expect(controller.feeds.map((f) => f.id)).toEqual(['X']); // still one live series for X
  });

  it('drops a non-key value only when NO loaded row carries it (issue #55)', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, lineConfig({ seriesKey: 'grp' }));
    store.applyDelta(
      delta({
        upserts: [
          row(0, 'ord1', { grp: 'X', ts: 1, price: 1 }),
          row(1, 'ord2', { grp: 'X', ts: 1, price: 2 }),
        ],
        totalRows: 2,
      })
    );
    controller.reconcile();

    // Delete BOTH carriers of X: now no loaded row has the value → the series is evicted.
    store.applyDelta(
      delta({
        deletes: [
          { index: 0, key: 'ord1' },
          { index: 1, key: 'ord2' },
        ],
        totalRows: 0,
      })
    );
    const { evicted } = controller.reconcile();
    expect(evicted).toEqual(['X']);
    expect(controller.feeds.map((f) => f.id)).toEqual([]);
  });

  it('re-points when the representative stays loaded but changes its value (issue #55)', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, lineConfig({ seriesKey: 'grp' }));
    // ord1 is the representative of X; ord2 also carries X.
    store.applyDelta(
      delta({
        upserts: [
          row(0, 'ord1', { grp: 'X', ts: 1, price: 1 }),
          row(1, 'ord2', { grp: 'X', ts: 1, price: 2 }),
        ],
        totalRows: 2,
      })
    );
    expect(controller.reconcile().added.map((i) => i.id)).toEqual(['X']);

    // ord1 (the rep) STAYS loaded but changes its group to Y; ord2 still carries X. X must re-point to
    // ord2 (its true carrier) — not keep binding to ord1, which no longer carries X — and Y is a new value.
    store.applyDelta(
      delta({ patches: [row(0, 'ord1', { grp: 'Y', ts: 2, price: 5 })], totalRows: 2 })
    );
    const { added, evicted } = controller.reconcile();
    expect(evicted).toEqual([]); // X survives (ord2 carries it)
    expect(added.map((i) => i.id)).toEqual(['Y']); // ord1's new value is a new series
    expect(controller.feeds.map((f) => f.id).sort()).toEqual(['X', 'Y']);

    // Prove the binding: new distinct points for each carrier — X must track ord2, Y must track ord1.
    store.applyDelta(
      delta({
        patches: [
          row(0, 'ord1', { grp: 'Y', ts: 3, price: 99 }),
          row(1, 'ord2', { grp: 'X', ts: 3, price: 20 }),
        ],
        totalRows: 2,
      })
    );
    controller.reconcile();
    expect(
      controller.feeds
        .find((f) => f.id === 'X')
        ?.renderData()
        .at(-1)
    ).toEqual([3, 20]); // ord2
    expect(
      controller.feeds
        .find((f) => f.id === 'Y')
        ?.renderData()
        .at(-1)
    ).toEqual([3, 99]); // ord1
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
  dispose(): void {
    /* no-op stub */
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

describe('createGaugeFeed (#123)', () => {
  const BINDING = { keyColumn: 'core', keyValue: 'total', column: 'percent' };

  function seed(store: PanelStore, rows: [number, string, number][]): void {
    store.applyDelta(
      delta({
        upserts: rows.map(([index, core, percent]) => row(index, core, { core, percent })),
        totalRows: rows.length,
      })
    );
  }

  it('matches the BOUND row by key-column value — never position — and degrades to NaN', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createGaugeFeed(store, BINDING, 'gauge-value', () => undefined);
    // cpu0 sits at index 0: a positional read would deliver 7 — the #123 blocker's regression pin.
    seed(store, [
      [0, 'cpu0', 7],
      [1, 'total', 42],
    ]);
    expect(feed.renderData()).toEqual([42]);

    // The bound row disappearing degrades to the awaiting NaN, not another row's value.
    store.applyDelta(delta({ deletes: [{ index: 1, key: 'total' }], totalRows: 1 }));
    const data = feed.renderData();
    expect(Number.isNaN(data[0])).toBe(true);
    feed.dispose();
  });

  it('dirty tracks value CHANGES (no re-dirty on identical values)', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createGaugeFeed(store, BINDING, 'gauge-value', () => undefined);
    seed(store, [[0, 'total', 10]]);
    expect(feed.dirty).toBe(true);
    feed.renderData();
    expect(feed.dirty).toBe(false);

    seed(store, [[0, 'total', 10]]); // identical value → no dirty
    expect(feed.dirty).toBe(false);
    seed(store, [[0, 'total', 11]]);
    expect(feed.dirty).toBe(true);
    feed.dispose();
  });

  it('setWindow marks dirty so a chart re-init (theme switch) re-supplies a LIVE dial (review)', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createGaugeFeed(store, BINDING, 'gauge-value', () => undefined);
    seed(store, [[0, 'total', 55]]);
    feed.renderData();
    expect(feed.dirty).toBe(false);
    feed.setWindow(400);
    expect(feed.dirty).toBe(true);
    expect(feed.renderData()).toEqual([55]);
    feed.dispose();
  });

  it('dispose stops the store subscription', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createGaugeFeed(store, BINDING, 'gauge-value', () => undefined);
    seed(store, [[0, 'total', 1]]);
    feed.renderData();
    feed.dispose();
    seed(store, [[0, 'total', 99]]);
    expect(feed.dirty).toBe(false);
  });
});

describe('createGaugeFeed — the drawn region name (#132)', () => {
  const BINDING = { keyColumn: 'core', keyValue: 'total', column: 'percent' };

  function seedTotal(store: PanelStore, percent: number): void {
    store.applyDelta(
      delta({ upserts: [row(0, 'total', { core: 'total', percent })], totalRows: 1 })
    );
  }

  /** A label source whose name is swappable, mirroring the shell's live accessor. */
  function labelSource(initial: string | undefined): {
    source: { get: () => string | undefined; widthFor: () => number };
    set: (next: string | undefined) => void;
  } {
    let name = initial;
    return {
      source: { get: () => name, widthFor: () => 200 },
      set: (next) => {
        name = next;
      },
    };
  }

  it('emits a NAMED datum with a truncation box once it knows its pixel width', () => {
    const store = new PanelStore(immediateRaf);
    const { source } = labelSource('CPU');
    const feed = createGaugeFeed(store, BINDING, 'g', () => undefined, source);
    seedTotal(store, 42);

    // The name is present as soon as there IS one — the box only sizes its bound, and an unknown
    // box falls back rather than suppressing the name (a nameless dial is the failure mode).
    expect((feed.renderData()[0] as { name: string }).name).toBe('CPU');

    feed.setWindow(620, 190);
    const datum = feed.renderData()[0] as {
      name: string;
      value: number;
      title: { overflow: string; ellipsis: string; width: number };
    };
    expect(datum.name).toBe('CPU'); // ECharts renders a gauge title from the DATUM's name
    expect(datum.value).toBe(42);
    // Canvas text has no CSS ellipsis — the bound is what stops a long name at the region edge.
    expect(datum.title).toEqual({ overflow: 'truncate', ellipsis: '…', width: 200 });
    feed.dispose();
  });

  it('a live rename lands through setWindow — no rebuild, no config change (#132)', () => {
    const store = new PanelStore(immediateRaf);
    const { source, set } = labelSource('CPU');
    const feed = createGaugeFeed(store, BINDING, 'g', () => undefined, source);
    seedTotal(store, 42);
    feed.setWindow(400, 400);
    feed.renderData();

    set('Processor');
    // The shell's chrome repaint calls setWindow; the name is re-READ, never captured.
    feed.setWindow(400, 400);
    expect(feed.dirty).toBe(true);
    expect((feed.renderData()[0] as { name: string }).name).toBe('Processor');
    feed.dispose();
  });

  it('no name (or no label source at all) emits the bare value — an unnamed dial draws none', () => {
    const store = new PanelStore(immediateRaf);
    const { source, set } = labelSource('CPU');
    const feed = createGaugeFeed(store, BINDING, 'g', () => undefined, source);
    seedTotal(store, 42);
    feed.setWindow(400, 400);
    expect((feed.renderData()[0] as { name?: string }).name).toBe('CPU');

    set(undefined); // the title was removed live, or the panel dropped to a single view
    feed.setWindow(400, 400);
    expect(feed.renderData()).toEqual([42]);
    feed.dispose();

    const plain = createGaugeFeed(store, BINDING, 'g', () => undefined);
    plain.setWindow(400, 400);
    expect(plain.renderData()).toEqual([42]);
    plain.dispose();
  });

  it('re-bounds the name on a VERTICAL resize — the bound tracks the dial, not just the width', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createGaugeFeed(store, BINDING, 'g', () => undefined, {
      get: () => 'CPU',
      widthFor: (w, h) => gaugeLabelWidth('bottom', w, h),
    });
    seedTotal(store, 42);

    feed.setWindow(620, 400);
    const tall = (feed.renderData()[0] as { title: { width: number } }).title.width;
    // Same width, much shorter region: the dial shrinks, so the label's free span shrinks with it.
    feed.setWindow(620, 190);
    const short = (feed.renderData()[0] as { title: { width: number } }).title.width;
    expect(short).toBeLessThan(tall);
    expect(short).toBe(gaugeLabelWidth('bottom', 620, 190));
    feed.dispose();
  });

  it('a dial mounted at 0×0 (background tab) never collapses its name to an ellipsis', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createGaugeFeed(store, BINDING, 'g', () => undefined, {
      get: () => 'CPU',
      widthFor: (w, h) => gaugeLabelWidth('bottom', w, h),
    });
    seedTotal(store, 42);

    // A hidden panel measures 0×0 at mount; on show the width arrives. An unknown height must not
    // drive the bound to 1px — the name would render as a bare "…" while its caption is clipped.
    feed.setWindow(0, 0);
    feed.setWindow(400, 0);
    const datum = feed.renderData()[0] as { name: string; title: { width: number } };
    expect(datum.name).toBe('CPU');
    expect(datum.title.width).toBeGreaterThan(1);
    expect(datum.title.width).toBe(gaugeLabelWidth('bottom', 400, 0));
    feed.dispose();
  });

  it('keeps the awaiting-value datum named, so a dial that has no reading is still identified', () => {
    const store = new PanelStore(immediateRaf);
    const { source } = labelSource('Memory');
    const feed = createGaugeFeed(store, BINDING, 'g', () => undefined, source);
    feed.setWindow(400, 400);
    const datum = feed.renderData()[0] as { name: string; value: number };
    expect(datum.name).toBe('Memory');
    expect(Number.isNaN(datum.value)).toBe(true);
    feed.dispose();
  });
});

describe('createPieFeed (#124)', () => {
  const BINDING = { category: 'name', value: 'rss' };
  const RAMP = ['red', 'green', 'blue'];

  function seed(store: PanelStore, rows: [number, string, string, number][]): void {
    store.applyDelta(
      delta({
        upserts: rows.map(([index, key, name, rss]) => row(index, key, { name, rss })),
        totalRows: rows.length,
      })
    );
  }

  it('renders the window as keyed slices — duplicate labels stay DISTINCT with distinct colors (T18)', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createPieFeed(
      store,
      BINDING,
      'pie-slices',
      () => RAMP,
      () => undefined
    );
    seed(store, [
      [0, 'pid1', 'chrome', 500],
      [1, 'pid2', 'chrome', 300],
      [2, 'pid3', 'java', 200],
    ]);
    const slices = feed.renderData() as {
      name: string;
      value: number;
      itemStyle?: { color: string };
    }[];
    expect(slices.map((s) => s.name)).toEqual(['chrome', 'chrome', 'java']);
    expect(slices.map((s) => s.value)).toEqual([500, 300, 200]);
    // Two 'chrome' slices must NOT share a color (ECharts' name-memoized palette would merge them).
    expect(slices[0]?.itemStyle?.color).not.toBe(slices[1]?.itemStyle?.color);
    feed.dispose();
  });

  it('first-seen colors are stable across a re-rank', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createPieFeed(
      store,
      BINDING,
      'pie-slices',
      () => RAMP,
      () => undefined
    );
    seed(store, [
      [0, 'a', 'A', 500],
      [1, 'b', 'B', 300],
    ]);
    const before = feed.renderData() as { itemStyle?: { color: string } }[];
    // Re-rank: b overtakes a (moves swap the indices).
    seed(store, [
      [0, 'b', 'B', 900],
      [1, 'a', 'A', 500],
    ]);
    const after = feed.renderData() as { name: string; itemStyle?: { color: string } }[];
    expect(after.map((s) => s.name)).toEqual(['B', 'A']);
    expect(after[1]?.itemStyle?.color).toBe(before[0]?.itemStyle?.color); // A keeps its color
    expect(after[0]?.itemStyle?.color).toBe(before[1]?.itemStyle?.color); // B keeps its color
    feed.dispose();
  });

  it('empty or all-degenerate windows emit NO slices (the no-data state, never equal slices)', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createPieFeed(
      store,
      BINDING,
      'pie-slices',
      () => RAMP,
      () => undefined
    );
    expect(feed.renderData()).toEqual([]);
    seed(store, [
      [0, 'a', 'A', 0],
      [1, 'b', 'B', 0],
    ]);
    expect(feed.renderData()).toEqual([]);
    // One positive value → the window renders (the zero slice kept at zero angle).
    seed(store, [
      [0, 'a', 'A', 10],
      [1, 'b', 'B', 0],
    ]);
    const slices = feed.renderData() as { value: number }[];
    expect(slices.map((s) => s.value)).toEqual([10, 0]);
    feed.dispose();
  });

  it('boundary churn past the ramp size: an entrant takes the DEPARTED slice color, live stay distinct', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createPieFeed(
      store,
      BINDING,
      'pie-slices',
      () => RAMP,
      () => undefined
    );
    // Fill the whole 3-color ramp.
    seed(store, [
      [0, 'a', 'A', 30],
      [1, 'b', 'B', 20],
      [2, 'c', 'C', 10],
    ]);
    const before = feed.renderData() as { name: string; itemStyle?: { color: string } }[];
    // 'c' drops out of the window (windowed subscriptions delete departing rows); entrant 'd'
    // arrives — the ever-seen counter this pins against wrapped to index 0 here, coloring 'd'
    // like the still-visible rank-1 'a'.
    store.applyDelta(
      delta({
        deletes: [{ index: 2, key: 'c' }],
        upserts: [row(2, 'd', { name: 'D', rss: 15 })],
        totalRows: 3,
      })
    );
    const after = feed.renderData() as { name: string; itemStyle?: { color: string } }[];
    expect(after.map((s) => s.name)).toEqual(['A', 'B', 'D']);
    expect(after[0]?.itemStyle?.color).toBe(before[0]?.itemStyle?.color);
    expect(after[1]?.itemStyle?.color).toBe(before[1]?.itemStyle?.color);
    expect(after[2]?.itemStyle?.color).toBe(before[2]?.itemStyle?.color); // freed by 'c'
    expect(new Set(after.map((s) => s.itemStyle?.color)).size).toBe(3);
    feed.dispose();
  });

  it('a theme switch re-colors held positions through getPalette on setWindow', () => {
    const store = new PanelStore(immediateRaf);
    let ramp: readonly string[] = RAMP;
    const feed = createPieFeed(
      store,
      BINDING,
      'pie-slices',
      () => ramp,
      () => undefined
    );
    seed(store, [
      [0, 'a', 'A', 30],
      [1, 'b', 'B', 20],
    ]);
    feed.renderData();
    // The chart re-init (theme switch) path: build() re-runs setWindow with the fresh ramp live.
    ramp = ['cyan', 'magenta', 'yellow'];
    feed.setWindow(400);
    expect(feed.dirty).toBe(true);
    const after = feed.renderData() as { itemStyle?: { color: string } }[];
    // Same held positions, fresh ramp — never the stale mount-time colors (review).
    expect(after.map((s) => s.itemStyle?.color)).toEqual(['cyan', 'magenta']);
    feed.dispose();
  });

  it('a non-finite or absent value renders that slice at 0 (T18)', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createPieFeed(
      store,
      BINDING,
      'pie-slices',
      () => RAMP,
      () => undefined
    );
    store.applyDelta(
      delta({
        upserts: [row(0, 'a', { name: 'A', rss: 10 }), row(1, 'b', { name: 'B' })],
        totalRows: 2,
      })
    );
    const slices = feed.renderData() as { name: string; value: number }[];
    expect(slices.map((s) => s.value)).toEqual([10, 0]);
    feed.dispose();
  });

  it('blank categories label as (blank); setWindow re-supplies after a re-init', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createPieFeed(
      store,
      BINDING,
      'pie-slices',
      () => RAMP,
      () => undefined
    );
    store.applyDelta(delta({ upserts: [row(0, 'k', { name: '', rss: 5 })], totalRows: 1 }));
    const slices = feed.renderData() as { name: string }[];
    expect(slices[0]?.name).toBe('(blank)');
    expect(feed.dirty).toBe(false);
    feed.setWindow(400);
    expect(feed.dirty).toBe(true);
    feed.dispose();
  });
});

describe('createSeriesKeyController — history backfill (#136)', () => {
  const config: ChartViewConfig = {
    chartType: 'line',
    series: [{ id: 's', column: 'percent' }],
    xAxis: { column: 'sampleTime', type: 'time' },
    seriesKey: 'core',
    seriesCap: 8,
    historyDepth: 100,
  };
  /** Harvested rows for one seriesKey value, in the server's newest-first order. */
  const history = (core: string, points: [number, number][]): Map<string, PanelRow[]> =>
    new Map([
      [
        core,
        points.map(([sampleTime, percent], i) => ({
          key: `${core}@${String(sampleTime)}`,
          index: i,
          fields: { core, sampleTime, percent },
        })),
      ],
    ]);

  it('seeds a series built AFTER the harvest — the fan-out discovers values lazily', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, config);

    // The harvest lands first: no row has arrived, so no feed exists for 'cpu0' yet.
    controller.seedHistory(
      history('cpu0', [
        [300, 3],
        [100, 1],
        [200, 2],
      ])
    );
    expect(controller.feeds).toHaveLength(0);

    store.applyDelta(
      delta({ upserts: [row(0, 'k', { core: 'cpu0', sampleTime: 400, percent: 4 })], totalRows: 1 })
    );
    controller.reconcile();

    // The retained rows drained into the feed when it was built — and sorted ascending underneath
    // the live point, which `push` would have dropped as out-of-order.
    expect(controller.feeds[0]?.renderData()).toEqual([
      [100, 1],
      [200, 2],
      [300, 3],
      [400, 4],
    ]);
  });

  it('seeds a series that already exists when the harvest lands', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, config);
    store.applyDelta(
      delta({ upserts: [row(0, 'k', { core: 'cpu0', sampleTime: 400, percent: 4 })], totalRows: 1 })
    );
    controller.reconcile();
    expect(controller.feeds[0]?.renderData()).toEqual([[400, 4]]);

    controller.seedHistory(history('cpu0', [[100, 1]]));

    expect(controller.feeds[0]?.renderData()).toEqual([
      [100, 1],
      [400, 4],
    ]);
  });

  it('seeds only the values it harvested, leaving other series untouched', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, config);
    store.applyDelta(
      delta({
        upserts: [
          row(0, 'k0', { core: 'cpu0', sampleTime: 400, percent: 4 }),
          row(1, 'k1', { core: 'total', sampleTime: 400, percent: 9 }),
        ],
        totalRows: 2,
      })
    );
    controller.reconcile();

    controller.seedHistory(history('cpu0', [[100, 1]]));

    expect(controller.feeds[0]?.renderData()).toHaveLength(2);
    expect(controller.feeds[1]?.renderData()).toEqual([[400, 9]]);
  });

  it('converts a micros x exactly as the live pump does', () => {
    // Seeded and streamed points MUST land on the same scale — the whole chart is one axis.
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, {
      ...config,
      xAxis: { column: 'sampleTime', type: 'time', microsToMillis: true },
    });
    controller.seedHistory(history('cpu0', [[100_000, 1]]));
    store.applyDelta(
      delta({
        upserts: [row(0, 'k', { core: 'cpu0', sampleTime: 200_000, percent: 2 })],
        totalRows: 1,
      })
    );
    controller.reconcile();

    expect(controller.feeds[0]?.renderData()).toEqual([
      [100, 1],
      [200, 2],
    ]);
  });

  it('re-seeds after a re-snapshot cleared the buffers, rather than losing the history', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, config);
    store.applyDelta(
      delta({ upserts: [row(0, 'k', { core: 'cpu0', sampleTime: 400, percent: 4 })], totalRows: 1 })
    );
    controller.reconcile();
    controller.seedHistory(history('cpu0', [[100, 1]]));

    // A gap re-snapshot drops every buffer's points by design (no mixed-epoch series)…
    store.beginResnapshot();
    store.commitResnapshot();
    store.applyDelta(
      delta({ upserts: [row(0, 'k', { core: 'cpu0', sampleTime: 500, percent: 5 })], totalRows: 1 })
    );
    controller.reconcile();
    expect(controller.feeds[0]?.renderData()).toEqual([[500, 5]]);

    // …and the fresh harvest for the new epoch restores the history under the new live points.
    controller.seedHistory(history('cpu0', [[100, 1]]));
    expect(controller.feeds[0]?.renderData()).toEqual([
      [100, 1],
      [500, 5],
    ]);
  });

  it('ignores a harvested row missing the x or y column', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, config);
    const partial: PanelRow[] = [
      { key: 'a', index: 0, fields: { core: 'cpu0', sampleTime: 100, percent: 1 } },
      { key: 'b', index: 1, fields: { core: 'cpu0', sampleTime: 200 } },
      { key: 'c', index: 2, fields: { core: 'cpu0', percent: 3 } },
    ];
    controller.seedHistory(new Map([['cpu0', partial]]));
    store.applyDelta(
      delta({ upserts: [row(0, 'k', { core: 'cpu0', sampleTime: 400, percent: 4 })], totalRows: 1 })
    );
    controller.reconcile();

    expect(controller.feeds[0]?.renderData()).toEqual([
      [100, 1],
      [400, 4],
    ]);
  });
});

describe('createSeriesKeyController — a re-harvest supersedes the previous one (#136)', () => {
  const config: ChartViewConfig = {
    chartType: 'line',
    series: [{ id: 's', column: 'percent' }],
    xAxis: { column: 'sampleTime', type: 'time' },
    seriesKey: 'core',
    seriesCap: 8,
    historyDepth: 100,
  };
  const history = (core: string, points: [number, number][]): Map<string, PanelRow[]> =>
    new Map([
      [
        core,
        points.map(([sampleTime, percent], i) => ({
          key: `${core}@${String(sampleTime)}`,
          index: i,
          fields: { core, sampleTime, percent },
        })),
      ],
    ]);

  it('drops the previous scope’s seeded points when the harvest is invalidated', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, config);
    store.applyDelta(
      delta({ upserts: [row(0, 'k', { core: 'cpu0', sampleTime: 400, percent: 4 })], totalRows: 1 })
    );
    controller.reconcile();
    controller.seedHistory(history('cpu0', [[100, 1]]));
    expect(controller.feeds[0]?.renderData()).toHaveLength(2);

    // A link re-point (or a source restart) invalidates the harvest: the source reports an empty
    // map first, and the surviving series must lose the OLD scope's past — not keep it merged.
    controller.seedHistory(new Map());
    expect(controller.feeds[0]?.renderData()).toEqual([[400, 4]]);

    // …then the new scope's harvest lands.
    controller.seedHistory(history('cpu0', [[300, 3]]));
    expect(controller.feeds[0]?.renderData()).toEqual([
      [300, 3],
      [400, 4],
    ]);
  });
});

describe('a lost frame must not disable the chart (#130, #168)', () => {
  beforeEach(() => {
    vi.useFakeTimers();
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  /** A feed that is always dirty, so any flush writes something observable. */
  const alwaysDirty = (id: string): SeriesFeed => ({
    id,
    get dirty(): boolean {
      return true;
    },
    renderData: () => [[1, 2]],
    setWindow: () => undefined,
    dispose: () => undefined,
  });

  it('flushes on the fallback when the frame never comes, and stays schedulable', () => {
    // The measured failure: one armed request, no frame, and every later request dropped on the
    // latch — twenty seconds of live data written to a chart that had stopped listening.
    const setOption = vi.fn();
    const scheduler = createFlushScheduler({ setOption }, [alwaysDirty('s1')], () => undefined);

    scheduler.request();
    expect(setOption).not.toHaveBeenCalled();
    vi.advanceTimersByTime(FRAME_FALLBACK_MS);
    expect(setOption).toHaveBeenCalledTimes(1);

    // And the latch cleared: the NEXT request is not swallowed, which is the half that turned a
    // dropped frame into a permanent freeze rather than a stutter.
    scheduler.request();
    vi.advanceTimersByTime(FRAME_FALLBACK_MS);
    expect(setOption).toHaveBeenCalledTimes(2);
  });

  it('a disposed scheduler is not woken by the pending timer', () => {
    const setOption = vi.fn();
    const scheduler = createFlushScheduler({ setOption }, [alwaysDirty('s1')], () => undefined);
    scheduler.request();
    scheduler.dispose();
    vi.advanceTimersByTime(FRAME_FALLBACK_MS * 4);
    expect(setOption).not.toHaveBeenCalled();
  });
});
