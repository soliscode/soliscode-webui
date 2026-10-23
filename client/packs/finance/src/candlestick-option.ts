/**
 * The candlestick's ECharts option, built from what the shell's series feed holds (pure: no ECharts
 * runtime, so the shape is testable without a canvas).
 *
 * One candlestick series per feed series, and a paired VOLUME pane below when the view binds `volume`,
 * the `volumePane` option is on, and there is at most one series. Several series' volume bars would
 * overlap on the one pane, as their candles already do, so a fan-out draws candles only.
 */
import type { SeriesPoint } from '@soliscode/panel-sdk';
import type { EChartsOption } from 'echarts';

export interface CandleColors {
  readonly up: string;
  readonly down: string;
}

/** The volume bar's series id: a NUL prefix, so no series label (a data value) can equal it. */
export const VOLUME_SERIES_ID = '\u0000volume';

/** Whether the chart draws a volume pane for this many series. */
export function wantsVolumePane(
  volumeBound: boolean,
  volumePane: boolean,
  seriesCount: number
): boolean {
  return volumeBound && volumePane && seriesCount <= 1;
}

/**
 * The layout: grids, axes, zoom and tooltip, with no data. Rebuilt only when the pane count or the
 * legend changes, so a data update never resets the user's zoom.
 */
export function layoutOption(volume: boolean, legend: boolean): EChartsOption {
  const top = legend ? 34 : 12;
  return {
    animation: false,
    tooltip: { trigger: 'axis', axisPointer: { type: 'cross' } },
    axisPointer: { link: [{ xAxisIndex: 'all' }] },
    legend: legend ? { type: 'scroll', top: 0, left: 8, padding: [5, 8, 5, 5] } : { show: false },
    grid: volume
      ? [
          { left: 50, right: 16, top, height: '54%' },
          { left: 50, right: 16, top: '72%', bottom: 52 },
        ]
      : [{ left: 50, right: 16, top, bottom: 52 }],
    dataZoom: [
      { type: 'inside', xAxisIndex: volume ? [0, 1] : [0] },
      { type: 'slider', xAxisIndex: volume ? [0, 1] : [0], bottom: 8, height: 16 },
    ],
    xAxis: volume
      ? [
          { type: 'time', gridIndex: 0, axisLabel: { show: false }, axisTick: { show: false } },
          { type: 'time', gridIndex: 1 },
        ]
      : [{ type: 'time', gridIndex: 0 }],
    yAxis: volume
      ? [
          { type: 'value', scale: true, gridIndex: 0 },
          { type: 'value', gridIndex: 1, splitNumber: 2 },
        ]
      : [{ type: 'value', scale: true, gridIndex: 0 }],
    series: [],
  };
}

type CandleItem = [number, number, number, number, number];
type VolumeItem = [number, number, number];

/**
 * The series for one paint. A bar missing any of open/high/low/close is skipped rather than drawn from
 * a partial row. Item order is ECharts' `[x, open, close, low, high]`; a volume item carries the bar's
 * direction (`1` rising or flat, `0` falling) so its colour matches its candle.
 */
export function seriesOption(
  series: ReadonlyMap<string, readonly SeriesPoint[]>,
  volume: boolean,
  colors: CandleColors
): NonNullable<EChartsOption['series']> {
  const out: Record<string, unknown>[] = [];
  for (const [label, points] of series) {
    const candles: CandleItem[] = [];
    const volumes: VolumeItem[] = [];
    for (const p of points) {
      const open = p.get('open');
      const high = p.get('high');
      const low = p.get('low');
      const close = p.get('close');
      if (open === undefined || high === undefined || low === undefined || close === undefined) {
        continue;
      }
      candles.push([p.x, open, close, low, high]);
      const v = p.get('volume');
      if (volume && v !== undefined) {
        volumes.push([p.x, v, close >= open ? 1 : 0]);
      }
    }
    out.push({
      id: label,
      name: label === '' ? 'Price' : label,
      type: 'candlestick',
      animation: false,
      itemStyle: {
        color: colors.up,
        color0: colors.down,
        borderColor: colors.up,
        borderColor0: colors.down,
      },
      data: candles,
    });
    if (volume) {
      out.push({
        id: VOLUME_SERIES_ID,
        name: 'Volume',
        type: 'bar',
        xAxisIndex: 1,
        yAxisIndex: 1,
        animation: false,
        itemStyle: {
          color: (params: { value?: unknown }): string =>
            Array.isArray(params.value) && params.value[2] === 0 ? colors.down : colors.up,
        },
        data: volumes,
      });
    }
  }
  return out;
}
