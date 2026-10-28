/**
 * The depth chart's ECharts option, built from the model (pure: no ECharts runtime, so the shape is
 * testable without a canvas). docs/design/features/packs/finance-depth-chart.md, "Rendering".
 */
import type { EChartsOption } from 'echarts';

import type { DepthModel } from './depth-model.js';
import type { SideColors } from './side-colors.js';

export const BID_SERIES_ID = 'bids';
export const ASK_SERIES_ID = 'asks';

/** The layout: grid, value axes and tooltip, with no data. Set once, and again after a theme change. */
export function layoutOption(): EChartsOption {
  return {
    animation: false,
    grid: { left: 56, right: 16, top: 16, bottom: 32 },
    tooltip: { trigger: 'axis', axisPointer: { type: 'line' } },
    // No label at the axis edges: they are computed (mid ± h, or a spread past the outermost level,
    // rounded outward) and can be long numbers; the nice ticks between them are labelled.
    xAxis: { type: 'value', scale: true, axisLabel: { showMinLabel: false, showMaxLabel: false } },
    yAxis: { type: 'value', min: 0 },
  };
}

/**
 * Whether a side is too narrow to see: one point (a level exactly on a percent edge), or points
 * spanning under 1% of the axis (a few pixels at most on a panel), which the levels margin can leave
 * when the spread is small beside the other side's range (final design review). Such a side is drawn
 * with markers, since a line or area that narrow is invisible.
 */
function narrow(
  points: Extract<DepthModel, { kind: 'plot' }>['bids'],
  model: { min: number; max: number }
): boolean {
  if (points.length === 0) {
    return false;
  }
  const first = points[0]?.[0] ?? 0;
  const last = points.at(-1)?.[0] ?? 0;
  return points.length === 1 || (last - first) / (model.max - model.min) < 0.01;
}

/** The data part of a paint: the two stepped areas, the x-axis bounds, and the mid line. */
export function dataOption(
  model: Extract<DepthModel, { kind: 'plot' }>,
  colors: SideColors,
  midLine: boolean
): EChartsOption {
  const side = (id: string, name: string, color: string, step: 'start' | 'end') => ({
    id,
    name,
    type: 'line' as const,
    step,
    color,
    lineStyle: { color, width: 1.5 },
    areaStyle: { color, opacity: 0.25 },
  });
  return {
    xAxis: { min: model.min, max: model.max },
    series: [
      {
        ...side(BID_SERIES_ID, 'Bids', colors.bid, 'start'),
        // A side of one point has no width to draw (a level exactly on a percent edge): mark it.
        showSymbol: narrow(model.bids, model),
        data: model.bids.map(([price, size]) => [price, size]),
        markLine: {
          silent: true,
          symbol: 'none',
          // ECharts rounds a mark line's value to `precision` decimals (default 2) before placing it:
          // a 100.015 mid was drawn on the best ask, and a mid under a cent was dropped as off-axis
          // (code review, !485). A negative precision skips the rounding (MarkLineView rounds only
          // when precision >= 0), so the line is placed at the mid itself, at any magnitude.
          precision: -1,
          label: { show: false },
          lineStyle: { type: 'dashed', width: 1 },
          data: midLine ? [{ xAxis: model.mid }] : [],
        },
      },
      {
        ...side(ASK_SERIES_ID, 'Asks', colors.ask, 'end'),
        showSymbol: narrow(model.asks, model),
        data: model.asks.map(([price, size]) => [price, size]),
      },
    ],
  };
}

/** The chart's accessible summary. */
export function depthLabel(symbol: string, model: Extract<DepthModel, { kind: 'plot' }>): string {
  return (
    `Depth chart for ${symbol}: best bid ${model.bestBid}, best ask ${model.bestAsk}, ` +
    `${String(model.bidLevels)} bid levels, ${String(model.askLevels)} ask levels`
  );
}
