/**
 * The probe: an operator panel pack for the dev-harness browser spec (ADR-0045 D10, #275).
 *
 * Each part is there to prove one claim about packs loaded from /packs:
 *   - `probe.widget` renders React UI through `ctx.render`, with an antd Button and a node reporting
 *     antd's `useToken().token.fontFamily`. The shell sets antd's font to its own UI font (#225), which
 *     antd's default cannot produce, so the value proves the pack reads the SHELL's antd context: a
 *     pack with its own antd would report antd's default, and one with its own React would throw an
 *     invalid-hook error instead of rendering.
 *   - It also draws an ECharts canvas on `element` with the shared ECharts.
 *   - `probe.boom` throws while rendering: the shell's per-portal boundary must contain it.
 */
import { Button, theme } from 'antd';
import { BarChart } from 'echarts/charts';
import { GridComponent } from 'echarts/components';
import * as echarts from 'echarts/core';
import { CanvasRenderer } from 'echarts/renderers';
import { definePack, type MountPanel, type PanelContext } from '@soliscode/panel-sdk';
import { useEffect, useState, type ReactElement } from 'react';

echarts.use([BarChart, GridComponent, CanvasRenderer]);

function Widget({ ctx }: { ctx: PanelContext }): ReactElement {
  const { token } = theme.useToken();
  const data = ctx.data;
  const [rows, setRows] = useState(() => (data.mode === 'rows' ? data.rows().length : 0));
  useEffect(() => {
    if (data.mode !== 'rows') {
      return undefined;
    }
    return data.onChange(() => {
      setRows(data.rows().length);
    });
  }, [data]);
  return (
    <div data-testid="probe-widget">
      <Button type="primary" data-testid="probe-button">
        Probe button
      </Button>
      <div data-testid="probe-font">{token.fontFamily}</div>
      <div data-testid="probe-rows">{rows}</div>
    </div>
  );
}

const widget: MountPanel = (element, ctx) => {
  const chartHost = document.createElement('div');
  chartHost.style.height = '120px';
  chartHost.dataset['testid'] = 'probe-chart';
  element.appendChild(chartHost);
  const chart = echarts.init(chartHost, ctx.theme.echarts(), { renderer: 'canvas' });
  chart.setOption({
    animation: false,
    xAxis: { type: 'category', data: ['a', 'b'] },
    yAxis: { type: 'value' },
    series: [{ type: 'bar', data: [1, 2] }],
  });
  ctx.render(<Widget ctx={ctx} />);
  return {
    dispose: () => {
      ctx.render(null);
      chart.dispose();
    },
  };
};

function Boom(): ReactElement {
  throw new Error('probe.boom throws while rendering');
}

const boom: MountPanel = (_element, ctx) => {
  ctx.render(<Boom />);
  return {
    dispose: () => {
      ctx.render(null);
    },
  };
};

export default definePack({ id: 'probe', version: '1.0.0', contract: 1, views: { widget, boom } });
