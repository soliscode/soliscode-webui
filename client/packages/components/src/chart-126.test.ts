/**
 * #126 wiring: the heatmap's feed (heatmap.md T31) through the flush and its option patch, the option
 * shape, and the T30 note kind.
 */
import { PanelStore } from '@soliscode/connection';
import type { DecodedDelta, DecodedRow } from '@soliscode/connection';
import { describe, expect, it } from 'vitest';

import { buildChartOption, HEATMAP_NO_DATA_ID, nameTooltip } from './chart-options.js';
import { createFlushScheduler, createHeatmapFeed, type ChartTarget } from './chart-stream.js';
import { noteReporterFor, rowNoteKind } from './solis-chart.js';

function delta(partial: Partial<DecodedDelta>): DecodedDelta {
  return { upserts: [], patches: [], deletes: [], moves: [], totalRows: 0, ...partial };
}
function row(index: number, key: string, fields: Record<string, string | number> = {}): DecodedRow {
  return { index, key, fields };
}
function immediateRaf(cb: () => void): void {
  cb();
}
function recorder(): ChartTarget & { calls: Record<string, unknown>[] } {
  const calls: Record<string, unknown>[] = [];
  return {
    calls,
    setOption(option): void {
      calls.push(option);
    },
  };
}

const BINDING = { x: 't', y: 'core', value: 'pct', min: 0, max: 100 };

describe('createHeatmapFeed (T31)', () => {
  it('paints cells with both axes, the scale and its theme colour, in ONE setOption', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createHeatmapFeed(
      store,
      BINDING,
      'hm',
      HEATMAP_NO_DATA_ID,
      () => ({ text: '#abc', hue: '#123456' }),
      () => undefined
    );
    // Window order (x descending): the first row on a pair wins it.
    store.applyDelta(
      delta({
        upserts: [
          row(0, 'cpu1@2', { t: 2, core: 'cpu1', pct: 40 }),
          row(1, 'cpu0@2', { t: 2, core: 'cpu0', pct: 120 }),
          row(2, 'cpu0@1', { t: 1, core: 'cpu0', pct: 10 }),
          row(3, 'dup', { t: 1, core: 'cpu0', pct: 99 }),
        ],
        totalRows: 4,
      })
    );
    const target = recorder();
    createFlushScheduler(target, [feed], immediateRaf).flush();
    expect(target.calls).toHaveLength(1);
    const call = target.calls[0];
    expect(call?.['xAxis']).toEqual({ data: ['1', '2'] });
    expect(call?.['yAxis']).toEqual({ data: ['cpu0', 'cpu1'] });
    expect(call?.['visualMap']).toEqual({
      min: 0,
      max: 100,
      inRange: { color: ['#123456'], colorAlpha: [0.15, 1] },
      text: ['100', '0'],
      textStyle: { color: '#abc' },
    });
    expect(call?.['graphic']).toEqual([
      { id: HEATMAP_NO_DATA_ID, invisible: true, style: { fill: '#abc' } },
    ]);
    const series = (call?.['series'] ?? []) as { id: string; data: unknown[] }[];
    expect(series[0]?.id).toBe('hm');
    expect(series[0]?.data).toEqual([
      { name: '2 · cpu1: 40', value: [1, 1, 40, 40] },
      // Above the fixed scale: the edge colour, the raw value kept.
      { name: '2 · cpu0: 120', value: [1, 0, 100, 120] },
      { name: '1 · cpu0: 10', value: [0, 0, 10, 10] },
    ]);
    expect(feed.notDrawn?.()).toBe(1);
  });

  it('shows the no-data text with no cells, and re-supplies everything after a re-init', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createHeatmapFeed(
      store,
      { x: 't', y: 'core', value: 'pct' },
      'hm',
      HEATMAP_NO_DATA_ID,
      () => ({ hue: '#123456' }),
      () => undefined
    );
    feed.renderData();
    expect(feed.optionPatch?.()).toMatchObject({
      xAxis: { data: [] },
      yAxis: { data: [] },
      graphic: [{ id: HEATMAP_NO_DATA_ID, invisible: false }],
    });
    expect(feed.dirty).toBe(false);
    feed.setWindow(400);
    expect(feed.dirty).toBe(true);
  });
});

describe('the heatmap option (T31)', () => {
  const option = buildChartOption({
    chartType: 'heatmap',
    series: [],
    xAxis: { column: '', type: 'time' },
    historyDepth: 10,
    heatmap: { ...BINDING, limit: 10 },
  });

  it('is self-contained: two category axes, y top-down, a colour key on the colour dimension', () => {
    expect(option.xAxis).toMatchObject({ type: 'category', data: [] });
    expect(option.yAxis).toMatchObject({ type: 'category', data: [], inverse: true });
    expect(option.visualMap).toMatchObject({ type: 'continuous', dimension: 2 });
    expect(option.series).toMatchObject([{ type: 'heatmap' }]);
    expect(option.graphic).toMatchObject([{ id: HEATMAP_NO_DATA_ID, invisible: false }]);
    expect(option.legend).toBeUndefined();
    expect(option.dataZoom).toBeUndefined();
  });

  it('shows the tooltip through nameTooltip, which HTML-encodes the cell name (#349)', () => {
    // A function formatter's return value is inserted as raw HTML, and the cell name carries labels
    // from data: chart-349.test.ts pins the encoding.
    expect(option.tooltip).toEqual({ trigger: 'item', formatter: nameTooltip });
  });
});

describe("noteReporterFor: the mount's note gate (T30)", () => {
  it("reports a heatmap's rows, and nothing for a chart without a population", () => {
    const store = { size: () => 1000, total: () => 6600 };
    const feeds = [{ notDrawn: () => 2 }];
    const seen: unknown[] = [];
    noteReporterFor('heatmap', store, feeds, (note) => seen.push(note))();
    expect(seen).toEqual([{ kind: 'rows', shown: 1000, total: 6600, notDrawn: 2 }]);
    noteReporterFor('line', store, feeds, (note) => seen.push(note))();
    noteReporterFor('heatmap', store, feeds, undefined)();
    expect(seen).toHaveLength(1);
  });
});

describe('rowNoteKind (T30)', () => {
  it('reports rows for a heatmap and nothing for a type without a population', () => {
    expect(rowNoteKind('heatmap')).toBe('rows');
    expect(rowNoteKind('scatter')).toBe('points');
    expect(rowNoteKind('histogram')).toBe('values');
    expect(rowNoteKind('pie')).toBeUndefined();
    expect(rowNoteKind('line')).toBeUndefined();
  });
});
