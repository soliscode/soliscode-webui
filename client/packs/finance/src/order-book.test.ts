import type { PanelContext, PanelProblem, SlotRow, SlotValue } from '@soliscode/panel-sdk';
import type { SettingsAccessor } from '@soliscode/settings';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  ASK_COLOR,
  BID_COLOR,
  EMPTY_TEXT,
  SELECT_TEXT,
  bookColors,
  orderBookMount,
} from './order-book.js';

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

function row(key: string, fields: Readonly<Record<string, SlotValue>>): SlotRow {
  return {
    key,
    get: (slot) => fields[slot],
    num: (slot) => {
      const v = fields[slot];
      const n = typeof v === 'number' ? v : typeof v === 'string' ? Number(v) : NaN;
      return Number.isFinite(n) ? n : undefined;
    },
    time: () => undefined,
  };
}

const book = (symbol: string): SlotRow[] => [
  row(`${symbol}|100.03`, { symbol, price: '100.03', bidSize: 0, askSize: 100, askOrders: 1 }),
  row(`${symbol}|100.02`, { symbol, price: '100.02', bidSize: 0, askSize: 0 }),
  row(`${symbol}|100.01`, { symbol, price: '100.01', bidSize: 400, askSize: 0, bidOrders: 4 }),
];

interface Harness {
  ctx: PanelContext;
  element: HTMLElement;
  rows: SlotRow[];
  total: { value: number | undefined };
  problems: PanelProblem[];
  selections: (SlotRow | null)[];
  settings: Map<string, unknown>;
  tokens: Map<string, string>;
  change(): void;
  settingChanged(id: string): void;
  themeChanged(): void;
  setVisible(v: boolean): void;
  listeners(): number;
}

function harness(
  opts: {
    bound?: readonly string[];
    options?: Record<string, string | number | boolean>;
    visible?: boolean;
    mode?: 'series' | 'rows';
  } = {}
): Harness {
  const element = document.createElement('div');
  document.body.appendChild(element);
  const rows: SlotRow[] = [];
  /** The subscription's total; undefined means "the rows are the whole subscription". */
  const total: { value: number | undefined } = { value: undefined };
  const problems: PanelProblem[] = [];
  const selections: (SlotRow | null)[] = [];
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
  const bound = new Set(
    opts.bound ?? ['symbol', 'price', 'bidSize', 'askSize', 'bidOrders', 'askOrders']
  );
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
      opts.mode === 'series'
        ? { mode: 'series', series: () => new Map(), onChange: (cb) => add(dataCbs, cb) }
        : {
            mode: 'rows',
            rows: () => rows,
            total: () => total.value ?? rows.length,
            onChange: (cb) => add(dataCbs, cb),
          },
    bound: (slot) => bound.has(slot),
    options: { levels: 10, sizeBar: 'level', ...opts.options },
    settings: accessor,
    theme: {
      token: (name) => tokens.get(name),
      echarts: () => ({}),
      onChange: (cb) => add(themeCbs, cb),
    },
    visibility,
    regionLabel: { get: () => undefined, onChange: () => () => undefined },
    selection: { report: (r) => selections.push(r) },
    render: () => undefined,
    reportProblem: (p) => problems.push(p),
  };
  return {
    ctx,
    element,
    rows,
    total,
    problems,
    selections,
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

const state = (h: Harness): string | undefined =>
  h.element.querySelector<HTMLElement>('.sc-fin-ob')?.dataset['state'];
const text = (h: Harness, selector: string): string[] =>
  [...h.element.querySelectorAll(selector)].map((n) => n.textContent);

describe('finance.order-book: what it draws', () => {
  it('one instrument: bids left and asks right, best first, the spread, and the order columns', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    expect(state(h)).toBe('book');
    expect(text(h, '.sc-fin-ob__label')).toEqual([
      'Orders',
      'Size',
      'Bid',
      'Ask',
      'Size',
      'Orders',
    ]);
    expect(text(h, '.sc-fin-ob__price--bid')).toEqual(['100.01']);
    expect(text(h, '.sc-fin-ob__price--ask')).toEqual(['100.03']);
    expect(text(h, '.sc-fin-ob__spread')).toEqual(['Spread 0.02']);
    expect(text(h, '.sc-fin-ob__orders')).toEqual(['4', '1']);
    expect(h.problems).toEqual([]);
  });

  it('each side shows its order column when its own order slot is bound', () => {
    const bidOnly = harness({ bound: ['symbol', 'price', 'bidSize', 'askSize', 'bidOrders'] });
    bidOnly.rows.push(...book('X'));
    orderBookMount()(bidOnly.element, bidOnly.ctx);
    runFrames();
    expect(text(bidOnly, '.sc-fin-ob__label')).toEqual(['Orders', 'Size', 'Bid', 'Ask', 'Size']);
    expect(text(bidOnly, '.sc-fin-ob__orders')).toEqual(['4']);
    const askOnly = harness({ bound: ['symbol', 'price', 'bidSize', 'askSize', 'askOrders'] });
    askOnly.rows.push(...book('X'));
    orderBookMount()(askOnly.element, askOnly.ctx);
    runFrames();
    expect(text(askOnly, '.sc-fin-ob__label')).toEqual(['Size', 'Bid', 'Ask', 'Size', 'Orders']);
    expect(text(askOnly, '.sc-fin-ob__orders')).toEqual(['1']);
  });

  it('no order columns when neither order slot is bound', () => {
    const h = harness({ bound: ['symbol', 'price', 'bidSize', 'askSize'] });
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    expect(text(h, '.sc-fin-ob__label')).toEqual(['Size', 'Bid', 'Ask', 'Size']);
    expect(h.element.querySelectorAll('.sc-fin-ob__orders')).toHaveLength(0);
  });

  it('a level-index row holds the nth bid and the nth ask; a shorter side leaves blank cells', () => {
    const h = harness({ bound: ['symbol', 'price', 'bidSize', 'askSize'] });
    h.rows.push(
      row('a2', { symbol: 'X', price: '10.2', bidSize: 0, askSize: 5 }),
      row('a1', { symbol: 'X', price: '10.1', bidSize: 0, askSize: 7 }),
      row('b1', { symbol: 'X', price: '10.0', bidSize: 3, askSize: 0 })
    );
    orderBookMount()(h.element, h.ctx);
    runFrames();
    const levels = [...h.element.querySelectorAll('.sc-fin-ob__level')].map((tr) =>
      [...tr.children].map((c) => c.textContent)
    );
    expect(levels).toEqual([
      ['3', '10.0', '10.1', '7'],
      ['', '', '10.2', '5'],
    ]);
  });

  it('size bars carry their length, from the inner edge of each side', () => {
    const h = harness({ bound: ['symbol', 'price', 'bidSize', 'askSize'] });
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    const bars = [...h.element.querySelectorAll<HTMLElement>('.sc-fin-ob__bar')];
    expect(bars.map((b) => b.dataset['bar'])).toEqual(['100.0%', '25.0%']);
    expect(bars[0]?.style.right).toBe('0px');
    expect(bars[1]?.style.left).toBe('0px');
  });

  it('sizeBar none draws no bars', () => {
    const h = harness({ options: { sizeBar: 'none' } });
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    expect(h.element.querySelectorAll('.sc-fin-ob__bar')).toHaveLength(0);
  });

  it('the `levels` option caps each side', () => {
    const h = harness({ options: { levels: 1 } });
    h.rows.push(
      row('a2', { symbol: 'X', price: '2', bidSize: 0, askSize: 1 }),
      row('a1', { symbol: 'X', price: '1.5', bidSize: 0, askSize: 1 }),
      row('b1', { symbol: 'X', price: '1', bidSize: 1, askSize: 0 }),
      row('b2', { symbol: 'X', price: '0.5', bidSize: 1, askSize: 0 })
    );
    orderBookMount()(h.element, h.ctx);
    runFrames();
    expect(h.element.querySelectorAll('.sc-fin-ob__level')).toHaveLength(1);
  });
});

describe('finance.order-book: the three states', () => {
  it('several instruments: "select an instrument"', () => {
    const h = harness();
    h.rows.push(...book('X'), ...book('Y'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    expect(state(h)).toBe('select');
    expect(text(h, '.sc-fin-ob__message')).toEqual([SELECT_TEXT]);
  });

  it('one symbol filling a window whose subscription is larger: a fragment, not a book', () => {
    const h = harness();
    h.rows.push(...book('X'));
    h.total.value = 10;
    orderBookMount()(h.element, h.ctx);
    runFrames();
    expect(state(h)).toBe('select');
  });

  it('an empty subscription: "no order book for this instrument"', () => {
    const h = harness();
    orderBookMount()(h.element, h.ctx);
    runFrames();
    expect(state(h)).toBe('empty');
    expect(text(h, '.sc-fin-ob__message')).toEqual([EMPTY_TEXT]);
  });

  it('follows the feed: a book appears, then a link change to another instrument redraws', () => {
    const h = harness();
    orderBookMount()(h.element, h.ctx);
    runFrames();
    expect(state(h)).toBe('empty');
    h.rows.push(...book('X'));
    h.change();
    runFrames();
    expect(state(h)).toBe('book');
    h.rows.splice(0, h.rows.length, ...book('Y'));
    h.change();
    runFrames();
    expect(h.element.querySelector('[data-key]')?.getAttribute('data-key')).toMatch(/^Y\|/);
  });
});

describe('finance.order-book: selection', () => {
  it('a click reports the level; a second click clears it', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    const bidPrice = h.element.querySelector<HTMLElement>('.sc-fin-ob__price--bid');
    bidPrice?.click();
    expect(h.selections.map((r) => r?.key)).toEqual(['X|100.01']);
    runFrames();
    expect(h.element.querySelectorAll('.sc-fin-ob__cell--selected').length).toBeGreaterThan(0);
    h.element.querySelector<HTMLElement>('.sc-fin-ob__price--bid')?.click();
    expect(h.selections.at(-1)).toBeNull();
  });

  it('the keyboard selects too: Enter and Space toggle, and aria-pressed follows', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    const button = (): HTMLElement | null =>
      h.element.querySelector<HTMLElement>('.sc-fin-ob__price--ask[role="button"]');
    expect(button()?.tabIndex).toBe(0);
    expect(button()?.getAttribute('aria-pressed')).toBe('false');
    expect(button()?.getAttribute('aria-label')).toBe('Ask 100.03');
    const enter = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true });
    button()?.dispatchEvent(enter);
    expect(enter.defaultPrevented).toBe(true);
    expect(h.selections.map((r) => r?.key)).toEqual(['X|100.03']);
    runFrames();
    expect(button()?.getAttribute('aria-pressed')).toBe('true');
    button()?.dispatchEvent(new KeyboardEvent('keydown', { key: ' ', bubbles: true }));
    expect(h.selections.at(-1)).toBeNull();
    const other = new KeyboardEvent('keydown', { key: 'a', bubbles: true, cancelable: true });
    button()?.dispatchEvent(other);
    expect(other.defaultPrevented).toBe(false);
    expect(h.selections).toHaveLength(2);
  });

  it('keyboard focus stays on the same level across repaints', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    h.element.querySelector<HTMLElement>('.sc-fin-ob__price--bid')?.focus();
    h.change();
    runFrames();
    expect(document.activeElement?.getAttribute('data-key')).toBe('X|100.01');
    expect(document.activeElement?.classList.contains('sc-fin-ob__price--bid')).toBe(true);
  });

  it('a click outside a level selects nothing', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    h.element.querySelector<HTMLElement>('.sc-fin-ob__spread')?.click();
    expect(h.selections).toEqual([]);
  });
});

describe('finance.order-book: colours, visibility, lifecycle', () => {
  it('colours come from the settings, else the theme tokens, else a fallback', () => {
    const h = harness();
    expect(bookColors(h.ctx)).toEqual({ bid: '#00aa00', ask: '#aa0000' });
    h.settings.set(BID_COLOR, '#123456');
    h.settings.set(ASK_COLOR, '#654321');
    expect(bookColors(h.ctx)).toEqual({ bid: '#123456', ask: '#654321' });
    h.settings.clear();
    h.tokens.clear();
    expect(bookColors(h.ctx)).toEqual({ bid: '#1ea672', ask: '#dc2626' });
  });

  it('a colour setting change repaints with the new colour', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    h.settings.set(BID_COLOR, '#123456');
    h.settingChanged(BID_COLOR);
    runFrames();
    expect(h.element.querySelector<HTMLElement>('.sc-fin-ob__price--bid')?.style.color).toBe(
      'rgb(18, 52, 86)'
    );
  });

  it('a theme change repaints with the new up/down tokens', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    h.tokens.set('--sc-chart-up', '#0000ff');
    h.themeChanged();
    runFrames();
    expect(h.element.querySelector<HTMLElement>('.sc-fin-ob__price--bid')?.style.color).toBe(
      'rgb(0, 0, 255)'
    );
  });

  it('a hidden panel does not paint, and catches up when shown', () => {
    const h = harness({ visible: false });
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    expect(state(h)).toBeUndefined();
    h.setVisible(true);
    runFrames();
    expect(state(h)).toBe('book');
    expect(h.element.dataset['scPaints']).toBe('1');
  });

  it('a series feed is a contract defect, reported', () => {
    const h = harness({ mode: 'series' });
    orderBookMount()(h.element, h.ctx).dispose();
    expect(h.problems.map((p) => p.title)).toEqual(['An order book needs a rows feed.']);
  });

  it('a paint that throws is reported once and painting stops', () => {
    const h = harness();
    h.rows.push(...book('X'));
    const boom = row('boom', { symbol: 'X' });
    boom.get = () => {
      throw new Error('bad row');
    };
    h.rows.push(boom);
    orderBookMount()(h.element, h.ctx);
    runFrames();
    h.change();
    runFrames();
    expect(h.problems).toEqual([
      { title: 'The order book could not draw its data.', detail: 'bad row' },
    ]);
  });

  it('dispose releases every listener and removes its DOM', () => {
    const h = harness();
    h.rows.push(...book('X'));
    const instance = orderBookMount()(h.element, h.ctx);
    runFrames();
    instance.dispose();
    expect(h.listeners()).toBe(0);
    expect(h.element.querySelector('.sc-fin-ob')).toBeNull();
  });
});
