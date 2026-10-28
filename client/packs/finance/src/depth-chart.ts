/**
 * `finance.depth-chart`: one instrument's cumulative bid and ask size against price, as two stepped
 * areas meeting at the spread (#296; docs/design/features/packs/finance-depth-chart.md).
 *
 * Built on the public contract only. Whether the rows are one instrument's whole book is the shared
 * draw rule (`bookState`), as in the order book; outside the **book** state a message shows instead of
 * the chart. The curves come from the pure model (`depthModel`) and option builder
 * (`depth-chart-option.ts`); ECharts comes from the shared modules, as the candlestick's does.
 */
import { LineChart } from 'echarts/charts';
import { GridComponent, MarkLineComponent, TooltipComponent } from 'echarts/components';
import * as echarts from 'echarts/core';
import { CanvasRenderer } from 'echarts/renderers';
import type { MountPanel, PanelContext, PanelInstance } from '@soliscode/panel-sdk';

import { EMPTY_TEXT, SELECT_TEXT, bookState } from './book-state.js';
import { dataOption, depthLabel, layoutOption } from './depth-chart-option.js';
import { depthModel, type DepthOptions } from './depth-model.js';
import { isCssColor, sideColors, type SideColors } from './side-colors.js';

echarts.use([LineChart, GridComponent, TooltipComponent, MarkLineComponent, CanvasRenderer]);

export const BID_COLOR = 'finance.depthChart.bidColor';
export const ASK_COLOR = 'finance.depthChart.askColor';
const UNPLOTTABLE_TEXT = 'This book cannot be charted';

type State = 'book' | 'select' | 'empty' | 'unplottable';

let probe: CanvasRenderingContext2D | null | undefined;

/**
 * Whether a canvas can paint this colour. The chart draws on a canvas, which cannot resolve what CSS
 * can (a custom-property reference such as `var(--x)`), so `CSS.supports` is not enough here: the value is assigned to a
 * 2D context's `fillStyle` from two different starting colours, and is a colour only if both
 * assignments land on the same value (an unparseable one leaves each start in place). Without a
 * canvas context (jsdom), it falls back to the CSS check.
 */
function isCanvasColor(value: string): boolean {
  // Looked up once, a missing context included (`??=` would look it up again on every null).
  if (probe === undefined) {
    probe = document.createElement('canvas').getContext('2d') ?? null;
  }
  if (probe === null) {
    return isCssColor(value);
  }
  probe.fillStyle = '#000000';
  probe.fillStyle = value;
  const fromBlack = probe.fillStyle;
  probe.fillStyle = '#ffffff';
  probe.fillStyle = value;
  return probe.fillStyle === fromBlack;
}

/** The colours: a colour setting the canvas can paint, else the theme's chart up/down tokens. */
export function depthColors(ctx: Pick<DepthContext, 'settings' | 'theme'>): SideColors {
  return sideColors(ctx, BID_COLOR, ASK_COLOR, isCanvasColor);
}

export interface ChartOptions extends DepthOptions {
  readonly midLine: boolean;
}

/** The options, each read through a guard: a config value is not trusted to fit its declaration. */
export function depthOptions(options: Readonly<Record<string, unknown>>): ChartOptions {
  const levels = options['levels'];
  const percent = options['percent'];
  const midLine = options['midLine'];
  return {
    range: options['range'] === 'percent' ? 'percent' : 'levels',
    levels:
      typeof levels === 'number' && Number.isInteger(levels)
        ? Math.min(Math.max(levels, 1), 50)
        : 20,
    percent:
      typeof percent === 'number' && Number.isFinite(percent)
        ? Math.min(Math.max(percent, 0.01), 100)
        : 2,
    midLine: typeof midLine === 'boolean' ? midLine : true,
  };
}

const ROOT_STYLE = 'position:relative;width:100%;height:100%;overflow:hidden';
const MESSAGE_STYLE =
  'position:absolute;inset:0;display:flex;align-items:center;justify-content:center;' +
  'padding:8px;text-align:center;color:var(--sc-color-text-muted, inherit)';
const CHART_STYLE = 'width:100%;height:100%';

/**
 * The mount. The renderer is the caller's: `svg` in tests, which register ECharts' SVG renderer
 * themselves (jsdom has no canvas), so the shipped module carries the canvas renderer only.
 */
export function depthChartMount(renderer: 'canvas' | 'svg' = 'canvas'): MountPanel {
  return (element, ctx) => mount(element, narrowContext(ctx), renderer);
}

/**
 * The part of the panel context a depth chart uses. It has no `selection`, and of the settings only
 * `get` and `watch` (no `set` or `reset`, which persist): the chart selects nothing and sends nothing.
 */
export type DepthContext = Pick<
  PanelContext,
  'data' | 'options' | 'theme' | 'visibility' | 'reportProblem'
> & { readonly settings: Pick<PanelContext['settings'], 'get' | 'watch'> };

/**
 * Read-only by construction (design round 6): the mount receives a NEW object holding only these
 * members, never the shell's context, so no code after this point has a reference through which
 * `ctx.selection` could be reached (a computed key, `Object.values`, a cast, an alias). This function
 * and the arrow above are the only places the full context is in scope; a test pins this object's
 * exact keys and that building it never reads `selection`.
 */
export function narrowContext(ctx: PanelContext): DepthContext {
  return {
    data: ctx.data,
    options: ctx.options,
    settings: {
      get: ctx.settings.get.bind(ctx.settings),
      watch: ctx.settings.watch.bind(ctx.settings),
    },
    theme: ctx.theme,
    visibility: ctx.visibility,
    reportProblem: ctx.reportProblem.bind(ctx),
  };
}

function mount(element: HTMLElement, ctx: DepthContext, renderer: 'canvas' | 'svg'): PanelInstance {
  const data = ctx.data;
  if (data.mode !== 'rows') {
    // The declaration says rows; a shell that hands a series is a contract defect, shown, not thrown.
    ctx.reportProblem({ title: 'A depth chart needs a rows feed.' });
    return { dispose: () => undefined };
  }
  const root = document.createElement('div');
  root.className = 'sc-fin-dc';
  root.setAttribute('style', ROOT_STYLE);
  const message = document.createElement('div');
  message.className = 'sc-fin-dc__message';
  message.setAttribute('style', MESSAGE_STYLE);
  const host = document.createElement('div');
  host.className = 'sc-fin-dc__chart';
  host.setAttribute('style', CHART_STYLE);
  host.setAttribute('role', 'img');
  root.append(message, host);
  element.replaceChildren(root);

  const chart = echarts.init(host, ctx.theme.echarts(), { renderer });
  chart.setOption(layoutOption(), { notMerge: true });
  const options = depthOptions(ctx.options);
  let state: State | undefined;
  let frame: number | undefined;
  let stale = true;
  let visible = ctx.visibility.visible;
  let disposed = false;
  /** A paint threw and was reported: the shell now shows the problem, so stop drawing behind it. */
  let failed = false;

  /**
   * Show the message or the chart. The chart host is hidden with `visibility`, which keeps its size, so
   * ECharts never measures it at zero (and a hidden host leaves the accessibility tree).
   */
  const show = (next: State, text: string): void => {
    if (message.textContent !== text) {
      message.textContent = text;
    }
    if (next === state) {
      return;
    }
    state = next;
    root.dataset['state'] = next;
    // `display`, not the `hidden` attribute: the inline `display:flex` overrides `hidden`, so the empty
    // message stayed displayed over the chart (found by the browser spec). It did not take the pointer:
    // ECharts' own container is positioned and later in the DOM, so it paints above the message.
    message.style.display = next === 'book' ? 'none' : 'flex';
    host.style.visibility = next === 'book' ? 'visible' : 'hidden';
  };

  const paint = (): void => {
    frame = undefined;
    if (disposed || failed || !visible) {
      return; // painted on re-show; a hidden panel spends nothing
    }
    stale = false;
    try {
      const rows = data.rows();
      const book = bookState(rows, data.total());
      if (book.kind !== 'book') {
        show(book.kind, book.kind === 'empty' ? EMPTY_TEXT : SELECT_TEXT);
      } else {
        const model = depthModel(rows, options);
        if (model.kind === 'unplottable') {
          show('unplottable', UNPLOTTABLE_TEXT);
        } else {
          show('book', '');
          chart.setOption(dataOption(model, depthColors(ctx), options.midLine), {
            replaceMerge: ['series'],
          });
          const label = depthLabel(book.symbol, model);
          if (host.getAttribute('aria-label') !== label) {
            host.setAttribute('aria-label', label);
          }
        }
      }
      // A paint counter, read by the dev-harness browser spec to tell a live feed from a mount.
      element.dataset['scPaints'] = String(Number(element.dataset['scPaints'] ?? '0') + 1);
    } catch (error) {
      // A paint runs from a frame callback, outside every boundary the shell has: report it, and stop.
      failed = true;
      ctx.reportProblem({
        title: 'The depth chart could not draw its data.',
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
    ctx.settings.watch(BID_COLOR, schedule),
    ctx.settings.watch(ASK_COLOR, schedule),
    ctx.theme.onChange(() => {
      // setTheme rebuilds the model from the last notMerge option (the bare layout): the series go with
      // it. Re-apply the layout and redraw at once rather than show a blank frame. A hidden panel draws
      // nothing here (paint returns while hidden, leaving the chart stale), and repaints when shown.
      chart.setTheme(ctx.theme.echarts());
      chart.setOption(layoutOption(), { notMerge: true });
      if (frame !== undefined) {
        cancelAnimationFrame(frame);
        frame = undefined;
      }
      stale = true;
      paint();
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
      root.remove();
    },
  };
}
