/**
 * `finance.candlestick`: OHLC bars over time, with an optional volume pane (ADR-0045 D9).
 *
 * Built on the public contract only: the shell owns the subscription and hands this view its bars by
 * SLOT (`time`, `open`, `high`, `low`, `close`, optional `volume` and `series`), already upserted by bar
 * time. The `time` slot is plotted on a time axis: a timestamp column arrives in epoch milliseconds (the
 * shell converts), and an int64 column is read as epoch milliseconds.
 *
 * Colours: the `finance.candlestick.upColor` / `downColor` settings when set, else the theme's chart
 * up/down tokens. Everything else (text, axes, font) comes from the shell's own chart theme, so the
 * panel matches the core charts.
 */
import { BarChart, CandlestickChart } from 'echarts/charts';
import {
  AxisPointerComponent,
  DataZoomComponent,
  GridComponent,
  LegendComponent,
  TooltipComponent,
} from 'echarts/components';
import * as echarts from 'echarts/core';
import { CanvasRenderer } from 'echarts/renderers';
import type { MountPanel, PanelContext, PanelInstance } from '@soliscode/panel-sdk';

import {
  layoutOption,
  seriesOption,
  wantsVolumePane,
  type CandleColors,
} from './candlestick-option.js';

echarts.use([
  CandlestickChart,
  BarChart,
  GridComponent,
  TooltipComponent,
  DataZoomComponent,
  AxisPointerComponent,
  LegendComponent,
  CanvasRenderer,
]);

export const UP_COLOR = 'finance.candlestick.upColor';
export const DOWN_COLOR = 'finance.candlestick.downColor';
const FALLBACK_UP = '#1ea672';
const FALLBACK_DOWN = '#dc2626';

/** The bar colours: a setting when set, else the theme's chart up/down tokens. */
export function candleColors(ctx: PanelContext): CandleColors {
  const pick = (setting: string, tokens: readonly string[], fallback: string): string => {
    const set = ctx.settings.get<unknown>(setting);
    if (typeof set === 'string' && set !== '') {
      return set;
    }
    for (const name of tokens) {
      const value = ctx.theme.token(name);
      if (value !== undefined && value !== '') {
        return value;
      }
    }
    return fallback;
  };
  return {
    up: pick(UP_COLOR, ['--sc-chart-up', '--sc-up'], FALLBACK_UP),
    down: pick(DOWN_COLOR, ['--sc-chart-down', '--sc-down'], FALLBACK_DOWN),
  };
}

/**
 * The mount. The renderer is the caller's: `svg` in tests, which register ECharts' SVG renderer
 * themselves (jsdom has no canvas), so the shipped module carries the canvas renderer only.
 */
export function candlestickMount(renderer: 'canvas' | 'svg' = 'canvas'): MountPanel {
  return (element, ctx) => mount(element, ctx, renderer);
}

function mount(element: HTMLElement, ctx: PanelContext, renderer: 'canvas' | 'svg'): PanelInstance {
  const data = ctx.data;
  if (data.mode !== 'series') {
    // The declaration says series; a shell that hands rows is a contract defect, shown, not thrown.
    ctx.reportProblem({ title: 'A candlestick needs a series feed.' });
    return { dispose: () => undefined };
  }
  const chart = echarts.init(element, ctx.theme.echarts(), { renderer });
  const volumeBound = ctx.bound('volume');
  const volumePane = ctx.options['volumePane'] !== false;
  /** The layout last applied, so a data paint never resets the zoom. */
  let layout: string | undefined;
  let frame: number | undefined;
  let stale = true;
  let visible = ctx.visibility.visible;
  let disposed = false;

  const paint = (): void => {
    frame = undefined;
    if (disposed || !visible) {
      return; // painted on re-show; a hidden panel spends nothing (as the core charts)
    }
    stale = false;
    try {
      const series = data.series();
      const volume = wantsVolumePane(volumeBound, volumePane, series.size);
      const legend = series.size > 1;
      const key = `${String(volume)}:${String(legend)}`;
      if (key !== layout) {
        chart.setOption(layoutOption(volume, legend), { notMerge: true });
        layout = key;
      }
      chart.setOption(
        { series: seriesOption(series, volume, candleColors(ctx)) },
        { replaceMerge: ['series'] }
      );
      element.dataset['scPaints'] = String(Number(element.dataset['scPaints'] ?? '0') + 1);
    } catch (error) {
      // A paint runs from a frame callback, outside every boundary the shell has: report it.
      ctx.reportProblem({
        title: 'The candlestick could not draw its data.',
        detail: error instanceof Error ? error.message : String(error),
      });
    }
  };
  const schedule = (): void => {
    stale = true;
    if (frame === undefined && !disposed) {
      frame = requestAnimationFrame(paint);
    }
  };

  const offs = [
    data.onChange(schedule),
    ctx.settings.watch(UP_COLOR, schedule),
    ctx.settings.watch(DOWN_COLOR, schedule),
    ctx.theme.onChange(() => {
      chart.setTheme(ctx.theme.echarts());
      schedule();
    }),
    ctx.visibility.onChange((now) => {
      visible = now;
      if (now) {
        chart.resize(); // the panel may have resized while hidden
        if (stale) {
          schedule();
        }
      }
    }),
  ];
  const observer =
    typeof ResizeObserver === 'undefined'
      ? undefined
      : new ResizeObserver(() => {
          if (!disposed) {
            chart.resize();
          }
        });
  observer?.observe(element);
  schedule();

  return {
    dispose: () => {
      disposed = true;
      if (frame !== undefined) {
        cancelAnimationFrame(frame);
      }
      for (const off of offs) {
        off();
      }
      observer?.disconnect();
      chart.dispose();
    },
  };
}
