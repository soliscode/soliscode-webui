import { readFileSync } from 'node:fs';
import { join } from 'node:path';

import type { PanelContext, PanelProblem, SlotRow, SlotValue } from '@soliscode/panel-sdk';
import type { SettingsAccessor } from '@soliscode/settings';
import * as echarts from 'echarts/core';
import { SVGRenderer } from 'echarts/renderers';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { ASK_SERIES_ID, BID_SERIES_ID, layoutOption } from './depth-chart-option.js';
import {
  ASK_COLOR,
  BID_COLOR,
  depthChartMount,
  depthColors,
  depthOptions,
  narrowContext,
} from './depth-chart.js';

echarts.use([SVGRenderer]);

// jsdom has no layout: give the chart host (where ECharts is initialised) the size a browser would,
// or ECharts falls back to 100×100 and warns on every chart.
for (const [prop, size] of [
  ['clientWidth', 400],
  ['clientHeight', 300],
] as const) {
  const own = Object.getOwnPropertyDescriptor(HTMLElement.prototype, prop);
  Object.defineProperty(HTMLElement.prototype, prop, {
    configurable: true,
    get(this: HTMLElement): number {
      return this.classList.contains('sc-fin-dc__chart')
        ? size
        : ((own?.get?.call(this) as number | undefined) ?? 0);
    },
  });
}

// A 2D context that parses colours as a browser canvas does, for the colour check (`isCanvasColor`):
// it keeps a hex or rgb() value, and ignores anything else (`var(--x)`, a declaration), leaving the
// previous fillStyle. The kit's own stub answers every read with a new function, which no colour
// check can use. The chart itself is drawn with the SVG renderer and never reaches this.
const PAINTABLE = /^(#[0-9a-f]{3,8}|rgba?\([0-9., ]+\))$/i;
Object.defineProperty(HTMLCanvasElement.prototype, 'getContext', {
  configurable: true,
  value(this: HTMLCanvasElement) {
    let fill = '#000000';
    const target: Record<string | symbol, unknown> = {
      canvas: this,
      measureText: (text: string) => ({ width: text.length * 7 }),
    };
    return new Proxy(target, {
      get: (t, prop) => (prop === 'fillStyle' ? fill : prop in t ? t[prop] : () => undefined),
      set: (_t, prop, v: unknown) => {
        if (prop === 'fillStyle' && typeof v === 'string' && PAINTABLE.test(v)) {
          fill = v.toLowerCase();
        }
        return true;
      },
    });
  },
});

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
  document.body.replaceChildren();
});

function row(fields: Readonly<Record<string, SlotValue>>): SlotRow {
  return {
    key: `${String(fields['symbol'])}|${String(fields['price'])}`,
    get: (slot) => fields[slot],
    num: () => undefined,
    time: () => undefined,
  };
}

const book = (symbol: string): SlotRow[] => [
  row({ symbol, price: '100.03', bidSize: 0, askSize: 30 }),
  row({ symbol, price: '100.02', bidSize: 0, askSize: 20 }),
  row({ symbol, price: '100.01', bidSize: 10, askSize: 0 }),
  row({ symbol, price: '100.00', bidSize: 40, askSize: 0 }),
];

interface Harness {
  ctx: PanelContext;
  element: HTMLElement;
  rows: SlotRow[];
  problems: PanelProblem[];
  settings: Map<string, unknown>;
  tokens: Map<string, string>;
  failRows: { value: boolean };
  /** The subscription's total; undefined means "the rows are the whole subscription". */
  total: { value: number | undefined };
  change(): void;
  settingChanged(id: string): void;
  themeChanged(): void;
  setVisible(v: boolean): void;
  listeners(): number;
}

function harness(
  opts: {
    options?: Record<string, string | number | boolean>;
    visible?: boolean;
    mode?: 'series' | 'rows';
  } = {}
): Harness {
  const element = document.createElement('div');
  Object.defineProperty(element, 'clientWidth', { value: 400 });
  Object.defineProperty(element, 'clientHeight', { value: 300 });
  document.body.appendChild(element);
  const rows: SlotRow[] = [];
  const problems: PanelProblem[] = [];
  const settings = new Map<string, unknown>();
  const failRows = { value: false };
  const total: { value: number | undefined } = { value: undefined };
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
  // The shell's accessor also writes (set, reset): the narrowed context must not carry those.
  const accessor = {
    set: () => Promise.resolve(),
    reset: () => Promise.resolve(),
    validates: () => true,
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
      opts.mode === 'series'
        ? { mode: 'series', series: () => new Map(), onChange: (cb) => add(dataCbs, cb) }
        : {
            mode: 'rows',
            rows: () => {
              if (failRows.value) {
                throw new Error('feed broke');
              }
              return rows;
            },
            total: () => total.value ?? rows.length,
            onChange: (cb) => add(dataCbs, cb),
          },
    bound: () => true,
    options: { range: 'levels', levels: 20, percent: 2, midLine: true, ...opts.options },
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
    rows,
    problems,
    settings,
    tokens,
    failRows,
    total,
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

interface SeriesOpt {
  id: string;
  type: string;
  step: string;
  data: unknown[];
  color?: string;
  areaStyle?: { color?: string; opacity?: number };
  showSymbol?: boolean;
  markLine?: { data?: unknown[] };
}
type Opt = { series?: SeriesOpt[]; xAxis?: { min?: number; max?: number }[] };

const hostOf = (h: Harness): HTMLElement | null =>
  h.element.querySelector<HTMLElement>('.sc-fin-dc__chart');
const optionOf = (h: Harness): Opt => {
  const host = hostOf(h);
  return ((host && echarts.getInstanceByDom(host)?.getOption()) as Opt | undefined) ?? {};
};
const chartOf = (h: Harness): echarts.EChartsType => {
  const host = hostOf(h);
  const chart = host ? echarts.getInstanceByDom(host) : undefined;
  if (chart === undefined) {
    throw new Error('no chart');
  }
  return chart;
};
const stateOf = (h: Harness): string | undefined =>
  h.element.querySelector<HTMLElement>('.sc-fin-dc')?.dataset['state'];
const messageOf = (h: Harness): HTMLElement | null =>
  h.element.querySelector<HTMLElement>('.sc-fin-dc__message');
const seriesById = (h: Harness, id: string): SeriesOpt | undefined =>
  optionOf(h).series?.find((s) => s.id === id);

describe('finance.depth-chart: a book', () => {
  it('draws the two stepped areas, the axis bounds and the mid line, after a frame', () => {
    const h = harness();
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    expect(optionOf(h).series ?? []).toEqual([]); // nothing until the frame runs
    runFrames();
    expect(stateOf(h)).toBe('book');
    expect(messageOf(h)?.style.display).toBe('none');
    expect(hostOf(h)?.style.visibility).toBe('visible');
    const bids = seriesById(h, BID_SERIES_ID);
    const asks = seriesById(h, ASK_SERIES_ID);
    expect([bids?.type, bids?.step, asks?.type, asks?.step]).toEqual([
      'line',
      'start',
      'line',
      'end',
    ]);
    // A spread (0.01) of margin past the outermost levels, each curve extended flat to its edge.
    expect(bids?.data).toEqual([
      [99.99, 50],
      [100, 50],
      [100.01, 10],
    ]);
    expect(asks?.data).toEqual([
      [100.02, 20],
      [100.03, 50],
      [100.04, 50],
    ]);
    expect(optionOf(h).xAxis?.[0]).toEqual(expect.objectContaining({ min: 99.99, max: 100.04 }));
    expect(bids?.markLine?.data).toEqual([expect.objectContaining({ xAxis: 100.015 })]);
    expect(hostOf(h)?.getAttribute('aria-label')).toBe(
      'Depth chart for X: best bid 100.01, best ask 100.02, 2 bid levels, 2 ask levels'
    );
    expect(h.problems).toEqual([]);
  });

  it('the rendering contract: filled areas, a y axis from 0, an axis tooltip, an image role', () => {
    const h = harness();
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    type Full = Opt & {
      yAxis?: { min?: number }[];
      tooltip?: { trigger?: string }[];
    };
    const option = optionOf(h) as Full;
    expect(option.series?.map((x) => x.areaStyle)).toEqual([
      expect.objectContaining({ color: '#00aa00', opacity: 0.25 }),
      expect.objectContaining({ color: '#aa0000', opacity: 0.25 }),
    ]);
    expect(option.yAxis?.[0]?.min).toBe(0);
    expect(option.tooltip?.[0]?.trigger).toBe('axis');
    expect(hostOf(h)?.getAttribute('role')).toBe('img');
  });

  it('read-only: pointer events on every drawn element never touch ctx.selection', () => {
    const h = harness();
    h.rows.push(...book('X'));
    // Counted from before the mount: a panel that reports a selection must read ctx.selection.
    let reads = 0;
    const selection = h.ctx.selection;
    Object.defineProperty(h.ctx, 'selection', {
      get: () => {
        reads += 1;
        return selection;
      },
    });
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    // ZRender's own dispatch, at each drawn element (the areas, lines and mid line): it reaches handlers
    // registered with chart.on (ECharts listens on ZRender) and with getZr().on alike.
    type Dispatch = {
      storage: { getDisplayList(update?: boolean): object[] };
      handler: {
        dispatchToElement(
          target: { target: object; topTarget: object },
          name: string,
          e: object
        ): void;
      };
    };
    const zr = chartOf(h).getZr() as unknown as Dispatch & {
      trigger(name: string, e: object): void;
    };
    const drawn = zr.storage.getDisplayList(true);
    expect(drawn.length).toBeGreaterThan(0);
    // Every pointer event ECharts and ZRender expose, at each element and at ZRender itself (where a
    // global handler such as getZr().on('globalout') listens).
    const EVENTS = [
      'click',
      'dblclick',
      'mousedown',
      'mouseup',
      'mousemove',
      'mouseover',
      'mouseout',
      'globalout',
      'contextmenu',
      'mousewheel',
      'drag',
      'dragstart',
      'dragend',
      'dragenter',
      'dragleave',
      'dragover',
      'drop',
    ];
    for (const name of EVENTS) {
      // Shaped as ZRender's own events (its internal handlers read the nested native `event`).
      const native = { zrX: 10, zrY: 10, preventDefault: () => undefined };
      const e = {
        type: name,
        zrX: 10,
        zrY: 10,
        offsetX: 10,
        offsetY: 10,
        event: native,
        stop: () => undefined,
      };
      for (const el of drawn) {
        zr.handler.dispatchToElement({ target: el, topTarget: el }, name, e);
      }
      zr.trigger(name, e);
    }
    hostOf(h)?.dispatchEvent(new MouseEvent('click', { bubbles: true, detail: 1 }));
    expect(reads).toBe(0);
  });

  it('a side of one point (a level exactly on a percent edge) is drawn with a marker; others are not', () => {
    // mid 2, 50% → 1 .. 3: the bid at 1 and the ask at 3 sit on the edges, one point each.
    const h = harness({ options: { range: 'percent', percent: 50 } });
    h.rows.push(
      row({ symbol: 'X', price: '3', bidSize: 0, askSize: 7 }),
      row({ symbol: 'X', price: '1', bidSize: 4, askSize: 0 })
    );
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    expect(seriesById(h, BID_SERIES_ID)?.showSymbol).toBe(true);
    expect(seriesById(h, ASK_SERIES_ID)?.showSymbol).toBe(true);
    // A side with width (the levels range always has one) draws no markers.
    const wide = harness();
    wide.rows.push(...book('X'));
    depthChartMount('svg')(wide.element, wide.ctx);
    runFrames();
    expect(seriesById(wide, BID_SERIES_ID)?.showSymbol).toBe(false);
  });

  it('read-only by construction: the mount gets a context with no selection, built without reading it', () => {
    // The impossibility (design round 6): the mount never holds the shell's context, only this new
    // object, so nothing after it can reach ctx.selection by any route (a computed key,
    // Object.values, a cast or an alias), however the mount's code is written.
    const h = harness();
    let reads = 0;
    const selection = h.ctx.selection;
    Object.defineProperty(h.ctx, 'selection', {
      get: () => {
        reads += 1;
        return selection;
      },
    });
    const narrowed = narrowContext(h.ctx);
    expect(Object.keys(narrowed).sort()).toEqual(
      ['data', 'options', 'reportProblem', 'settings', 'theme', 'visibility'].sort()
    );
    expect(Object.values(narrowed)).not.toContain(selection);
    expect('selection' in narrowed).toBe(false);
    expect(Object.getPrototypeOf(narrowed)).toBe(Object.prototype);
    // Of the settings, read and watch only: no set or reset, which persist (design round 7).
    expect(Object.keys(narrowed.settings).sort()).toEqual(['get', 'watch']);
    expect(Object.getPrototypeOf(narrowed.settings)).toBe(Object.prototype);
    // The values too: the shell's own members, and functions carrying nothing extra.
    expect([narrowed.data, narrowed.options, narrowed.theme, narrowed.visibility]).toEqual([
      h.ctx.data,
      h.ctx.options,
      h.ctx.theme,
      h.ctx.visibility,
    ]);
    expect(narrowed.data).toBe(h.ctx.data);
    expect(narrowed.theme).toBe(h.ctx.theme);
    expect(narrowed.visibility).toBe(h.ctx.visibility);
    for (const fn of [narrowed.reportProblem, narrowed.settings.get, narrowed.settings.watch]) {
      expect(Object.keys(fn)).toEqual([]);
    }
    expect(reads).toBe(0);
    // reportProblem still reaches the shell's.
    narrowed.reportProblem({ title: 't' });
    expect(h.problems.map((p) => p.title)).toEqual(['t']);
    // The wiring: the only call of mount hands it the narrowed context, and mount takes nothing wider.
    const source = readFileSync(join(import.meta.dirname, 'depth-chart.ts'), 'utf8');
    expect(source.match(/\bmount\(element, /g)).toEqual(['mount(element, ']);
    expect(source).toContain('mount(element, narrowContext(ctx), renderer)');
    expect(source).toContain('function mount(element: HTMLElement, ctx: DepthContext,');
  });

  it('read-only, as a second check: no module of the panel names ctx.selection or registers a handler', () => {
    // An enumeration over the panel's whole module graph (its local imports; the rest is the SDK's
    // types and ECharts): ctx.selection is the only way to report a selection, and an event handler
    // the only way a pointer could reach code. Neither is named, and ctx is never read by a computed
    // key, a spread, a destructuring or a cast, the ways to reach a property without naming it. (The
    // runtime test below covers any read that does happen.)
    const files = [
      'depth-chart.ts',
      'depth-chart-option.ts',
      'depth-model.ts',
      'side-colors.ts',
      'book-state.ts',
      'decimal.ts',
    ];
    const local = /from '\.\/([a-z-]+)\.js'/g;
    for (const file of files) {
      // Code only: comments may name what the code must not touch.
      const source = readFileSync(join(import.meta.dirname, file), 'utf8')
        .replace(/\/\*[\s\S]*?\*\//g, '')
        .replace(/\/\/.*$/gm, '');
      // The list is the whole graph: every local import is in it.
      for (const [, imported] of source.matchAll(local)) {
        expect(files, `${file} imports ${String(imported)}`).toContain(`${String(imported)}.ts`);
      }
      for (const banned of [
        /selection/,
        /getZr/,
        /\.on\(/,
        /addEventListener/,
        /\bctx\s*\[/,
        /\.\.\.\s*ctx\b/,
        /}\s*=\s*ctx\b/,
        /\bctx\s+as\b/,
      ]) {
        expect(banned.test(source), `${file} matches ${String(banned)}`).toBe(false);
      }
    }
  });

  it('the mid line is DRAWN at the mid price, not at a rounding of it', () => {
    // ECharts rounds a mark line to 2 decimals by default: 100.015 was drawn on the best ask, and
    // 0.000123 (rounded to 0, off the axis) was not drawn at all (code review, !485).
    const cases: [string, SlotRow[], number][] = [
      ['an odd-tick spread at 0.01 ticks', book('X'), 100.015],
      [
        'a price under a cent',
        [
          row({ symbol: 'X', price: '0.000124', bidSize: 0, askSize: 5 }),
          row({ symbol: 'X', price: '0.000122', bidSize: 3, askSize: 0 }),
        ],
        0.000123,
      ],
    ];
    for (const [name, rows, mid] of cases) {
      const h = harness();
      h.rows.push(...rows);
      depthChartMount('svg')(h.element, h.ctx);
      runFrames();
      runFrames(); // ZRender draws on its own frame
      const dashed = [...h.element.querySelectorAll('path[stroke-dasharray]')];
      expect(dashed, name).toHaveLength(1);
      const x = Number(/^M([\d.]+) /.exec(dashed[0]?.getAttribute('d') ?? '')?.[1]);
      const want = chartOf(h).convertToPixel({ xAxisIndex: 0 }, mid);
      expect(
        Math.abs(x - want),
        `${name}: drawn at ${String(x)}, mid at ${String(want)}`
      ).toBeLessThan(1);
    }
  });

  it('the x axis labels its nice ticks but not its computed edges', () => {
    expect(layoutOption().xAxis).toMatchObject({
      axisLabel: { showMinLabel: false, showMaxLabel: false },
    });
  });

  it('with both sides outside a percent range, the mid line is drawn alone, at the mid', () => {
    // Bid 100, ask 101: mid 100.5. 0.01% (the minimum) is ±0.01005, inside the spread: no level, no
    // curve. The mark line lives on the (empty) bid series; ECharts 6.1.0 still draws it, pinned here.
    const h = harness({ options: { range: 'percent', percent: 0.01 } });
    h.rows.push(
      row({ symbol: 'X', price: '101', bidSize: 0, askSize: 5 }),
      row({ symbol: 'X', price: '100', bidSize: 3, askSize: 0 })
    );
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    runFrames();
    expect(seriesById(h, BID_SERIES_ID)?.data).toEqual([]);
    expect(seriesById(h, ASK_SERIES_ID)?.data).toEqual([]);
    const dashed = [...h.element.querySelectorAll('path[stroke-dasharray]')];
    expect(dashed).toHaveLength(1);
    const x = Number(/^M([\d.]+) /.exec(dashed[0]?.getAttribute('d') ?? '')?.[1]);
    expect(Math.abs(x - chartOf(h).convertToPixel({ xAxisIndex: 0 }, 100.5))).toBeLessThan(1);
  });

  it('a side narrower than 1% of the axis is drawn with markers, whatever its point count', () => {
    // The final design review's two books: each side two points, a fraction of a pixel apart.
    const cases: [string, SlotRow[], Record<string, string | number>, 'bids' | 'asks' | 'both'][] =
      [
        [
          'percent range, both sides',
          [
            row({ symbol: 'X', price: '100.06', bidSize: 0, askSize: 1 }),
            row({ symbol: 'X', price: '100.055', bidSize: 0, askSize: 1 }),
            row({ symbol: 'X', price: '99.955', bidSize: 1, askSize: 0 }),
            row({ symbol: 'X', price: '99.95', bidSize: 1, askSize: 0 }),
          ],
          { range: 'percent', percent: 0.05 },
          'both',
        ],
        [
          'levels range, one bid against twenty asks',
          [
            ...Array.from({ length: 20 }, (_, i) =>
              row({
                symbol: 'X',
                price: (100.01 + 0.5 * (19 - i)).toFixed(2),
                bidSize: 0,
                askSize: 1,
              })
            ),
            row({ symbol: 'X', price: '100.00', bidSize: 1, askSize: 0 }),
          ],
          { range: 'levels', levels: 20 },
          'bids',
        ],
      ];
    for (const [name, rows, options, marked] of cases) {
      const h = harness({ options });
      h.rows.push(...rows);
      depthChartMount('svg')(h.element, h.ctx);
      runFrames();
      expect(stateOf(h), name).toBe('book');
      const bids = seriesById(h, BID_SERIES_ID);
      const asks = seriesById(h, ASK_SERIES_ID);
      expect(bids?.data.length, name).toBeGreaterThan(1);
      expect(bids?.showSymbol, name).toBe(true);
      expect(asks?.showSymbol, name).toBe(marked === 'both');
    }
  });

  it('the label counts each side separately (an asymmetric book)', () => {
    const h = harness();
    h.rows.push(
      row({ symbol: 'X', price: '103', bidSize: 0, askSize: 1 }),
      row({ symbol: 'X', price: '102', bidSize: 0, askSize: 1 }),
      row({ symbol: 'X', price: '101', bidSize: 0, askSize: 1 }),
      row({ symbol: 'X', price: '100', bidSize: 1, askSize: 0 })
    );
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    expect(hostOf(h)?.getAttribute('aria-label')).toBe(
      'Depth chart for X: best bid 100, best ask 101, 1 bid levels, 3 ask levels'
    );
  });

  it('midLine off draws no mid line', () => {
    const h = harness({ options: { midLine: false } });
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    expect(seriesById(h, BID_SERIES_ID)?.markLine?.data ?? []).toEqual([]);
  });

  it('the percent range bounds the axis around the mid and extends the curves flat', () => {
    const h = harness({ options: { range: 'percent', percent: 0.01 } });
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    const x = optionOf(h).xAxis?.[0];
    expect(x?.min).toBeCloseTo(100.015 - 0.010_001_5, 9);
    expect(x?.max).toBeCloseTo(100.015 + 0.010_001_5, 9);
    // Within ±0.01: the best bid and best ask only, each extended to its edge.
    expect(seriesById(h, BID_SERIES_ID)?.data).toHaveLength(2);
    expect(seriesById(h, ASK_SERIES_ID)?.data).toHaveLength(2);
  });

  it('follows the feed, and a link change to another instrument redraws', () => {
    const h = harness();
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    expect(stateOf(h)).toBe('empty');
    h.rows.push(...book('X'));
    h.change();
    runFrames();
    expect(stateOf(h)).toBe('book');
    h.rows.splice(0, h.rows.length, ...book('Y').slice(1));
    h.change();
    runFrames();
    expect(hostOf(h)?.getAttribute('aria-label')).toMatch(/^Depth chart for Y: /);
    expect(seriesById(h, ASK_SERIES_ID)?.data).toEqual([
      [100.02, 20],
      [100.03, 20],
    ]);
  });

  it('the label is written only when it changes', async () => {
    const h = harness();
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    const host = hostOf(h);
    expect(host).not.toBeNull();
    const records: MutationRecord[] = [];
    const observer = new MutationObserver((r) => records.push(...r));
    observer.observe(host as Node, { attributes: true, attributeFilter: ['aria-label'] });
    h.change();
    runFrames();
    await Promise.resolve();
    records.push(...observer.takeRecords());
    expect(records).toEqual([]);
    h.rows.splice(0, 1);
    h.change();
    runFrames();
    await Promise.resolve();
    records.push(...observer.takeRecords());
    observer.disconnect();
    expect(records).toHaveLength(1);
  });
});

describe('finance.depth-chart: the states that draw no chart', () => {
  const cases: { name: string; rows: SlotRow[]; state: string; text: string }[] = [
    { name: 'an empty subscription', rows: [], state: 'empty', text: 'No order book to show' },
    {
      name: 'a one-sided book (bids only)',
      rows: book('X').slice(2),
      state: 'select',
      text: 'Select an instrument',
    },
    {
      name: 'a one-sided book (asks only)',
      rows: book('X').slice(0, 2),
      state: 'select',
      text: 'Select an instrument',
    },
    {
      name: 'several instruments',
      rows: [...book('X'), ...book('Y')],
      state: 'select',
      text: 'Select an instrument',
    },
    {
      name: 'a size too large to chart',
      rows: [
        row({ symbol: 'X', price: '2', bidSize: 0, askSize: '9'.repeat(400) }),
        row({ symbol: 'X', price: '1', bidSize: 1, askSize: 0 }),
      ],
      state: 'unplottable',
      text: 'This book cannot be charted',
    },
  ];
  it('a whole-looking book that is a fragment of a larger subscription: "Select an instrument"', () => {
    // One symbol, both sides, but the subscription holds more rows than the window: the panel must
    // pass the subscription's total to the draw rule, not the window's length.
    const h = harness();
    h.rows.push(...book('X'));
    h.total.value = 9;
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    expect(stateOf(h)).toBe('select');
    expect(messageOf(h)?.textContent).toBe('Select an instrument');
    expect(hostOf(h)?.style.visibility).toBe('hidden');
  });

  for (const c of cases) {
    it(`${c.name}: "${c.text}", the chart hidden, no problem`, () => {
      const h = harness();
      h.rows.push(...c.rows);
      depthChartMount('svg')(h.element, h.ctx);
      runFrames();
      expect(stateOf(h)).toBe(c.state);
      expect(messageOf(h)?.textContent).toBe(c.text);
      expect(messageOf(h)?.style.display).toBe('flex');
      expect(hostOf(h)?.style.visibility).toBe('hidden');
      expect(h.problems).toEqual([]);
    });
  }

  it('a book that becomes one-sided hides the chart, and shows it again when whole', () => {
    const h = harness();
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    h.rows.splice(0, 2);
    h.change();
    runFrames();
    expect(stateOf(h)).toBe('select');
    expect(hostOf(h)?.style.visibility).toBe('hidden');
    h.rows.unshift(...book('X').slice(0, 2));
    h.change();
    runFrames();
    expect(stateOf(h)).toBe('book');
    expect(hostOf(h)?.style.visibility).toBe('visible');
    expect(messageOf(h)?.style.display).toBe('none');
  });
});

describe('finance.depth-chart: options and colours', () => {
  // Each row breaks one guard: removing that guard makes its named row fail.
  const DEFAULTS = { range: 'levels', levels: 20, percent: 2, midLine: true };
  const OPTION_CASES: [string, Record<string, unknown>, Record<string, unknown>][] = [
    ['nothing set: the defaults', {}, {}],
    [
      'valid values kept',
      { range: 'percent', levels: 7, percent: 0.5, midLine: false },
      { range: 'percent', levels: 7, percent: 0.5, midLine: false },
    ],
    ['range: an unknown value is levels', { range: 'nonsense' }, {}],
    ['levels: not an integer is the default', { levels: 2.5 }, {}],
    ['levels: a string is the default', { levels: '5' }, {}],
    ['levels: below 1 clamps to 1', { levels: 0 }, { levels: 1 }],
    ['levels: above 50 clamps to 50', { levels: 500 }, { levels: 50 }],
    ['percent: NaN is the default', { percent: Number.NaN }, {}],
    ['percent: Infinity is the default', { percent: Number.POSITIVE_INFINITY }, {}],
    ['percent: a string is the default', { percent: '1' }, {}],
    ['percent: below 0.01 clamps', { percent: 0 }, { percent: 0.01 }],
    ['percent: above 100 clamps', { percent: 1e9 }, { percent: 100 }],
    ['midLine: a string is the default (on)', { midLine: 'false' }, {}],
    ['midLine: false turns it off', { midLine: false }, { midLine: false }],
    ['midLine: 0 is the default (on)', { midLine: 0 }, {}],
    ["midLine: '' is the default (on)", { midLine: '' }, {}],
  ];
  for (const [name, given, expected] of OPTION_CASES) {
    it(`option guard: ${name}`, () => {
      expect(depthOptions(given)).toEqual({ ...DEFAULTS, ...expected });
    });
  }

  it('a midLine option that is not a boolean still draws the line', () => {
    const h = harness({ options: { midLine: 'no' } });
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    expect(seriesById(h, BID_SERIES_ID)?.markLine?.data).toHaveLength(1);
  });

  it('colours: a setting, else the theme token, else the fallback; a non-colour setting falls back', () => {
    const h = harness();
    expect(depthColors(h.ctx)).toEqual({ bid: '#00aa00', ask: '#aa0000' });
    h.settings.set(BID_COLOR, '#123456');
    h.settings.set(ASK_COLOR, 'red;background:url(x)');
    expect(depthColors(h.ctx)).toEqual({ bid: '#123456', ask: '#aa0000' });
    // Black and white are colours: the check starts from two colours so that neither start can be
    // mistaken for a value that failed to parse (a one-start check rejects one of them).
    h.settings.set(BID_COLOR, '#000000');
    h.settings.set(ASK_COLOR, '#ffffff');
    expect(depthColors(h.ctx)).toEqual({ bid: '#000000', ask: '#ffffff' });
    // CSS accepts a custom-property reference; a canvas cannot paint one, so it falls back.
    vi.stubGlobal('CSS', { supports: () => true });
    h.settings.set(BID_COLOR, 'var(--brand)');
    expect(depthColors(h.ctx).bid).toBe('#00aa00');
    // So does a theme token the canvas cannot paint.
    h.tokens.set('--sc-chart-up', 'var(--brand)');
    expect(depthColors(h.ctx).bid).toBe('#1ea672');
    h.tokens.set('--sc-chart-up', '#00aa00');
    // An unpaintable primary token yields to a paintable secondary one, not to the fixed fallback.
    h.settings.clear();
    h.tokens.set('--sc-chart-up', 'var(--brand)');
    h.tokens.set('--sc-chart-down', 'var(--brand)');
    h.tokens.set('--sc-up', '#333333');
    h.tokens.set('--sc-down', '#444444');
    expect(depthColors(h.ctx)).toEqual({ bid: '#333333', ask: '#444444' });
    // The secondary tokens, when the chart tokens are absent.
    h.settings.clear();
    h.tokens.clear();
    h.tokens.set('--sc-up', '#111111');
    h.tokens.set('--sc-down', '#222222');
    expect(depthColors(h.ctx)).toEqual({ bid: '#111111', ask: '#222222' });
    h.tokens.set('--sc-chart-up', '#00aa00');
    h.tokens.set('--sc-chart-down', '#aa0000');
    h.settings.clear();
    h.tokens.clear();
    expect(depthColors(h.ctx)).toEqual({ bid: '#1ea672', ask: '#dc2626' });
  });

  it('a colour setting change repaints with the new colour', () => {
    const h = harness();
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    expect(seriesById(h, BID_SERIES_ID)?.color).toBe('#00aa00');
    h.settings.set(BID_COLOR, '#123456');
    h.settingChanged(BID_COLOR);
    runFrames();
    expect(seriesById(h, BID_SERIES_ID)?.color).toBe('#123456');
    h.settings.set(ASK_COLOR, '#654321');
    h.settingChanged(ASK_COLOR);
    runFrames();
    expect(seriesById(h, ASK_SERIES_ID)?.color).toBe('#654321');
  });
});

describe('finance.depth-chart: lifecycle', () => {
  it('a theme change re-themes and repaints at once, keeping the series', () => {
    const h = harness();
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    const chart = chartOf(h);
    const setTheme = vi.spyOn(chart, 'setTheme');
    const setOption = vi.spyOn(chart, 'setOption');
    h.tokens.set('--sc-chart-up', '#0000ff');
    h.themeChanged();
    // Re-themed, and the layout re-applied with notMerge (setTheme drops it), before the repaint.
    expect(setTheme).toHaveBeenCalledWith({ backgroundColor: 'transparent' });
    expect(setOption).toHaveBeenCalledWith(layoutOption(), { notMerge: true });
    // No frame run: the repaint is immediate, so there is no blank frame.
    expect(seriesById(h, BID_SERIES_ID)?.color).toBe('#0000ff');
    expect(seriesById(h, ASK_SERIES_ID)?.data).toHaveLength(3);
  });

  it('showing the panel again with nothing changed while hidden does not repaint', () => {
    const h = harness();
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    expect(h.element.dataset['scPaints']).toBe('1');
    h.setVisible(false);
    h.setVisible(true);
    runFrames();
    expect(h.element.dataset['scPaints']).toBe('1');
  });

  it('a hidden panel does not paint, and catches up when shown', () => {
    const h = harness({ visible: false });
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    expect(stateOf(h)).toBeUndefined();
    expect(h.element.dataset['scPaints']).toBeUndefined();
    h.setVisible(true);
    runFrames();
    expect(stateOf(h)).toBe('book');
    expect(h.element.dataset['scPaints']).toBe('1');
  });

  it('a series feed is a contract defect, reported', () => {
    const h = harness({ mode: 'series' });
    depthChartMount('svg')(h.element, h.ctx);
    expect(h.problems.map((p) => p.title)).toEqual(['A depth chart needs a rows feed.']);
  });

  it('a paint that throws is reported once and painting stops', () => {
    const h = harness();
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    h.failRows.value = true;
    h.change();
    runFrames();
    h.change();
    runFrames();
    expect(h.problems.map((p) => [p.title, p.detail])).toEqual([
      ['The depth chart could not draw its data.', 'feed broke'],
    ]);
  });

  it('dispose removes every listener', () => {
    const h = harness();
    const view = depthChartMount('svg')(h.element, h.ctx);
    expect(h.listeners()).toBe(5);
    view.dispose();
    expect(h.listeners()).toBe(0);
  });

  it('dispose cancels a queued frame', () => {
    const h = harness();
    h.rows.push(...book('X'));
    const cancelled: number[] = [];
    vi.stubGlobal('cancelAnimationFrame', (id: number) => {
      cancelled.push(id);
      frames[id - 1] = () => undefined;
    });
    const view = depthChartMount('svg')(h.element, h.ctx); // queues frame 1
    view.dispose();
    expect(cancelled).toEqual([1]);
  });

  it('dispose disconnects the resize observer', () => {
    const disconnected: unknown[] = [];
    vi.stubGlobal(
      'ResizeObserver',
      class {
        observe(): void {
          // no layout in jsdom
        }
        disconnect(): void {
          disconnected.push(this);
        }
      }
    );
    const h = harness();
    const view = depthChartMount('svg')(h.element, h.ctx);
    expect(disconnected).toHaveLength(0);
    view.dispose();
    expect(disconnected).toHaveLength(1);
  });

  it('dispose disposes the chart and removes its DOM', () => {
    const h = harness();
    h.rows.push(...book('X'));
    const view = depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    const host = hostOf(h);
    expect(host && echarts.getInstanceByDom(host)).toBeDefined();
    view.dispose();
    expect(host && echarts.getInstanceByDom(host)).toBeUndefined();
    expect(h.element.querySelector('.sc-fin-dc')).toBeNull();
  });

  it('a theme change while hidden re-themes but does not paint; the panel paints when shown', () => {
    const h = harness();
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    expect(h.element.dataset['scPaints']).toBe('1');
    h.setVisible(false);
    const chart = chartOf(h);
    const setTheme = vi.spyOn(chart, 'setTheme');
    const setOption = vi.spyOn(chart, 'setOption');
    h.tokens.set('--sc-chart-up', '#0000ff');
    h.themeChanged();
    runFrames();
    // Re-themed and re-laid-out at once even while hidden; only the data paint waits.
    expect(setTheme).toHaveBeenCalledTimes(1);
    expect(setOption.mock.calls).toEqual([[layoutOption(), { notMerge: true }]]);
    expect(h.element.dataset['scPaints']).toBe('1');
    h.setVisible(true);
    runFrames();
    expect(h.element.dataset['scPaints']).toBe('2');
    expect(seriesById(h, BID_SERIES_ID)?.color).toBe('#0000ff');
  });

  it('showing the panel resizes the chart (it may have resized while hidden)', () => {
    const h = harness();
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    const host = hostOf(h);
    const chart = host ? echarts.getInstanceByDom(host) : undefined;
    expect(chart).toBeDefined();
    const resize = vi.spyOn(chart as echarts.EChartsType, 'resize');
    h.setVisible(false);
    expect(resize).not.toHaveBeenCalled();
    h.setVisible(true);
    expect(resize).toHaveBeenCalledTimes(1);
  });

  it('a message state keeps the chart host its size, so returning to the book needs no resize', () => {
    const h = harness();
    h.rows.push(...book('X'));
    depthChartMount('svg')(h.element, h.ctx);
    runFrames();
    const host = hostOf(h);
    const chart = host ? echarts.getInstanceByDom(host) : undefined;
    const resize = vi.spyOn(chart as echarts.EChartsType, 'resize');
    h.rows.splice(0, 2); // one-sided: select
    h.change();
    runFrames();
    // Hidden by visibility, never display: the host keeps its layout box.
    expect(host?.style.visibility).toBe('hidden');
    expect(host?.style.display).toBe('');
    h.rows.unshift(...book('X').slice(0, 2));
    h.change();
    runFrames();
    expect(host?.style.visibility).toBe('visible');
    expect(resize).not.toHaveBeenCalled();
  });
});
