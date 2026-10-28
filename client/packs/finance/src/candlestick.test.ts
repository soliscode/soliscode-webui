import type { PanelContext, PanelProblem, SeriesPoint } from '@soliscode/panel-sdk';
import type { SettingsAccessor } from '@soliscode/settings';
import * as echarts from 'echarts/core';
import { SVGRenderer } from 'echarts/renderers';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { installCanvasColourFake } from './canvas-colour-fake.js';
import { VOLUME_SERIES_ID } from './candlestick-option.js';
import { DOWN_COLOR, UP_COLOR, candleColors, candlestickMount } from './candlestick.js';

echarts.use([SVGRenderer]);
installCanvasColourFake();

/** A manual frame queue: a paint happens only when the test runs the frames. */
let frames: (() => void)[] = [];
const runFrames = (): void => {
  const due = frames;
  frames = [];
  for (const f of due) {
    f();
  }
};

beforeEach(() => {
  frames = [];
  vi.stubGlobal('requestAnimationFrame', (cb: () => void) => frames.push(cb));
  vi.stubGlobal('cancelAnimationFrame', (id: number) => {
    frames[id - 1] = () => undefined;
  });
});
afterEach(() => {
  vi.unstubAllGlobals();
});

const point = (x: number, values: Record<string, number>): SeriesPoint => ({
  x,
  get: (slot) => values[slot],
});

interface Harness {
  ctx: PanelContext;
  element: HTMLElement;
  series: Map<string, SeriesPoint[]>;
  problems: PanelProblem[];
  settings: Map<string, unknown>;
  tokens: Map<string, string>;
  change(): void;
  settingChanged(id: string): void;
  themeChanged(): void;
  setVisible(v: boolean): void;
  listeners(): number;
}

function harness(opts: {
  bound?: readonly string[];
  options?: Record<string, string | number | boolean>;
  visible?: boolean;
  mode?: 'series' | 'rows';
}): Harness {
  const element = document.createElement('div');
  Object.defineProperty(element, 'clientWidth', { value: 400 });
  Object.defineProperty(element, 'clientHeight', { value: 300 });
  document.body.appendChild(element);
  const series = new Map<string, SeriesPoint[]>();
  const problems: PanelProblem[] = [];
  const settings = new Map<string, unknown>();
  const tokens = new Map<string, string>([
    ['--sc-chart-up', '#00aa00'],
    ['--sc-chart-down', '#aa0000'],
  ]);
  const dataCbs = new Set<() => void>();
  const watchCbs = new Map<string, Set<() => void>>();
  const themeCbs = new Set<() => void>();
  const visCbs = new Set<(v: boolean) => void>();
  const add = <T>(set: Set<T>, cb: T): (() => void) => {
    set.add(cb);
    return () => {
      set.delete(cb);
    };
  };
  const bound = new Set(opts.bound ?? ['time', 'open', 'high', 'low', 'close']);
  const accessor = {
    get: (id: string) => settings.get(id),
    watch: (id: string, cb: () => void) => {
      const set = watchCbs.get(id) ?? new Set();
      watchCbs.set(id, set);
      return add(set, cb);
    },
  } as unknown as SettingsAccessor;
  const visibility = {
    visible: opts.visible ?? true,
    onChange: (cb: (v: boolean) => void) => add(visCbs, cb),
  };
  const ctx: PanelContext = {
    data:
      opts.mode === 'rows'
        ? { mode: 'rows', rows: () => [], total: () => 0, onChange: (cb) => add(dataCbs, cb) }
        : { mode: 'series', series: () => series, onChange: (cb) => add(dataCbs, cb) },
    bound: (slot) => bound.has(slot),
    options: { historyDepth: 500, volumePane: true, ...opts.options },
    settings: accessor,
    theme: {
      token: (name) => tokens.get(name),
      echarts: () => ({ backgroundColor: 'transparent' }),
      onChange: (cb) => add(themeCbs, cb),
    },
    visibility,
    regionLabel: { get: () => undefined, onChange: () => () => undefined },
    selection: { report: () => undefined },
    render: () => undefined,
    reportProblem: (p) => problems.push(p),
  };
  return {
    ctx,
    element,
    series,
    problems,
    settings,
    tokens,
    change: () => {
      for (const cb of dataCbs) cb();
    },
    settingChanged: (id) => {
      for (const cb of watchCbs.get(id) ?? []) cb();
    },
    themeChanged: () => {
      for (const cb of themeCbs) cb();
    },
    setVisible: (v) => {
      visibility.visible = v;
      for (const cb of visCbs) cb(v);
    },
    listeners: () =>
      dataCbs.size +
      themeCbs.size +
      visCbs.size +
      [...watchCbs.values()].reduce((n, s) => n + s.size, 0),
  };
}

type Opt = { series?: { id: string; type: string; data: unknown[]; itemStyle?: object }[] };
/** The chart's option, or `{}` before its first setOption. */
const optionOf = (element: HTMLElement): Opt =>
  (echarts.getInstanceByDom(element)?.getOption() as Opt | undefined) ?? {};

const BAR = { open: 10, high: 12, low: 9, close: 11, volume: 5 };

describe('finance.candlestick mount', () => {
  it('draws the bars the feed holds, after a frame', () => {
    const h = harness({});
    const view = candlestickMount('svg')(h.element, h.ctx);
    h.series.set('', [point(1000, BAR)]);
    h.change();
    expect(optionOf(h.element).series ?? []).toEqual([]); // nothing until the frame runs
    runFrames();
    const series = optionOf(h.element).series ?? [];
    expect(series.map((s) => s.type)).toEqual(['candlestick']);
    expect(series[0]?.data).toEqual([[1000, 10, 11, 9, 12]]);
    view.dispose();
  });

  it('adds the volume pane only when volume is bound and the option is on', () => {
    const withVolume = harness({ bound: ['time', 'open', 'high', 'low', 'close', 'volume'] });
    candlestickMount('svg')(withVolume.element, withVolume.ctx);
    withVolume.series.set('', [point(1000, BAR)]);
    runFrames();
    expect(optionOf(withVolume.element).series?.map((s) => s.id)).toEqual(['', VOLUME_SERIES_ID]);

    const optedOut = harness({
      bound: ['time', 'open', 'high', 'low', 'close', 'volume'],
      options: { volumePane: false },
    });
    candlestickMount('svg')(optedOut.element, optedOut.ctx);
    optedOut.series.set('', [point(1000, BAR)]);
    runFrames();
    expect(optionOf(optedOut.element).series?.map((s) => s.id)).toEqual(['']);
  });

  it('colours: a setting wins over the theme token, and a setting change repaints', () => {
    const h = harness({});
    expect(candleColors(h.ctx)).toEqual({ up: '#00aa00', down: '#aa0000' });
    candlestickMount('svg')(h.element, h.ctx);
    h.series.set('', [point(1000, BAR)]);
    runFrames();
    h.settings.set(UP_COLOR, '#123456');
    h.settings.set(DOWN_COLOR, '#654321');
    h.settingChanged(UP_COLOR);
    runFrames();
    expect(optionOf(h.element).series?.[0]?.itemStyle).toEqual(
      expect.objectContaining({ color: '#123456', color0: '#654321' })
    );
  });

  // #309: ECharts writes series colours into its HTML tooltip markers' style attribute; an unchecked
  // colour string injected CSS declarations into the page. A setting or a token, up or down.
  const HOSTILE = 'red;position:fixed;inset:0;z-index:2147483647';
  const injected = (h: Harness): string[] => {
    const chart = echarts.getInstanceByDom(h.element);
    const found: string[] = [];
    for (const dataIndex of [0, 1]) {
      chart?.dispatchAction({ type: 'showTip', seriesIndex: 0, dataIndex });
      runFrames();
      for (const n of h.element.querySelectorAll('[style]')) {
        const style = n.getAttribute('style') ?? '';
        if (style.includes('position:fixed')) {
          found.push(style);
        }
      }
    }
    return found;
  };
  const RISE_AND_FALL = (): [string, SeriesPoint[]] => [
    '',
    [point(1000, BAR), point(2000, { ...BAR, close: 9 })],
  ];

  it('a hostile colour SETTING cannot inject CSS through the tooltip marker (#309)', () => {
    const h = harness({});
    h.settings.set(UP_COLOR, HOSTILE);
    h.settings.set(DOWN_COLOR, HOSTILE);
    candlestickMount('svg')(h.element, h.ctx);
    h.series.set(...RISE_AND_FALL());
    h.change();
    runFrames();
    expect(injected(h)).toEqual([]);
    // It is skipped, down to the theme's token: the bars still draw in the theme colours.
    expect(candleColors(h.ctx)).toEqual({ up: '#00aa00', down: '#aa0000' });
  });

  it('a hostile theme TOKEN cannot inject CSS either: it falls to the next token, then the fallback', () => {
    const h = harness({});
    h.tokens.set('--sc-chart-up', HOSTILE);
    h.tokens.set('--sc-chart-down', HOSTILE);
    candlestickMount('svg')(h.element, h.ctx);
    h.series.set(...RISE_AND_FALL());
    h.change();
    runFrames();
    expect(injected(h)).toEqual([]);
    expect(candleColors(h.ctx)).toEqual({ up: '#1ea672', down: '#dc2626' });
    h.tokens.set('--sc-up', '#111111');
    expect(candleColors(h.ctx).up).toBe('#111111');
  });

  it('the value handed to ECharts is the canvas serialisation, never the input (#309 review)', () => {
    // A browser's colour parser accepts comments, so this parses as ONE colour (rgb(1,2,3)) while
    // carrying markup and declarations; only its serialisation, #010203, may reach ECharts' HTML.
    const h = harness({});
    h.settings.set(UP_COLOR, 'rgb(1,2,3/*"><style>body{display:none}</style>;position:fixed*/)');
    h.settings.set(DOWN_COLOR, '#ABCDEF');
    expect(candleColors(h.ctx)).toEqual({ up: '#010203', down: '#abcdef' });
    candlestickMount('svg')(h.element, h.ctx);
    h.series.set(...RISE_AND_FALL());
    h.change();
    runFrames();
    expect(injected(h)).toEqual([]);
    // No element the payload could have injected, and no injected declaration anywhere.
    expect(h.element.querySelectorAll('style, img')).toHaveLength(0);
    const styles = [...h.element.querySelectorAll('[style]')].map(
      (n) => n.getAttribute('style') ?? ''
    );
    expect(styles.filter((st) => st.includes('display:none') && st.includes('body'))).toEqual([]);
  });

  it('with no 2D context, nothing is paintable: the raw input never passes through (#309)', async () => {
    // canvasColor's one branch without a canvas: it must refuse, not fall back to a check that returns
    // the input unchanged (which would reopen raw passthrough).
    vi.resetModules();
    Object.defineProperty(HTMLCanvasElement.prototype, 'getContext', {
      configurable: true,
      value: () => null,
    });
    try {
      const fresh = await import('./side-colors.js');
      expect(fresh.canvasColor('#123456')).toBeUndefined();
      expect(fresh.canvasColor('rgb(1,2,3/*;position:fixed*/)')).toBeUndefined();
    } finally {
      installCanvasColourFake();
      vi.resetModules();
    }
  });

  it('valid colours still reach the bars and the tooltip marker, black and white included', () => {
    const h = harness({});
    h.settings.set(UP_COLOR, '#000000');
    h.settings.set(DOWN_COLOR, '#ffffff');
    expect(candleColors(h.ctx)).toEqual({ up: '#000000', down: '#ffffff' });
    candlestickMount('svg')(h.element, h.ctx);
    h.series.set(...RISE_AND_FALL());
    h.change();
    runFrames();
    expect(optionOf(h.element).series?.[0]?.itemStyle).toEqual(
      expect.objectContaining({ color: '#000000', color0: '#ffffff' })
    );
    // The tooltip marker: a rising bar's marker is painted in the up colour.
    echarts
      .getInstanceByDom(h.element)
      ?.dispatchAction({ type: 'showTip', seriesIndex: 0, dataIndex: 0 });
    runFrames();
    const styles = [...h.element.querySelectorAll('[style]')].map(
      (n) => n.getAttribute('style') ?? ''
    );
    expect(styles.some((st) => st.includes('background-color:#000000'))).toBe(true);
  });

  it('with neither a setting nor a token, fixed fallbacks still draw both directions', () => {
    const h = harness({});
    h.tokens.clear();
    expect(candleColors(h.ctx)).toEqual({ up: '#1ea672', down: '#dc2626' });
  });

  it('a theme change re-themes the chart and repaints with the new tokens', () => {
    const h = harness({});
    candlestickMount('svg')(h.element, h.ctx);
    h.series.set('', [point(1000, BAR)]);
    runFrames();
    const chart = echarts.getInstanceByDom(h.element);
    const setTheme = vi.spyOn(chart as echarts.EChartsType, 'setTheme');
    h.tokens.set('--sc-chart-up', '#0000ff');
    h.themeChanged();
    expect(setTheme).toHaveBeenCalledWith({ backgroundColor: 'transparent' });
    runFrames();
    expect(optionOf(h.element).series?.[0]?.itemStyle).toEqual(
      expect.objectContaining({ color: '#0000ff' })
    );
  });

  const zoomOf = (element: HTMLElement): { start?: number; end?: number }[] =>
    (
      echarts.getInstanceByDom(element)?.getOption() as {
        dataZoom?: { start?: number; end?: number }[];
      }
    ).dataZoom ?? [];
  const zoomTo = (element: HTMLElement): void => {
    echarts
      .getInstanceByDom(element)
      ?.dispatchAction({ type: 'dataZoom', dataZoomIndex: 0, start: 40, end: 60 });
  };

  it("a data update keeps the user's zoom (the layout is applied only when it changes)", () => {
    const h = harness({});
    candlestickMount('svg')(h.element, h.ctx);
    h.series.set('', [point(1000, BAR)]);
    runFrames();
    zoomTo(h.element);
    h.series.set('', [point(1000, BAR), point(2000, BAR)]);
    h.change();
    runFrames();
    expect(zoomOf(h.element)[0]).toEqual(expect.objectContaining({ start: 40, end: 60 }));
    expect(optionOf(h.element).series?.[0]?.data).toHaveLength(2);
  });

  it('a theme change keeps the zoom and redraws at once, never a blank frame', () => {
    const h = harness({});
    candlestickMount('svg')(h.element, h.ctx);
    h.series.set('', [point(1000, BAR)]);
    runFrames();
    zoomTo(h.element);
    h.themeChanged();
    // No frame run: the redraw is synchronous.
    expect(optionOf(h.element).series?.[0]?.data).toEqual([[1000, 10, 11, 9, 12]]);
    expect(zoomOf(h.element)[0]).toEqual(expect.objectContaining({ start: 40, end: 60 }));
  });

  it('a hidden panel does not paint, and catches up when shown', () => {
    const h = harness({ visible: false });
    candlestickMount('svg')(h.element, h.ctx);
    h.series.set('', [point(1000, BAR)]);
    h.change();
    runFrames();
    expect(h.element.dataset['scPaints']).toBeUndefined();
    h.setVisible(true);
    runFrames();
    expect(h.element.dataset['scPaints']).toBe('1');
    expect(optionOf(h.element).series?.[0]?.data).toEqual([[1000, 10, 11, 9, 12]]);
  });

  it('a feed that is not a series is reported in the panel, not thrown', () => {
    const h = harness({ mode: 'rows' });
    const view = candlestickMount('svg')(h.element, h.ctx);
    expect(h.problems).toEqual([{ title: 'A candlestick needs a series feed.' }]);
    expect(echarts.getInstanceByDom(h.element)).toBeUndefined();
    view.dispose();
  });

  it('a paint that throws is reported in the panel', () => {
    const h = harness({});
    candlestickMount('svg')(h.element, h.ctx);
    h.series.set('', [
      {
        x: 1,
        get: () => {
          throw new Error('boom');
        },
      },
    ]);
    runFrames();
    expect(h.problems).toEqual([
      { title: 'The candlestick could not draw its data.', detail: 'boom' },
    ]);
    // The shell now shows the problem: the pack stops drawing behind it.
    h.series.set('', [point(1000, BAR)]);
    h.change();
    runFrames();
    expect(h.problems).toHaveLength(1);
    expect(h.element.dataset['scPaints']).toBeUndefined();
  });

  it('dispose releases the chart, every listener, and a queued frame', () => {
    const h = harness({});
    const view = candlestickMount('svg')(h.element, h.ctx);
    expect(h.listeners()).toBeGreaterThan(0);
    h.change(); // a frame is queued
    view.dispose();
    expect(h.listeners()).toBe(0);
    expect(echarts.getInstanceByDom(h.element)).toBeUndefined();
    runFrames(); // the cancelled frame does nothing
    expect(h.element.dataset['scPaints']).toBeUndefined();
  });
});
