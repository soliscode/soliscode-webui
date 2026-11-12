/**
 * #280 wiring: the flush's stack alignment (line-bar-area.md T26), the row-window feeds (scatter T28,
 * histogram T29), the option patch, and the option shapes for stacks and the second axis (T27).
 */
import { PanelStore } from '@soliscode/connection';
import type { DecodedDelta, DecodedRow } from '@soliscode/connection';
import { describe, expect, it } from 'vitest';

import type { ChartViewConfig } from './chart-config.js';
import {
  AXIS_NAME_BAND,
  buildChartOption,
  buildSeries,
  HISTOGRAM_NO_DATA_ID,
} from './chart-options.js';
import {
  createFlushScheduler,
  createHistogramFeed,
  createScatterFeed,
  createSeriesFeeds,
  createSeriesKeyController,
  type ChartDatum,
  type ChartTarget,
} from './chart-stream.js';
import { createRowNoteReporter } from './solis-chart.js';

function delta(partial: Partial<DecodedDelta>): DecodedDelta {
  return { upserts: [], patches: [], deletes: [], moves: [], totalRows: 0, ...partial };
}
function row(index: number, key: string, fields: Record<string, string | number> = {}): DecodedRow {
  return { index, key, fields };
}
function immediateRaf(cb: () => void): void {
  cb();
}

/** A chart target that records every setOption. */
function recorder(): ChartTarget & { calls: Record<string, unknown>[] } {
  const calls: Record<string, unknown>[] = [];
  return {
    calls,
    setOption(option): void {
      calls.push(option);
    },
  };
}

function seriesOf(call: Record<string, unknown> | undefined): Map<string, ChartDatum[]> {
  const list = (call?.['series'] ?? []) as { id: string; data: ChartDatum[] }[];
  return new Map(list.map((s) => [s.id, s.data]));
}

const STACKED: ChartViewConfig = {
  chartType: 'area',
  series: [{ id: 's', column: 'v', stack: 'g' }],
  xAxis: { column: 't', type: 'value' },
  seriesKey: 'k',
  historyDepth: 100,
};

describe('flush: a stack group is aligned and repainted whole (T26)', () => {
  it('sends every member on one x grid, even when the members sample on different clocks', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, STACKED);
    store.applyDelta(
      delta({
        upserts: [row(0, 'a', { k: 'a', t: 1, v: 1 }), row(1, 'b', { k: 'b', t: 2, v: 20 })],
        totalRows: 2,
      })
    );
    controller.reconcile();
    store.applyDelta(delta({ patches: [row(0, 'a', { k: 'a', t: 3, v: 3 })], totalRows: 2 }));
    const target = recorder();
    createFlushScheduler(target, controller.feeds, immediateRaf).flush();
    const sent = seriesOf(target.calls[0]);
    // Grid = {1, 2, 3}; a holds 1 until it samples 3, b is null before its first point at 2.
    expect(sent.get('a')).toEqual([
      [1, 1],
      [2, 1],
      [3, 3],
    ]);
    expect(sent.get('b')).toEqual([
      [1, null],
      [2, 20],
      [3, 20],
    ]);
  });

  it('repaints the whole group when only one member changed', () => {
    const store = new PanelStore(immediateRaf);
    const controller = createSeriesKeyController(store, STACKED);
    store.applyDelta(
      delta({
        upserts: [row(0, 'a', { k: 'a', t: 1, v: 1 }), row(1, 'b', { k: 'b', t: 1, v: 2 })],
        totalRows: 2,
      })
    );
    controller.reconcile();
    const target = recorder();
    const scheduler = createFlushScheduler(target, controller.feeds, immediateRaf);
    scheduler.flush();
    store.applyDelta(delta({ patches: [row(1, 'b', { k: 'b', t: 2, v: 5 })], totalRows: 2 }));
    scheduler.flush();
    const second = seriesOf(target.calls[1]);
    expect([...second.keys()].sort()).toEqual(['a', 'b']);
    expect(second.get('a')).toEqual([
      [1, 1],
      [2, 1],
    ]);
  });

  it('leaves an unstacked series on the existing path, and does not paint an idle group', () => {
    const store = new PanelStore(immediateRaf);
    const config: ChartViewConfig = {
      chartType: 'line',
      series: [
        { id: 'plain', column: 'p' },
        { id: 'x1', column: 'a', stack: 'g' },
        { id: 'x2', column: 'b', stack: 'g' },
      ],
      xAxis: { column: 't', type: 'value' },
      historyDepth: 100,
    };
    const feeds = createSeriesFeeds(store, config);
    store.applyDelta(delta({ upserts: [row(0, 'r', { t: 1, p: 9, a: 1, b: 2 })], totalRows: 1 }));
    const target = recorder();
    const scheduler = createFlushScheduler(target, feeds, immediateRaf);
    scheduler.flush();
    expect(seriesOf(target.calls[0]).get('plain')).toEqual([[1, 9]]);
    scheduler.flush();
    expect(target.calls).toHaveLength(1);
  });

  it('never sums a group across axes: the stack key carries the axis', () => {
    const left = buildSeries('line', { id: 'a', column: 'a', stack: 'g' }, { id: 'a', name: 'a' });
    const right = buildSeries(
      'line',
      { id: 'b', column: 'b', stack: 'g', yAxis: 'right' },
      { id: 'b', name: 'b' }
    );
    expect(left).toMatchObject({ stack: 'left:g', step: 'end' });
    expect(right).toMatchObject({ stack: 'right:g', yAxisIndex: 1 });
  });
});

describe('createScatterFeed (T28)', () => {
  it('draws one point per row, so two rows at one x are two points', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createScatterFeed(
      store,
      { id: 's', column: 'y' },
      's',
      { x: 'x', label: 'sym' },
      () => undefined
    );
    store.applyDelta(
      delta({
        upserts: [row(0, 'a', { x: 1, y: 10, sym: 'A' }), row(1, 'b', { x: 1, y: 20, sym: 'B' })],
        totalRows: 2,
      })
    );
    expect(feed?.renderData()).toEqual([
      { value: [1, 10], name: 'A' },
      { value: [1, 20], name: 'B' },
    ]);
  });

  it('skips and counts a point with a missing or non-finite coordinate; converts a timestamp x', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createScatterFeed(
      store,
      { id: 's', column: 'y' },
      's',
      { x: 'x', xMicrosToMillis: true },
      () => undefined
    );
    store.applyDelta(
      delta({
        upserts: [
          row(0, 'a', { x: 5000, y: 1 }),
          row(1, 'b', { x: 6000 }),
          row(2, 'c', { x: 'n/a', y: 2 }),
        ],
        totalRows: 3,
      })
    );
    expect(feed?.renderData()).toEqual([{ value: [5, 1] }]);
    expect(feed?.notDrawn?.()).toBe(2);
  });

  it('is null for a series with no column, like every cartesian builder', () => {
    expect(
      createScatterFeed(new PanelStore(immediateRaf), { id: 's' }, 's', { x: 'x' }, () => undefined)
    ).toBeNull();
  });
});

describe('createHistogramFeed (T29)', () => {
  it('paints counts with their labels and hides the no-data text, in ONE setOption', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createHistogramFeed(
      store,
      { column: 'v', bins: 2, min: 0, max: 10 },
      'h',
      HISTOGRAM_NO_DATA_ID,
      () => '#abc',
      () => undefined
    );
    store.applyDelta(
      delta({
        upserts: [row(0, 'a', { v: 1 }), row(1, 'b', { v: 7 }), row(2, 'c', { v: 99 })],
        totalRows: 3,
      })
    );
    const target = recorder();
    createFlushScheduler(target, [feed], immediateRaf).flush();
    expect(target.calls).toHaveLength(1);
    const call = target.calls[0];
    expect(call?.['xAxis']).toEqual({ data: ['0', '5'] });
    expect(call?.['graphic']).toEqual([
      { id: HISTOGRAM_NO_DATA_ID, invisible: true, style: { fill: '#abc' } },
    ]);
    expect(seriesOf(call).get('h')).toEqual([
      { name: '[0, 5)', value: 1 },
      { name: '[5, 10]', value: 1 },
    ]);
    expect(feed.notDrawn?.()).toBe(1);
  });

  it('shows the no-data text when nothing was counted, and re-supplies everything after a re-init', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createHistogramFeed(
      store,
      { column: 'v', bins: 3 },
      'h',
      HISTOGRAM_NO_DATA_ID,
      () => undefined,
      () => undefined
    );
    feed.renderData();
    expect(feed.optionPatch?.()).toEqual({
      xAxis: { data: [] },
      graphic: [{ id: HISTOGRAM_NO_DATA_ID, invisible: false }],
    });
    expect(feed.dirty).toBe(false);
    feed.setWindow(400);
    expect(feed.dirty).toBe(true);
  });
});

describe('option shapes (T26/T27/T28/T29)', () => {
  const base: ChartViewConfig = {
    chartType: 'line',
    series: [
      { id: 'a', column: 'a', stack: 'g' },
      { id: 'b', column: 'b', yAxis: 'right' },
    ],
    xAxis: { column: 't', type: 'time' },
    historyDepth: 10,
  };

  it('adds a right axis without split lines, and includes zero on an axis carrying a stack', () => {
    const option = buildChartOption(base);
    expect(option.yAxis).toEqual([
      { type: 'value', scale: false },
      { type: 'value', scale: true, position: 'right', splitLine: { show: false } },
    ]);
  });

  it('names the axes and gives the names a band in the grid top inset', () => {
    const plain = buildChartOption(base);
    const named = buildChartOption({
      ...base,
      yAxes: { left: { name: 'Bytes' }, right: { name: '%' } },
    });
    const top = (o: typeof plain): number => (o.grid as { top: number }).top;
    expect(top(named) - top(plain)).toBe(AXIS_NAME_BAND);
    expect(named.yAxis).toMatchObject([{ name: 'Bytes' }, { name: '%' }]);
  });

  it('gives a scatter an item tooltip and scatter series', () => {
    const option = buildChartOption({
      chartType: 'scatter',
      series: [{ id: 's', column: 'y' }],
      xAxis: { column: 'x', type: 'value' },
      historyDepth: 10,
      scatter: { limit: 10 },
    });
    expect(option.tooltip).toEqual({ trigger: 'item' });
    expect(option.series).toMatchObject([{ id: 's', type: 'scatter' }]);
  });

  it('builds a self-contained histogram option with touching bars and the no-data text', () => {
    const option = buildChartOption({
      chartType: 'histogram',
      series: [],
      xAxis: { column: '', type: 'time' },
      historyDepth: 10,
      histogram: { column: 'v', bins: 5, limit: 10 },
    });
    expect(option.xAxis).toEqual({ type: 'category', data: [] });
    expect(option.series).toMatchObject([{ type: 'bar', barCategoryGap: '0%' }]);
    expect(option.graphic).toMatchObject([{ id: HISTOGRAM_NO_DATA_ID, invisible: false }]);
    expect(option.legend).toBeUndefined();
    expect(option.dataZoom).toBeUndefined();
  });
});

describe('createRowNoteReporter (charts.md T30)', () => {
  it('reports shown of total and the not-drawn counts summed across feeds, only when they change', () => {
    const store = new PanelStore(immediateRaf);
    const a = createScatterFeed(store, { id: 'a', column: 'y1' }, 'a', { x: 'x' }, () => undefined);
    const b = createScatterFeed(store, { id: 'b', column: 'y2' }, 'b', { x: 'x' }, () => undefined);
    const seen: unknown[] = [];
    const report = createRowNoteReporter(
      store,
      [a, b].filter((f) => f !== null),
      'points',
      (n) => {
        seen.push(n);
      }
    );
    store.onChange(report);
    // Row r1 lacks y2: one point not drawn, in the SECOND feed. 2 of 5 rows received.
    store.applyDelta(
      delta({
        upserts: [row(0, 'r0', { x: 1, y1: 1, y2: 1 }), row(1, 'r1', { x: 2, y1: 2 })],
        totalRows: 5,
      })
    );
    expect(seen).toEqual([{ kind: 'points', shown: 2, total: 5, notDrawn: 1 }]);
    // An identical change reports nothing new.
    store.applyDelta(delta({ patches: [row(0, 'r0', { x: 1, y1: 1, y2: 1 })], totalRows: 5 }));
    expect(seen).toHaveLength(1);
    // The whole population, fully drawn: the note clears with `undefined`.
    store.applyDelta(delta({ patches: [row(1, 'r1', { x: 2, y1: 2, y2: 2 })], totalRows: 2 }));
    expect(seen).toEqual([{ kind: 'points', shown: 2, total: 5, notDrawn: 1 }, undefined]);
  });
});
