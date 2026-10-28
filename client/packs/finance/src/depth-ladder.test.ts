import { readFileSync } from 'node:fs';
import { join } from 'node:path';

import type { PanelContext, PanelProblem, SlotRow, SlotValue } from '@soliscode/panel-sdk';
import type { SettingsAccessor } from '@soliscode/settings';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { EMPTY_TEXT, SELECT_TEXT } from './book-state.js';
import {
  ASK_COLOR,
  BAR_HEIGHT,
  BID_COLOR,
  SPAN_TEXT,
  UNPLOTTABLE_TEXT,
  depthLadderMount,
  ladderOptions,
  rowHeightOf,
} from './depth-ladder.js';

let frames: (() => void)[] = [];
const runFrames = (): void => {
  const due = frames;
  frames = [];
  for (const f of due) {
    f();
  }
};
let observers: { cb: () => void; disconnected: boolean; targets: Element[] }[] = [];
beforeEach(() => {
  frames = [];
  observers = [];
  vi.stubGlobal('requestAnimationFrame', (cb: () => void) => frames.push(cb));
  vi.stubGlobal('cancelAnimationFrame', (id: number) => {
    frames[id - 1] = () => undefined;
  });
  vi.stubGlobal(
    'ResizeObserver',
    class {
      private readonly entry: { cb: () => void; disconnected: boolean; targets: Element[] };
      constructor(cb: () => void) {
        this.entry = { cb, disconnected: false, targets: [] };
        observers.push(this.entry);
      }
      observe(target: Element): void {
        // Recorded (the test asserts the root is observed); `resized()` drives the callback.
        this.entry.targets.push(target);
      }
      disconnect(): void {
        this.entry.disconnected = true;
      }
    }
  );
});
afterEach(() => {
  vi.unstubAllGlobals();
  document.body.replaceChildren();
});

function row(fields: Readonly<Record<string, SlotValue>>): SlotRow {
  return {
    key: String(fields['price']),
    get: (slot) => fields[slot],
    num: () => undefined,
    time: () => undefined,
  };
}

/**
 * A one-tick book of symbol X, price descending: asks at 100.01 … 100.0k, bids at 100.00 down, the
 * last trade at `last`, a volume of 7 on every row.
 */
function book(
  opts: { asks?: number; bids?: number; last?: string; symbol?: string; size?: SlotValue } = {}
): SlotRow[] {
  const asks = opts.asks ?? 5;
  const bids = opts.bids ?? 5;
  const out: SlotRow[] = [];
  for (let i = asks; i >= 1; i--) {
    const price = (100 + i / 100).toFixed(2);
    out.push(
      row({
        symbol: opts.symbol ?? 'X',
        price,
        bidSize: 0,
        askSize: opts.size ?? i * 10,
        volume: 7,
        last: price === (opts.last ?? '100.01'),
      })
    );
  }
  for (let i = 0; i < bids; i++) {
    const price = (100 - i / 100).toFixed(2);
    out.push(
      row({
        symbol: opts.symbol ?? 'X',
        price,
        bidSize: (i + 1) * 100,
        askSize: 0,
        volume: 7,
        last: price === (opts.last ?? '100.01'),
      })
    );
  }
  return out;
}

interface Harness {
  ctx: PanelContext;
  element: HTMLElement;
  rows: SlotRow[];
  problems: PanelProblem[];
  settings: Map<string, unknown>;
  tokens: Map<string, string>;
  total: { value: number | undefined };
  failRows: { value: boolean };
  change(): void;
  settingChanged(id: string): void;
  themeChanged(): void;
  setVisible(v: boolean): void;
  listeners(): number;
}

function harness(
  opts: {
    options?: Record<string, unknown>;
    bound?: readonly string[];
    visible?: boolean;
    mode?: 'rows' | 'series';
  } = {}
): Harness {
  const element = document.createElement('div');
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
  const bound = new Set(opts.bound ?? ['symbol', 'price', 'bidSize', 'askSize', 'volume', 'last']);
  const accessor = {
    get: (id: string) => settings.get(id),
    set: () => Promise.resolve(),
    reset: () => Promise.resolve(),
    validates: () => true,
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
    bound: (slot) => bound.has(slot),
    options: { levels: 25, tickSize: '', autoCenter: true, volumeColumn: true, ...opts.options },
    settings: accessor,
    theme: {
      token: (name) => tokens.get(name),
      echarts: () => ({}),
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
    total,
    failRows,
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

const rootOf = (h: Harness): HTMLElement => {
  const root = h.element.querySelector<HTMLElement>('.sc-fin-dl');
  if (root === null) throw new Error('no root');
  return root;
};
const stateOf = (h: Harness): string | null => rootOf(h).getAttribute('data-state');
const rowsOf = (h: Harness): HTMLTableRowElement[] => [
  ...h.element.querySelectorAll<HTMLTableRowElement>('tbody .sc-fin-dl__row'),
];
const prices = (h: Harness): (string | null)[] =>
  rowsOf(h).map((r) => r.getAttribute('data-price'));
const col = (h: Harness, name: string): string[] =>
  [...h.element.querySelectorAll(`tbody .sc-fin-dl__${name}`)].map((c) => c.textContent);
const cellAt = (h: Harness, price: string, name: string): string | null | undefined =>
  rowsOf(h)
    .find((r) => r.getAttribute('data-price') === price)
    ?.querySelector(`.sc-fin-dl__${name}`)?.textContent;
const middle = (h: Harness): string | null => {
  const all = prices(h);
  return all[(all.length - 1) / 2] ?? null;
};
const message = (h: Harness): HTMLElement => {
  const m = h.element.querySelector<HTMLElement>('.sc-fin-dl__message');
  if (m === null) throw new Error('no message');
  return m;
};
const centerButton = (h: Harness): HTMLButtonElement => {
  const b = h.element.querySelector<HTMLButtonElement>('.sc-fin-dl__center');
  if (b === null) throw new Error('no center');
  return b;
};
/** Gives the root a laid-out height and fires the resize observer. */
const resized = (h: Harness, height: number): void => {
  Object.defineProperty(rootOf(h), 'clientHeight', { configurable: true, get: () => height });
  for (const o of observers) o.cb();
};
const key = (h: Harness, k: string): KeyboardEvent => {
  const event = new KeyboardEvent('keydown', { key: k, cancelable: true, bubbles: true });
  rootOf(h).dispatchEvent(event);
  return event;
};
const wheel = (h: Harness, init: WheelEventInit): WheelEvent => {
  const event = new WheelEvent('wheel', { cancelable: true, bubbles: true, ...init });
  rootOf(h).dispatchEvent(event);
  return event;
};
const mounted = (h: Harness): void => {
  depthLadderMount()(h.element, h.ctx);
  runFrames();
};

describe('finance.depth-ladder: states', () => {
  it('the four states, with literal texts, shown and hidden with display', () => {
    const h = harness();
    mounted(h);
    expect(stateOf(h)).toBe('empty');
    expect(message(h).textContent).toBe(EMPTY_TEXT);
    expect(message(h).style.display).toBe('');
    expect(h.element.querySelector<HTMLElement>('.sc-fin-dl__table')?.style.display).toBe('none');

    h.rows.push(...book());
    h.change();
    runFrames();
    expect(stateOf(h)).toBe('book');
    expect(message(h).style.display).toBe('none');
    expect(h.element.querySelector<HTMLElement>('.sc-fin-dl__table')?.style.display).toBe('');

    h.rows.push(...book({ symbol: 'Y' }));
    h.change();
    runFrames();
    expect(stateOf(h)).toBe('select');
    expect(message(h).textContent).toBe(SELECT_TEXT);

    h.rows.splice(0, h.rows.length, ...book(), row({ symbol: 'X', price: '1e5', bidSize: 0 }));
    h.change();
    runFrames();
    expect(stateOf(h)).toBe('unplottable');
    expect(message(h).textContent).toBe(UNPLOTTABLE_TEXT);
  });

  it('a float feed with noise is unplottable, with the remedy named', () => {
    const h = harness();
    h.rows.push(
      row({ symbol: 'X', price: 100.02000000000001, bidSize: 0, askSize: 1 }),
      row({ symbol: 'X', price: 100.01, bidSize: 0, askSize: 1 }),
      row({ symbol: 'X', price: 100, bidSize: 1, askSize: 0 })
    );
    mounted(h);
    expect(stateOf(h)).toBe('unplottable');
    expect(message(h).textContent).toBe(SPAN_TEXT);
  });

  it("draws with the SUBSCRIPTION's total: a whole-looking book with a larger total is select", () => {
    const h = harness();
    h.rows.push(...book());
    h.total.value = h.rows.length + 1;
    mounted(h);
    expect(stateOf(h)).toBe('select');
    expect(message(h).textContent).toBe(SELECT_TEXT);
  });
});

describe('finance.depth-ladder: the ladder', () => {
  it('rows at the tick, centered on the last; sizes, volume, best and last', () => {
    const h = harness({ options: { levels: 7 } });
    h.rows.push(...book());
    mounted(h);
    expect(prices(h)).toEqual(['100.04', '100.03', '100.02', '100.01', '100.00', '99.99', '99.98']);
    expect(middle(h)).toBe('100.01');
    expect(col(h, 'price')).toEqual(prices(h));
    expect(col(h, 'ask')).toEqual(['40', '30', '20', '10', '', '', '']);
    expect(col(h, 'bid')).toEqual(['', '', '', '', '100', '200', '300']);
    expect(col(h, 'volume')).toEqual(['7', '7', '7', '7', '7', '7', '7']);
    const marked = (attr: string): (string | null)[] =>
      rowsOf(h)
        .filter((r) => r.hasAttribute(attr))
        .map((r) => r.getAttribute('data-price'));
    expect(marked('data-best-bid')).toEqual(['100.00']);
    expect(marked('data-best-ask')).toEqual(['100.01']);
    expect(marked('data-last')).toEqual(['100.01']);
    expect(h.element.querySelector('.sc-fin-dl__caption')?.textContent).toBe(
      'tick 0.01 (derived) · Depth ladder for X'
    );
    expect(rootOf(h).getAttribute('aria-label')).toBe('Depth ladder for X');
    expect(h.element.querySelector('table')?.getAttribute('aria-labelledby')).toBe(
      h.element.querySelector('.sc-fin-dl__caption')?.id
    );
  });

  it('a given tick that does not divide the prices sums the sizes, and says so in the caption', () => {
    const h = harness({ options: { levels: 5, tickSize: '0.05' } });
    h.rows.push(...book());
    mounted(h);
    expect(h.element.querySelector('.sc-fin-dl__caption')?.textContent).toBe(
      'tick 0.05 · Depth ladder for X'
    );
    expect(middle(h)).toBe('100.00'); // 100.01 floors onto the 0.05 grid
    expect(cellAt(h, '100.00', 'ask')).toBe('100'); // 10 + 20 + 30 + 40
    expect(cellAt(h, '100.00', 'bid')).toBe('100');
    expect(cellAt(h, '99.95', 'bid')).toBe(new Intl.NumberFormat().format(1400)); // 200 … 500
    expect(cellAt(h, '100.05', 'ask')).toBe('50');
  });

  it('an invalid tickSize derives the tick, and the caption names it', () => {
    const h = harness({ options: { tickSize: 'abc' } });
    h.rows.push(...book());
    mounted(h);
    expect(h.element.querySelector('.sc-fin-dl__caption')?.textContent).toBe(
      'tick 0.01 (derived: tickSize is not a positive decimal) · Depth ladder for X'
    );
  });

  it('the volume column only when bound and on', () => {
    const off = harness({ options: { volumeColumn: false } });
    off.rows.push(...book());
    mounted(off);
    expect(off.element.querySelectorAll('.sc-fin-dl__volume')).toHaveLength(0);
    const unbound = harness({ bound: ['symbol', 'price', 'bidSize', 'askSize'] });
    unbound.rows.push(...book());
    mounted(unbound);
    expect(unbound.element.querySelectorAll('.sc-fin-dl__volume')).toHaveLength(0);
    expect([...unbound.element.querySelectorAll('th')].map((t) => t.textContent)).toEqual([
      'Bid',
      'Price',
      'Ask',
    ]);
  });

  it('values reach the page as TEXT, never markup', () => {
    const h = harness();
    const hostile = '<img src=x onerror=alert(1)>';
    h.rows.push(...book({ symbol: hostile }));
    mounted(h);
    expect(stateOf(h)).toBe('book');
    expect(h.element.querySelector('img')).toBeNull();
    expect(h.element.querySelector('.sc-fin-dl__caption')?.textContent).toContain(hostile);
  });

  it('a group, focusable, with no aria-live region', () => {
    const h = harness();
    mounted(h);
    expect(rootOf(h).getAttribute('role')).toBe('group');
    expect(rootOf(h).tabIndex).toBe(0);
    expect(h.element.querySelector('[aria-live]')).toBeNull();
  });
});

describe('finance.depth-ladder: layout', () => {
  it('n from the root height less the bar and the header, odd, capped; re-derived on resize and theme', () => {
    const h = harness();
    h.tokens.set('--sc-row-height', '28px');
    h.rows.push(...book({ asks: 20, bids: 20 }));
    mounted(h);
    expect(rowsOf(h)).toHaveLength(25); // no measurable height: levels
    resized(h, BAR_HEIGHT + 28 + 7 * 28);
    runFrames();
    expect(rowsOf(h)).toHaveLength(7);
    expect(rootOf(h).style.getPropertyValue('--sc-fin-dl-row')).toBe('28px');
    resized(h, BAR_HEIGHT + 28 + 8 * 28 + 27);
    runFrames();
    expect(rowsOf(h)).toHaveLength(7); // 8 fit: odd takes one fewer
    resized(h, BAR_HEIGHT + 28 + 2 * 28);
    runFrames();
    expect(rowsOf(h)).toHaveLength(1); // never clipped, at least 1
    resized(h, 10_000);
    runFrames();
    expect(rowsOf(h)).toHaveLength(25); // capped by levels
    // A density change resizes nothing: the theme change re-reads the row height.
    resized(h, BAR_HEIGHT + 28 + 7 * 28);
    runFrames();
    h.tokens.set('--sc-row-height', '20px');
    h.themeChanged();
    runFrames();
    expect(rowsOf(h)).toHaveLength(9); // floor((24 + 28 + 196 - 24 - 20) / 20) = 10 → 9
  });

  it('the row height token is read through a guard', () => {
    const theme = (v: string | undefined) => ({
      theme: { token: () => v, echarts: () => ({}), onChange: () => () => undefined },
    });
    expect(rowHeightOf(theme('34px'))).toBe(34);
    expect(rowHeightOf(theme(undefined))).toBe(20);
    expect(rowHeightOf(theme('0px'))).toBe(20);
    expect(rowHeightOf(theme('2em'))).toBe(20);
    expect(rowHeightOf(theme('-5px'))).toBe(20);
  });
});

describe('finance.depth-ladder: scrolling and centering', () => {
  it('arrows and Page keys move the anchor (Page by n − 1), with preventDefault, and suspend', () => {
    const h = harness({ options: { levels: 7 } });
    h.rows.push(...book());
    mounted(h);
    expect(centerButton(h).style.display).toBe('none');
    expect(key(h, 'ArrowUp').defaultPrevented).toBe(true);
    runFrames();
    expect(middle(h)).toBe('100.02');
    key(h, 'PageDown');
    runFrames();
    expect(middle(h)).toBe('99.96');
    key(h, 'ArrowDown');
    runFrames();
    expect(middle(h)).toBe('99.95');
    expect(key(h, 'a').defaultPrevented).toBe(false);
    // Suspended: the focus moving does not recenter, and Center shows.
    expect(centerButton(h).style.display).toBe('');
    h.rows.splice(0, h.rows.length, ...book({ last: '100.05' }));
    h.change();
    runFrames();
    expect(middle(h)).toBe('99.95');
  });

  it('Center moves the anchor to the focus, resumes, hides itself and moves focus to the root', () => {
    const h = harness({ options: { levels: 7 } });
    h.rows.push(...book());
    mounted(h);
    key(h, 'PageUp');
    runFrames();
    expect(middle(h)).toBe('100.07');
    centerButton(h).focus();
    centerButton(h).click();
    runFrames();
    expect(middle(h)).toBe('100.01');
    expect(centerButton(h).style.display).toBe('none');
    expect(document.activeElement).toBe(rootOf(h));
    h.rows.splice(0, h.rows.length, ...book({ last: '100.05' }));
    h.change();
    runFrames();
    expect(middle(h)).toBe('100.05'); // auto-center resumed: the focus left the band (±1)
  });

  it('with auto-center off, Center is always shown and the anchor holds', () => {
    const h = harness({ options: { levels: 7, autoCenter: false } });
    h.rows.push(...book());
    mounted(h);
    expect(centerButton(h).style.display).toBe('');
    h.rows.splice(0, h.rows.length, ...book({ last: '100.05' }));
    h.change();
    runFrames();
    expect(middle(h)).toBe('100.01');
  });

  it('the wheel accumulates by row height, up for a negative deltaY; Ctrl+wheel is left alone', () => {
    const h = harness({ options: { levels: 7 } });
    h.rows.push(...book());
    mounted(h);
    const small = wheel(h, { deltaY: -10 });
    expect(small.defaultPrevented).toBe(true);
    runFrames();
    expect(middle(h)).toBe('100.01'); // half a row: no move yet
    wheel(h, { deltaY: -10 });
    runFrames();
    expect(middle(h)).toBe('100.02');
    wheel(h, { deltaY: 1, deltaMode: 1 }); // one line down
    runFrames();
    expect(middle(h)).toBe('100.01');
    const zoom = wheel(h, { deltaY: -200, ctrlKey: true });
    expect(zoom.defaultPrevented).toBe(false);
    runFrames();
    expect(middle(h)).toBe('100.01');
  });

  it('outside the book state, scrolling and keys do nothing (not even preventDefault)', () => {
    const h = harness();
    mounted(h);
    expect(wheel(h, { deltaY: -100 }).defaultPrevented).toBe(false);
    expect(key(h, 'ArrowUp').defaultPrevented).toBe(false);
    expect(frames).toHaveLength(0);
  });

  it('a resync through an empty frame keeps the anchor and the suspension; a link change resets', () => {
    const h = harness({ options: { levels: 7 } });
    h.rows.push(...book());
    mounted(h);
    key(h, 'PageUp');
    runFrames();
    const all = h.rows.splice(0);
    h.change();
    runFrames();
    expect(stateOf(h)).toBe('empty');
    h.rows.push(...all);
    h.change();
    runFrames();
    expect(middle(h)).toBe('100.07');
    h.rows.splice(0, h.rows.length, ...book({ symbol: 'Y' }));
    h.change();
    runFrames();
    expect(middle(h)).toBe('100.01');
    expect(centerButton(h).style.display).toBe('none');
  });
});

describe('finance.depth-ladder: the running grid restarts on a link change', () => {
  it('two symbols with different spacings: Y derives its own 0.05 tick', () => {
    const h = harness({ options: { levels: 5 } });
    h.rows.push(...book());
    mounted(h);
    const y = (price: string, bid: number, ask: number, last = false): SlotRow =>
      row({ symbol: 'Y', price, bidSize: bid, askSize: ask, last });
    h.rows.splice(
      0,
      h.rows.length,
      y('50.10', 0, 1),
      y('50.05', 0, 1, true),
      y('50.00', 1, 0),
      y('49.95', 1, 0)
    );
    h.change();
    runFrames();
    expect(h.element.querySelector('.sc-fin-dl__caption')?.textContent).toBe(
      'tick 0.05 (derived) · Depth ladder for Y'
    );
    expect(prices(h)).toEqual(['50.15', '50.10', '50.05', '50.00', '49.95']);
  });
});

describe('finance.depth-ladder: updated in place', () => {
  const observe = (h: Harness): (() => MutationRecord[]) => {
    const records: MutationRecord[] = [];
    const observer = new MutationObserver((r) => records.push(...r));
    observer.observe(h.element, {
      subtree: true,
      childList: true,
      attributes: true,
      characterData: true,
    });
    return () => {
      records.push(...observer.takeRecords());
      observer.disconnect();
      return records.filter((r) => r.attributeName !== 'data-sc-paints');
    };
  };

  it('unchanged data makes no mutation but the paint counter; one changed size makes one', () => {
    const h = harness();
    h.rows.push(...book());
    mounted(h);
    let done = observe(h);
    h.change();
    runFrames();
    expect(done()).toEqual([]);
    done = observe(h);
    h.rows.splice(
      0,
      1,
      row({ symbol: 'X', price: '100.05', bidSize: 0, askSize: 999, volume: 7, last: false })
    );
    h.change();
    runFrames();
    expect(done()).toHaveLength(1);
  });

  it('several changes in a frame make one paint', () => {
    const h = harness();
    h.rows.push(...book());
    mounted(h);
    const before = Number(h.element.dataset['scPaints']);
    h.change();
    h.change();
    h.themeChanged();
    runFrames();
    expect(Number(h.element.dataset['scPaints'])).toBe(before + 1);
  });

  it('a one-tick scroll at 101 rows makes at most 5 × 101 + 12 records', () => {
    const h = harness({ options: { levels: 101 } });
    h.rows.push(...book({ asks: 52, bids: 52 }));
    mounted(h);
    expect(rowsOf(h)).toHaveLength(101);
    const done = observe(h);
    key(h, 'ArrowUp');
    runFrames();
    const records = done();
    // It did scroll: every row's price moved.
    expect(records.filter((r) => r.attributeName === 'data-price')).toHaveLength(101);
    expect(records.length).toBeLessThanOrEqual(5 * 101 + 12);
  });
});

describe('finance.depth-ladder: options, colours, lifecycle', () => {
  it('each option is read through a guard', () => {
    expect(ladderOptions({})).toEqual({
      levels: 25,
      tick: undefined,
      invalidTick: false,
      autoCenter: true,
      volumeColumn: true,
    });
    expect(ladderOptions({ levels: 3 }).levels).toBe(5);
    expect(ladderOptions({ levels: 500 }).levels).toBe(101);
    expect(ladderOptions({ levels: 7.5 }).levels).toBe(25);
    expect(ladderOptions({ levels: '7' }).levels).toBe(25);
    expect(ladderOptions({ tickSize: `0.${'0'.repeat(61)}1` }).tick).toBeDefined(); // 64 chars
    const long = ladderOptions({ tickSize: `0.${'0'.repeat(62)}1` }); // 65
    expect(long.tick).toBeUndefined();
    expect(long.invalidTick).toBe(true);
    expect(ladderOptions({ tickSize: '-0.05' }).invalidTick).toBe(true);
    expect(ladderOptions({ tickSize: 0.05 })).toMatchObject({
      tick: undefined,
      invalidTick: false,
    });
    expect(ladderOptions({ autoCenter: 'no', volumeColumn: 0 })).toMatchObject({
      autoCenter: true,
      volumeColumn: true,
    });
  });

  it('colours: a setting, else a theme token; a hostile setting falls back; a change repaints', () => {
    vi.stubGlobal('CSS', { supports: (_p: string, v: string) => /^#[0-9a-f]{6}$/.test(v) });
    const h = harness();
    h.rows.push(...book());
    mounted(h);
    expect(rootOf(h).style.getPropertyValue('--sc-fin-dl-bid')).toBe('#00aa00');
    expect(rootOf(h).style.getPropertyValue('--sc-fin-dl-ask')).toBe('#aa0000');
    h.settings.set(BID_COLOR, '#123456');
    h.settings.set(ASK_COLOR, 'red;background:url(x)');
    h.settingChanged(BID_COLOR);
    runFrames();
    expect(rootOf(h).style.getPropertyValue('--sc-fin-dl-bid')).toBe('#123456');
    expect(rootOf(h).style.getPropertyValue('--sc-fin-dl-ask')).toBe('#aa0000');
  });

  it('a hidden panel does not paint, and catches up when shown', () => {
    const h = harness({ visible: false });
    h.rows.push(...book());
    mounted(h);
    expect(h.element.dataset['scPaints']).toBeUndefined();
    h.setVisible(true);
    runFrames();
    expect(stateOf(h)).toBe('book');
  });

  it('a series feed is a contract defect, reported', () => {
    const h = harness({ mode: 'series' });
    depthLadderMount()(h.element, h.ctx);
    expect(h.problems.map((p) => p.title)).toEqual(['A depth ladder needs a rows feed.']);
  });

  it('a paint that throws is reported once, and never painted again', () => {
    const h = harness();
    h.rows.push(...book());
    h.failRows.value = true;
    mounted(h);
    h.change();
    runFrames();
    expect(h.problems).toHaveLength(1);
    expect(h.problems[0]?.detail).toBe('feed broke');
  });

  it('dispose removes the DOM, every listener, the observer and a queued frame; later events do nothing', () => {
    const h = harness();
    h.rows.push(...book());
    const view = depthLadderMount()(h.element, h.ctx);
    runFrames();
    const root = rootOf(h);
    expect(h.listeners()).toBe(5);
    const cancelled: number[] = [];
    vi.stubGlobal('cancelAnimationFrame', (id: number) => {
      cancelled.push(id);
    });
    h.change();
    view.dispose();
    expect(cancelled).toEqual([1]);
    expect(h.listeners()).toBe(0);
    expect(observers[0]?.disconnected).toBe(true);
    expect(root.isConnected).toBe(false);
    frames = [];
    const wheelEvent = new WheelEvent('wheel', { deltaY: -100, cancelable: true });
    root.dispatchEvent(wheelEvent);
    const keyEvent = new KeyboardEvent('keydown', { key: 'ArrowUp', cancelable: true });
    root.dispatchEvent(keyEvent);
    expect(wheelEvent.defaultPrevented).toBe(false);
    expect(keyEvent.defaultPrevented).toBe(false);
    expect(frames).toHaveLength(0);
  });

  it('dispose removes every DOM listener it added', () => {
    const added: unknown[] = [];
    const removed: unknown[] = [];
    const add = vi.spyOn(HTMLElement.prototype, 'addEventListener');
    const remove = vi.spyOn(HTMLElement.prototype, 'removeEventListener');
    add.mockImplementation(function (this: HTMLElement, type: string, fn: unknown) {
      added.push([this.className, type, fn]);
    });
    remove.mockImplementation(function (this: HTMLElement, type: string, fn: unknown) {
      removed.push([this.className, type, fn]);
    });
    try {
      const h = harness();
      depthLadderMount()(h.element, h.ctx).dispose();
      expect(added).toHaveLength(3);
      expect(removed).toEqual(added);
    } finally {
      add.mockRestore();
      remove.mockRestore();
    }
  });
});

describe('finance.depth-ladder: read-only by construction', () => {
  it('at runtime, every listener the mount adds is on the root or the Center button', () => {
    const receivers: EventTarget[] = [];
    const spy = vi.spyOn(EventTarget.prototype, 'addEventListener');
    spy.mockImplementation(function (this: EventTarget) {
      receivers.push(this);
    });
    try {
      const h = harness();
      h.rows.push(...book());
      depthLadderMount()(h.element, h.ctx);
      runFrames();
      expect(receivers).toHaveLength(3);
      for (const r of receivers) {
        expect([rootOf(h), centerButton(h)]).toContain(r);
      }
    } finally {
      spy.mockRestore();
    }
  });

  it('the only mount call passes the narrowed context', () => {
    const source = readFileSync(join(import.meta.dirname, 'depth-ladder.ts'), 'utf8');
    expect(source.match(/\bmount\(element, /g)).toEqual(['mount(element, ']);
    expect(source).toContain('return (element, ctx) => mount(element, narrowContext(ctx));');
    expect(source).toMatch(/function mount\(\s*element: HTMLElement,\s*ctx: ReadOnlyContext/);
  });

  it('no module of the ladder names ctx.selection or reaches ctx otherwise; listeners on its own nodes', () => {
    const files = [
      'depth-ladder.ts',
      'ladder-model.ts',
      'exact.ts',
      'read-only-context.ts',
      'order-book-model.ts',
      'side-colors.ts',
      'book-state.ts',
      'decimal.ts',
    ];
    const local = /from '\.\/([a-z-]+)\.js'/g;
    for (const file of files) {
      const source = readFileSync(join(import.meta.dirname, file), 'utf8')
        .replace(/\/\*[\s\S]*?\*\//g, '')
        .replace(/\/\/.*$/gm, '');
      for (const [, imported] of source.matchAll(local)) {
        expect(files, `${file} imports ${String(imported)}`).toContain(`${String(imported)}.ts`);
      }
      for (const banned of [
        /selection/,
        /getZr/,
        /\.on\(/,
        /\bctx\s*\[/,
        /\.\.\.\s*ctx\b/,
        /}\s*=\s*ctx\b/,
        /\bctx\s+as\b/,
        /\b(?:window|document|globalThis|self|top|parent)\s*\.\s*addEventListener/,
      ]) {
        expect(banned.test(source), `${file} matches ${String(banned)}`).toBe(false);
      }
      // Every listener is on the panel's own nodes: EVERY occurrence is `root.` or `center.` (a bare
      // call registers on window; `root.getRootNode().` or `ownerDocument.` reach the document), and
      // no `on<event> =` property handler (review of !489).
      const occurrences = source.match(/(?:add|remove)EventListener/g)?.length ?? 0;
      const own = source.match(/\b(?:root|center)\.(?:add|remove)EventListener/g)?.length ?? 0;
      expect(own, `${file}: listeners not on root or center`).toBe(occurrences);
      expect(/\.on[a-z]+\s*=[^=]/.test(source), `${file}: an on<event> handler`).toBe(false);
    }
  });
});

describe('finance.depth-ladder: review of !489', () => {
  const floatBook = (symbol: string, extra: SlotRow[] = []): SlotRow[] => [
    ...extra,
    row({ symbol, price: 100.01, bidSize: 0, askSize: 1, last: true }),
    row({ symbol, price: 100, bidSize: 1, askSize: 0 }),
  ];

  it('a span refinement is KEPT until a link change: book, noisy, clean stays unplottable', () => {
    const h = harness();
    h.rows.push(...floatBook('X'));
    mounted(h);
    expect(stateOf(h)).toBe('book');
    h.rows.splice(
      0,
      h.rows.length,
      ...floatBook('X', [row({ symbol: 'X', price: 100.02000000000001, bidSize: 0, askSize: 1 })])
    );
    h.change();
    runFrames();
    expect(message(h).textContent).toBe(SPAN_TEXT);
    h.rows.splice(0, h.rows.length, ...floatBook('X'));
    h.change();
    runFrames();
    expect(stateOf(h)).toBe('unplottable'); // no flicker back
    h.rows.splice(0, h.rows.length, ...floatBook('Y'));
    h.change();
    runFrames();
    expect(stateOf(h)).toBe('book'); // a link change restarts the grid
    expect(middle(h)).toBe('100.01');
  });

  it('a link change INTO a noisy book: the next clean book of that symbol stays unplottable', () => {
    const h = harness();
    h.rows.push(...floatBook('X'));
    mounted(h);
    h.rows.splice(
      0,
      h.rows.length,
      ...floatBook('Y', [row({ symbol: 'Y', price: 100.02000000000001, bidSize: 0, askSize: 1 })])
    );
    h.change();
    runFrames();
    expect(message(h).textContent).toBe(SPAN_TEXT);
    h.rows.splice(0, h.rows.length, ...floatBook('Y'));
    h.change();
    runFrames();
    expect(stateOf(h)).toBe('unplottable');
  });

  it('a link change into a span book drops the old anchor and suspension', () => {
    const h = harness({ options: { levels: 7 } });
    h.rows.push(...book());
    mounted(h);
    key(h, 'PageUp');
    runFrames();
    expect(middle(h)).toBe('100.07');
    const y = (price: string, bid: number, ask: number, last = false): SlotRow =>
      row({ symbol: 'Y', price, bidSize: bid, askSize: ask, last });
    h.rows.splice(0, h.rows.length, y('50.20', 0, 1), y('50.10', 0, 1), y('50.0000001', 1, 0));
    h.change();
    runFrames();
    expect(message(h).textContent).toBe(SPAN_TEXT);
    h.rows.splice(0, h.rows.length, y('50.05', 0, 1, true), y('50.00', 1, 0));
    h.change();
    runFrames();
    expect(middle(h)).toBe('50.0500000'); // Y's focus on the kept fine grid, not X's 100.07
    expect(centerButton(h).style.display).toBe('none');
  });

  it('layout wiring at a MEASURED n (5 of 25 levels, 28 px rows): band, Page and wheel use n and the row height', () => {
    const h = harness();
    h.tokens.set('--sc-row-height', '28px');
    h.rows.push(...book({ asks: 10, bids: 10 }));
    mounted(h);
    resized(h, BAR_HEIGHT + 28 + 5 * 28);
    runFrames();
    expect(observers[0]?.targets).toEqual([rootOf(h)]);
    expect(rowsOf(h)).toHaveLength(5);
    expect(middle(h)).toBe('100.01');
    // The band for n = 5 is ±1 (for 25 levels it would be ±6): a 2-tick move of the last jumps.
    h.rows.splice(0, h.rows.length, ...book({ asks: 10, bids: 10, last: '100.03' }));
    h.change();
    runFrames();
    expect(middle(h)).toBe('100.03');
    key(h, 'PageDown'); // n − 1 = 4, not levels − 1
    runFrames();
    expect(middle(h)).toBe('99.99');
    key(h, 'PageUp'); // and back up by 4
    runFrames();
    expect(middle(h)).toBe('100.03');
    key(h, 'PageDown');
    runFrames();
    expect(middle(h)).toBe('99.99');
    wheel(h, { deltaY: -20 }); // under one 28 px row: no move
    runFrames();
    expect(middle(h)).toBe('99.99');
    wheel(h, { deltaY: -8 }); // 28 px accumulated: one tick
    runFrames();
    expect(middle(h)).toBe('100.00');
  });

  it('a laid-out root too short for the bar and header shows 1 row, not levels', () => {
    const h = harness();
    h.rows.push(...book());
    mounted(h);
    resized(h, 40);
    runFrames();
    expect(rowsOf(h)).toHaveLength(1);
  });

  it('a resync through a SELECT or an UNPLOTTABLE frame keeps the anchor and the suspension', () => {
    for (const between of [
      book().filter((r) => r.get('askSize') === 0), // one-sided: select
      [...book(), row({ symbol: 'X', price: '1e5', bidSize: 0, askSize: 1 })], // unplottable
    ]) {
      const h = harness({ options: { levels: 7 } });
      h.rows.push(...book());
      mounted(h);
      key(h, 'PageUp');
      runFrames();
      h.rows.splice(0, h.rows.length, ...between);
      h.change();
      runFrames();
      expect(stateOf(h)).not.toBe('book');
      h.rows.splice(0, h.rows.length, ...book());
      h.change();
      runFrames();
      expect(middle(h)).toBe('100.07');
      expect(centerButton(h).style.display).toBe('');
      h.element.remove();
    }
  });

  it("keys from the Center button are not the ladder's; Center resets the wheel remainder", () => {
    const h = harness({ options: { levels: 7 } });
    h.rows.push(...book());
    mounted(h);
    key(h, 'ArrowUp');
    runFrames();
    const fromButton = new KeyboardEvent('keydown', {
      key: 'ArrowUp',
      cancelable: true,
      bubbles: true,
    });
    centerButton(h).dispatchEvent(fromButton);
    expect(fromButton.defaultPrevented).toBe(false);
    runFrames();
    expect(middle(h)).toBe('100.02');
    wheel(h, { deltaY: -10 }); // half a row pending
    centerButton(h).click();
    runFrames();
    wheel(h, { deltaY: -10 }); // would complete a row had Center kept the remainder
    runFrames();
    expect(middle(h)).toBe('100.01');
  });

  it('a horizontal swipe (deltaY 0) is left alone', () => {
    const h = harness();
    h.rows.push(...book());
    mounted(h);
    expect(wheel(h, { deltaX: 50, deltaY: 0 }).defaultPrevented).toBe(false);
  });

  it('with auto-center off, Center keeps focus on itself (it does not hide)', () => {
    const h = harness({ options: { levels: 7, autoCenter: false } });
    h.rows.push(...book());
    mounted(h);
    centerButton(h).focus();
    centerButton(h).click();
    expect(document.activeElement).toBe(centerButton(h));
  });
});
