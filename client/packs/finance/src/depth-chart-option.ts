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
    xAxis: { type: 'value', scale: true },
    yAxis: { type: 'value', min: 0 },
  };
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
        showSymbol: model.bids.length === 1,
        data: model.bids.map(([price, size]) => [price, size]),
        markLine: {
          silent: true,
          symbol: 'none',
          label: { show: false },
          lineStyle: { type: 'dashed', width: 1 },
          data: midLine ? [{ xAxis: model.mid }] : [],
        },
      },
      {
        ...side(ASK_SERIES_ID, 'Asks', colors.ask, 'end'),
        showSymbol: model.asks.length === 1,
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
