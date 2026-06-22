import { LineChart } from 'echarts/charts';
import { GridComponent } from 'echarts/components';
import * as echarts from 'echarts/core';
import { SVGRenderer } from 'echarts/renderers';
import { describe, expect, it } from 'vitest';

import type { ChartSeries } from './chart-config.js';
import { buildSeries, type ChartSeriesOption } from './chart-options.js';

// A characterization test for the ECharts mechanism SolisChart's `syncLiveSeries` relies on (issue #22
// eviction): `replaceMerge: ['series']` drops series ids absent from the supplied list, and a following
// `{id,data}` flush re-supplies the survivors. ECharts can't paint under jsdom's canvas, but the SVG
// renderer mounts there and the series-component model is renderer-agnostic, so this runs deterministically.
echarts.use([LineChart, GridComponent, SVGRenderer]);

function svgChart(): echarts.ECharts {
  const el = document.createElement('div');
  Object.defineProperty(el, 'clientWidth', { value: 400 });
  Object.defineProperty(el, 'clientHeight', { value: 300 });
  document.body.appendChild(el);
  return echarts.init(el, null, { renderer: 'svg' });
}

const template: ChartSeries = { id: 'px', column: 'price' };
function skeletons(ids: string[]): ChartSeriesOption[] {
  return ids
    .map((id) => buildSeries('line', template, { id, name: id }))
    .filter((s): s is ChartSeriesOption => s !== null);
}
function seriesOf(chart: echarts.ECharts): { id?: string; data?: unknown[] }[] {
  return (chart.getOption() as unknown as { series: { id?: string; data?: unknown[] }[] }).series;
}

describe('dynamic series removal (replaceMerge + re-supply)', () => {
  it('removes an evicted series and re-supplies the survivors data', () => {
    const chart = svgChart();
    chart.setOption({
      xAxis: { type: 'time' },
      yAxis: { type: 'value' },
      series: skeletons(['AAA', 'BBB']),
    });
    chart.setOption(
      {
        series: [
          { id: 'AAA', data: [[1, 10]] },
          { id: 'BBB', data: [[1, 20]] },
        ],
      },
      { lazyUpdate: true }
    );
    expect(seriesOf(chart).map((s) => String(s.id))).toEqual(['AAA', 'BBB']);

    // Evict BBB: replaceMerge to the live set [AAA] drops BBB, then re-supply AAA (syncLiveSeries).
    chart.setOption({ series: skeletons(['AAA']) }, { replaceMerge: ['series'] });
    chart.setOption(
      {
        series: [
          {
            id: 'AAA',
            data: [
              [1, 10],
              [2, 11],
            ],
          },
        ],
      },
      { lazyUpdate: true }
    );

    const remaining = seriesOf(chart);
    expect(remaining.map((s) => String(s.id))).toEqual(['AAA']); // BBB removed
    expect(remaining[0]?.data).toEqual([
      [1, 10],
      [2, 11],
    ]); // survivor re-supplied
    chart.dispose();
  });
});
