import type { SeriesPoint } from '@soliscode/panel-sdk';
import { describe, expect, it } from 'vitest';

import {
  VOLUME_SERIES_ID,
  layoutOption,
  seriesOption,
  wantsVolumePane,
} from './candlestick-option.js';

const point = (x: number, values: Record<string, number>): SeriesPoint => ({
  x,
  get: (slot) => values[slot],
});
const COLORS = { up: '#0f0', down: '#f00' };

type Series = { id: string; type: string; data: unknown[]; itemStyle: Record<string, unknown> };

describe('wantsVolumePane', () => {
  it('needs volume bound, the option on, and at most one series', () => {
    expect(wantsVolumePane(true, true, 1)).toBe(true);
    expect(wantsVolumePane(true, true, 0)).toBe(true);
    expect(wantsVolumePane(false, true, 1)).toBe(false);
    expect(wantsVolumePane(true, false, 1)).toBe(false);
    expect(wantsVolumePane(true, true, 2)).toBe(false);
  });
});

describe('layoutOption', () => {
  it("the tooltip is axis-triggered: an item trigger would add ECharts' unescaped tooltip arrow (#309)", () => {
    // With trigger 'item', ECharts writes the series colour, unescaped, into the tooltip arrow's
    // style. The colours are serialised by the canvas (side-colors.ts canvasColor), so that is safe
    // too, but the axis trigger keeps the colour out of that path entirely.
    expect(layoutOption(false, false).tooltip).toMatchObject({ trigger: 'axis' });
    expect(layoutOption(true, true).tooltip).toMatchObject({ trigger: 'axis' });
  });

  it('one grid on a time axis without volume; two linked panes with it', () => {
    const one = layoutOption(false, false);
    expect(one.grid).toHaveLength(1);
    expect(one.xAxis).toEqual([{ type: 'time', gridIndex: 0 }]);
    const two = layoutOption(true, false);
    expect(two.grid).toHaveLength(2);
    expect(two.yAxis).toHaveLength(2);
    expect(two.dataZoom).toEqual([
      expect.objectContaining({ xAxisIndex: [0, 1] }),
      expect.objectContaining({ xAxisIndex: [0, 1] }),
    ]);
  });

  it('a legend only for several series, with room made for it', () => {
    expect(layoutOption(false, false).legend).toEqual({ show: false });
    const withLegend = layoutOption(false, true);
    expect(withLegend.legend).toEqual(expect.objectContaining({ top: 0 }));
    expect(withLegend.grid).toEqual([expect.objectContaining({ top: 34 })]);
  });
});

describe('seriesOption', () => {
  const bars = new Map([
    [
      '',
      [
        point(1000, { open: 10, high: 12, low: 9, close: 11, volume: 5 }),
        point(2000, { open: 11, high: 11, low: 8, close: 9, volume: 7 }),
        point(3000, { open: 9, high: 10, close: 10 }), // no low: a partial bar is not drawn
      ],
    ],
  ]);

  it("items are ECharts' [x, open, close, low, high], partial bars skipped", () => {
    const [candles] = seriesOption(bars, false, COLORS) as Series[];
    expect(candles?.type).toBe('candlestick');
    expect(candles?.data).toEqual([
      [1000, 10, 11, 9, 12],
      [2000, 11, 9, 8, 11],
    ]);
  });

  it('the bar colours come from the caller, both directions', () => {
    const [candles] = seriesOption(bars, false, COLORS) as Series[];
    expect(candles?.itemStyle).toEqual({
      color: '#0f0',
      color0: '#f00',
      borderColor: '#0f0',
      borderColor0: '#f00',
    });
  });

  it('a volume bar carries its candle direction and takes its colour', () => {
    const [, volume] = seriesOption(bars, true, COLORS) as Series[];
    expect(volume?.id).toBe(VOLUME_SERIES_ID);
    expect(volume?.data).toEqual([
      [1000, 5, 1],
      [2000, 7, 0],
    ]);
    const color = volume?.itemStyle['color'] as (p: { value?: unknown }) => string;
    expect(color({ value: [1000, 5, 1] })).toBe('#0f0');
    expect(color({ value: [2000, 7, 0] })).toBe('#f00');
  });

  it('no volume series when the pane is off', () => {
    expect(seriesOption(bars, false, COLORS)).toHaveLength(1);
  });

  it('one candlestick series per feed series, named by its label', () => {
    const fanned = new Map([
      ['AAPL', [point(1, { open: 1, high: 1, low: 1, close: 1 })]],
      ['MSFT', [point(1, { open: 2, high: 2, low: 2, close: 2 })]],
    ]);
    const out = seriesOption(fanned, false, COLORS) as (Series & { name: string })[];
    expect(out.map((s) => [s.id, s.name])).toEqual([
      ['AAPL', 'AAPL'],
      ['MSFT', 'MSFT'],
    ]);
  });
});
