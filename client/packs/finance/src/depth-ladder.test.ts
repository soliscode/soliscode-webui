import { readFileSync } from 'node:fs';
import { join } from 'node:path';

import type {
  CommandOutcome,
  IntentValue,
  PanelContext2,
  PanelProblem,
  SlotRow,
  SlotValue,
} from '@soliscode/panel-sdk';
import type { SettingsAccessor } from '@soliscode/settings';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { EMPTY_TEXT, SELECT_TEXT } from './book-state.js';
import {
  ASK_COLOR,
  BAR_HEIGHT,
  BID_COLOR,
  DISARMED_TEXT,
  MOVED_TEXT,
  PAUSED_TEXT,
  QUANTITY_TEXT,
  RELAY_GUARD_MS,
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

interface Sent {
  readonly intent: string;
  readonly params: Readonly<Record<string, IntentValue>>;
}

interface Harness {
  ctx: PanelContext2;
  /** Every `ctx.commands.send`, in order. */
  sent: Sent[];
  /** Settles the oldest pending send with `outcome`. */
  settle(outcome: CommandOutcome): Promise<void>;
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
    /** The intents the application maps (default none: a read-only ladder). */
    mapped?: readonly ('buy' | 'sell')[];
  } = {}
): Harness {
  const sent: Sent[] = [];
  const pending: ((o: CommandOutcome) => void)[] = [];
  const mapped = new Set(opts.mapped ?? []);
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
  const ctx: PanelContext2 = {
    commands: {
      available: (intent) => mapped.has(intent as 'buy' | 'sell'),
      send: (intent, params) => {
        sent.push({ intent, params: { ...params } });
        return new Promise<CommandOutcome>((resolve) => pending.push(resolve));
      },
    },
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
    sent,
    settle: async (outcome) => {
      pending.shift()?.(outcome);
      await Promise.resolve();
      await Promise.resolve();
    },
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
      quantity: '',
    });
    expect(ladderOptions({ levels: 3 }).levels).toBe(5);
    // #299: the quantity field's start, a positive plain decimal of at most 64 characters, else empty.
    expect(ladderOptions({ quantity: '2.5' }).quantity).toBe('2.5');
    for (const bad of ['0', '-1', '1e3', ' 1', 2, `1${'0'.repeat(64)}`]) {
      expect(ladderOptions({ quantity: bad }).quantity, String(bad)).toBe('');
    }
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
      // wheel, keydown, pointerenter, pointerleave, pointercancel on the root; click on Center.
      expect(added).toHaveLength(6);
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
      expect(receivers).toHaveLength(6);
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
    // The narrowed context, plus contract 2's commands: nothing else of the shell's context (#299).
    expect(source).toContain(
      'return (element, ctx) => mount(element, narrowContext(ctx), ctx.commands);'
    );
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
      // Every listener is on the panel's own nodes: EVERY occurrence is `root.`, `center.` or `body.`
      // (the rows; a bare call registers on window; `root.getRootNode().` or `ownerDocument.` reach
      // the document), and no `on<event> =` property handler (review of !489).
      const occurrences = source.match(/(?:add|remove)EventListener/g)?.length ?? 0;
      const own = source.match(/\b(?:root|center|body)\.(?:add|remove)EventListener/g)?.length ?? 0;
      expect(own, `${file}: listeners not on root, center or body`).toBe(occurrences);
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

describe('finance.depth-ladder: click to trade (#299)', () => {
  let clock = 0;
  beforeEach(() => {
    clock = 0;
    vi.spyOn(performance, 'now').mockImplementation(() => clock);
  });
  afterEach(() => {
    vi.restoreAllMocks();
  });

  /** Mounted, painted, and past the backstop's window after the first paint. */
  const trading = (
    mapped: readonly ('buy' | 'sell')[] = ['buy', 'sell'],
    options: Record<string, unknown> = { quantity: '1' }
  ): Harness => {
    const h = harness({ mapped, options });
    h.rows.push(...book());
    mounted(h);
    clock += RELAY_GUARD_MS + 1;
    return h;
  };
  const cell = (h: Harness, price: string, name: string): HTMLElement => {
    const c = rowsOf(h)
      .find((r) => r.getAttribute('data-price') === price)
      ?.querySelector<HTMLElement>(`.sc-fin-dl__${name}`);
    if (c === undefined || c === null) throw new Error(`no ${name} at ${price}`);
    return c;
  };
  const press = (target: Element, init: PointerEventInit = {}): void => {
    target.dispatchEvent(
      new PointerEvent('pointerdown', { bubbles: true, button: 0, isPrimary: true, ...init })
    );
  };
  const click = (target: Element, init: MouseEventInit = {}): void => {
    target.dispatchEvent(new MouseEvent('click', { bubbles: true, button: 0, detail: 1, ...init }));
  };
  const release = (target: Element, init: PointerEventInit = {}): void => {
    target.dispatchEvent(
      new PointerEvent('pointerup', { bubbles: true, button: 0, isPrimary: true, ...init })
    );
  };
  /** A mouse's sequence: press, release, click (the pointer stays over the ladder). */
  const tap = (target: Element): void => {
    press(target);
    release(target);
    click(target);
  };
  const statusOf = (h: Harness): string | null | undefined =>
    h.element.querySelector('.sc-fin-dl__status')?.textContent;
  const enter = (h: Harness): void => {
    rootOf(h).dispatchEvent(new PointerEvent('pointerenter'));
  };
  const leave = (h: Harness): void => {
    rootOf(h).dispatchEvent(new PointerEvent('pointerleave'));
    runFrames();
  };
  const qty = (h: Harness): HTMLInputElement => {
    const q = h.element.querySelector<HTMLInputElement>('.sc-fin-dl__qty');
    if (q === null) throw new Error('no quantity field');
    return q;
  };

  it('a bid click sends buy and an ask click sell, with the painted price, symbol and quantity', () => {
    const h = trading();
    tap(cell(h, '100.00', 'bid'));
    tap(cell(h, '100.03', 'ask'));
    expect(h.sent).toEqual([
      { intent: 'buy', params: { symbol: 'X', price: '100.00', quantity: '1' } },
      { intent: 'sell', params: { symbol: 'X', price: '100.03', quantity: '1' } },
    ]);
    expect(statusOf(h)).toBe('Sell 1 @ 100.03: sending');
    expect(rootOf(h).getAttribute('data-outcome')).toBe('sending');
  });

  it('any price shown trades, with or without size there, and the field is trimmed', () => {
    const h = trading();
    qty(h).value = ' 2.5 ';
    tap(cell(h, '100.05', 'bid')); // a buy above the best ask is the application's to judge
    expect(h.sent[0]).toEqual({
      intent: 'buy',
      params: { symbol: 'X', price: '100.05', quantity: '2.5' },
    });
  });

  it('the status line follows the outcome, as text; a late older outcome does not overwrite it', async () => {
    const h = trading();
    tap(cell(h, '100.00', 'bid'));
    await h.settle({ status: 'done' });
    expect(statusOf(h)).toBe('Buy 1 @ 100.00: done');
    expect(rootOf(h).getAttribute('data-outcome')).toBe('done');
    tap(cell(h, '100.00', 'bid'));
    await h.settle({ status: 'refused', message: '<b>order rejected</b>' });
    expect(statusOf(h)).toBe('Buy 1 @ 100.00: refused: <b>order rejected</b>');
    expect(h.element.querySelector('.sc-fin-dl__status b')).toBeNull();
    tap(cell(h, '100.00', 'bid')); // older
    tap(cell(h, '100.01', 'bid')); // newer
    await h.settle({ status: 'unknown', message: 'Check the blotter.' }); // the older settles first
    expect(statusOf(h)).toBe('Buy 1 @ 100.01: sending');
    await h.settle({ status: 'not-sent', message: 'stale' });
    expect(statusOf(h)).toBe('Buy 1 @ 100.01: not sent: stale');
  });

  it('nothing is sent for a non-trading gesture or cell', () => {
    const h = trading();
    for (const name of ['price', 'volume']) tap(cell(h, '100.00', name));
    const bid = cell(h, '100.00', 'bid');
    press(bid, { button: 2 });
    release(bid, { button: 2 });
    click(bid, { button: 2 });
    for (const mod of ['ctrlKey', 'metaKey', 'altKey', 'shiftKey'] as const) {
      press(bid);
      release(bid);
      click(bid, { [mod]: true });
    }
    press(bid);
    release(bid);
    click(bid, { detail: 2 }); // the second click of a double click
    expect(h.sent).toEqual([]);
  });

  it('an invalid quantity sends nothing and says so', () => {
    const h = trading();
    for (const bad of ['', '0', '-1', '1e3', 'abc']) {
      qty(h).value = bad;
      tap(cell(h, '100.00', 'bid'));
      expect(statusOf(h), bad).toBe(QUANTITY_TEXT);
    }
    expect(h.sent).toEqual([]);
  });

  it('a press and a release on different cells, or with no press, send nothing', () => {
    const h = trading();
    press(cell(h, '100.00', 'bid'));
    release(cell(h, '99.99', 'bid'));
    click(cell(h, '99.99', 'bid'));
    expect(statusOf(h)).toBe(MOVED_TEXT);
    click(cell(h, '100.00', 'bid')); // no press of its own
    expect(h.sent).toEqual([]);
  });

  it('a row whose price changed between press and release sends nothing', () => {
    const h = trading();
    const bid = cell(h, '100.00', 'bid');
    press(bid);
    key(h, 'ArrowUp'); // the user scrolled between the two: the cell now shows another price
    runFrames();
    release(bid);
    click(bid);
    expect(statusOf(h)).toBe(MOVED_TEXT);
    expect(h.sent).toEqual([]);
  });

  it('the backstop: a press within its window of a re-lay the user did not cause sends nothing', () => {
    const h = harness({ mapped: ['buy'], options: { quantity: '1' } });
    h.rows.push(...book());
    mounted(h); // the first paint is a re-lay: the rows just appeared
    clock += RELAY_GUARD_MS - 1;
    tap(cell(h, '100.00', 'bid'));
    expect(statusOf(h)).toBe(MOVED_TEXT);
    clock += 2;
    tap(cell(h, '100.00', 'bid'));
    expect(h.sent).toHaveLength(1);
    // A link change, unpaused (a touch has no hover): the window starts again.
    h.rows.splice(0, h.rows.length, ...book({ symbol: 'Y' }));
    h.change();
    runFrames();
    tap(cell(h, '100.00', 'bid'));
    expect(h.sent).toHaveLength(1);
  });

  it('the click reads the PAINTED symbol and price, never data the ladder has not drawn yet', () => {
    const h = trading();
    const bid = cell(h, '100.00', 'bid');
    h.rows.splice(0, h.rows.length, ...book({ symbol: 'Y' }));
    h.change(); // delivered, not yet painted
    tap(bid);
    expect(h.sent[0]?.params['symbol']).toBe('X');
    expect(h.sent[0]?.params['price']).toBe('100.00');
  });

  it('only the mapped side trades; with no mapping there is no trading UI at all', () => {
    const buyOnly = trading(['buy']);
    expect(cell(buyOnly, '100.00', 'bid').dataset['trade']).toBe('buy');
    expect(cell(buyOnly, '100.00', 'ask').dataset['trade']).toBeUndefined();
    tap(cell(buyOnly, '100.00', 'ask'));
    expect(buyOnly.sent).toEqual([]);

    const readOnly = trading([]);
    expect(readOnly.element.querySelector('[data-trade]')).toBeNull();
    expect(readOnly.element.querySelector('.sc-fin-dl__qty')).toBeNull();
    expect(readOnly.element.querySelector('.sc-fin-dl__status')).toBeNull();
    tap(cell(readOnly, '100.00', 'bid'));
    expect(readOnly.sent).toEqual([]);
  });

  it('the quantity field starts from the option', () => {
    expect(qty(trading(['buy'], { quantity: '3' })).value).toBe('3');
    expect(qty(trading(['buy'], { quantity: 'x' })).value).toBe('');
  });

  it('dispose removes the trading listeners too', () => {
    const added: unknown[] = [];
    const removed: unknown[] = [];
    vi.spyOn(HTMLElement.prototype, 'addEventListener').mockImplementation(function (
      this: HTMLElement,
      type: string,
      fn: unknown
    ) {
      added.push([this.className, type, fn]);
    });
    vi.spyOn(HTMLElement.prototype, 'removeEventListener').mockImplementation(function (
      this: HTMLElement,
      type: string,
      fn: unknown
    ) {
      removed.push([this.className, type, fn]);
    });
    const h = harness({ mapped: ['buy'] });
    depthLadderMount()(h.element, h.ctx).dispose();
    expect(added).toHaveLength(9); // + pointerdown, pointerup and click on the root (round 7)
    expect(removed).toEqual(added);
  });

  describe('the hover pause (the owner: no re-centering while the cursor is over the ladder)', () => {
    /** levels 5 at a measured height: n = 5, a band of ±1 tick. */
    const small = (mapped: readonly ('buy' | 'sell')[]): Harness => {
      const h = harness({ mapped, options: { levels: 5, quantity: '1' } });
      h.rows.push(...book({ last: '100.01' }));
      mounted(h);
      resized(h, 1000);
      runFrames();
      clock += RELAY_GUARD_MS + 1;
      return h;
    };
    const lastAt = (h: Harness, last: string, symbol = 'X'): void => {
      h.rows.splice(0, h.rows.length, ...book({ last, symbol }));
      h.change();
      runFrames();
    };

    it.each([[['buy', 'sell'] as const], [[] as const]])(
      'with mapping %j: a focus leaving the band does not move the anchor while paused; leaving re-centers',
      (mapped) => {
        const h = small(mapped);
        expect(middle(h)).toBe('100.01');
        enter(h);
        expect(rootOf(h).hasAttribute('data-paused')).toBe(true);
        const label = h.element.querySelector<HTMLElement>('.sc-fin-dl__paused');
        expect(label?.textContent).toBe(PAUSED_TEXT);
        expect(label?.style.display).toBe('');
        lastAt(h, '100.04');
        expect(middle(h)).toBe('100.01'); // held
        leave(h);
        expect(rootOf(h).hasAttribute('data-paused')).toBe(false);
        expect(label?.style.display).toBe('none');
        expect(middle(h)).toBe('100.04'); // re-centered at once
      }
    );

    it('unpaused, the same move re-centers (the pause is what holds it)', () => {
      const h = small([]);
      lastAt(h, '100.04');
      expect(middle(h)).toBe('100.04');
    });

    it('the user still scrolls and centers while paused, and that does not disarm', () => {
      const h = small(['buy']);
      enter(h);
      key(h, 'ArrowUp');
      runFrames();
      expect(middle(h)).toBe('100.02');
      wheel(h, { deltaY: 100 });
      runFrames();
      expect(rootOf(h).hasAttribute('data-disarmed')).toBe(false);
      tap(cell(h, middle(h) ?? '', 'bid'));
      expect(h.sent).toHaveLength(1);
    });

    it('hidden clears the pause', () => {
      const h = small([]);
      enter(h);
      h.setVisible(false);
      expect(rootOf(h).hasAttribute('data-paused')).toBe(false);
    });

    const disarmedBy: [string, (h: Harness) => void][] = [
      [
        'a link change',
        (h) => {
          lastAt(h, '100.01', 'Y');
        },
      ],
      [
        'a resize that alters n',
        (h) => {
          resized(h, 24 + 20 + 3 * 20);
        },
      ],
      [
        'a density change that keeps n',
        (h) => {
          h.tokens.set('--sc-row-height', '22px');
          h.themeChanged();
        },
      ],
      [
        'a width-only resize',
        (h) => {
          Object.defineProperty(rootOf(h), 'clientWidth', { configurable: true, get: () => 777 });
          for (const o of observers) o.cb();
        },
      ],
      [
        'the book becoming unplottable and returning',
        (h) => {
          h.rows.push(row({ symbol: 'X', price: '1e5', bidSize: 0 }));
          h.change();
          runFrames();
          h.rows.pop();
          h.change();
        },
      ],
    ];
    it.each(disarmedBy)('%s while paused disarms until the pointer leaves', (_what, act) => {
      const h = small(['buy']);
      enter(h);
      act(h);
      runFrames();
      expect(rootOf(h).hasAttribute('data-disarmed')).toBe(true);
      tap(cell(h, middle(h) ?? '', 'bid'));
      expect(statusOf(h)).toBe(DISARMED_TEXT);
      expect(h.sent).toEqual([]);
      leave(h);
      expect(rootOf(h).hasAttribute('data-disarmed')).toBe(false);
    });

    it('a link change in the same frame as a user scroll disarms, in either order', () => {
      for (const userFirst of [true, false]) {
        const h = small(['buy']);
        enter(h);
        const link = (): void => {
          h.rows.splice(0, h.rows.length, ...book({ last: '100.01', symbol: 'Y' }));
          h.change();
        };
        if (userFirst) {
          key(h, 'ArrowUp');
          link();
        } else {
          link();
          key(h, 'ArrowUp');
        }
        runFrames();
        expect(rootOf(h).hasAttribute('data-disarmed'), String(userFirst)).toBe(true);
      }
    });

    it('rows moved on screen with no resize (chrome appeared above) disarm at the press', () => {
      const h = small(['buy']);
      enter(h);
      const rows = h.element.querySelector('tbody');
      if (rows === null) throw new Error('no rows');
      vi.spyOn(rows, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 30, 300, 100));
      tap(cell(h, middle(h) ?? '', 'bid'));
      expect(rootOf(h).hasAttribute('data-disarmed')).toBe(true);
      expect(statusOf(h)).toBe(DISARMED_TEXT);
      expect(h.sent).toEqual([]);
    });

    it('a size change under the pointer moves no row and does not disarm', () => {
      const h = small(['buy']);
      enter(h);
      h.rows.splice(0, h.rows.length, ...book({ last: '100.01', size: 999 }));
      h.change();
      runFrames();
      expect(rootOf(h).hasAttribute('data-disarmed')).toBe(false);
    });
  });
});

describe('finance.depth-ladder: review round 6 (#299)', () => {
  let clock = 0;
  beforeEach(() => {
    clock = 0;
    vi.spyOn(performance, 'now').mockImplementation(() => clock);
  });
  afterEach(() => {
    vi.restoreAllMocks();
  });
  const bidAt = (h: Harness, price: string): HTMLElement => {
    const c = rowsOf(h)
      .find((r) => r.getAttribute('data-price') === price)
      ?.querySelector<HTMLElement>('.sc-fin-dl__bid');
    if (c === undefined || c === null) throw new Error(`no bid at ${price}`);
    return c;
  };
  const ev = (target: Element, type: string, init: PointerEventInit = {}): void => {
    target.dispatchEvent(
      type === 'click'
        ? new MouseEvent('click', { bubbles: true, button: 0, detail: 1 })
        : new PointerEvent(type, { bubbles: true, button: 0, isPrimary: true, ...init })
    );
  };
  const touchTap = (h: Harness, target: Element, during?: () => void): void => {
    rootOf(h).dispatchEvent(new PointerEvent('pointerenter', { pointerType: 'touch' }));
    ev(target, 'pointerdown', { pointerType: 'touch' });
    during?.();
    ev(target, 'pointerup', { pointerType: 'touch' });
    rootOf(h).dispatchEvent(new PointerEvent('pointerleave', { pointerType: 'touch' }));
    runFrames();
    ev(target, 'click');
  };
  const statusOf = (h: Harness): string | null | undefined =>
    h.element.querySelector('.sc-fin-dl__status')?.textContent;
  const ready = (): Harness => {
    const h = harness({ mapped: ['buy'], options: { quantity: '1' } });
    h.rows.push(...book());
    mounted(h);
    clock += RELAY_GUARD_MS + 1;
    return h;
  };

  it('M1: a touch tap (enter, down, up, LEAVE, click) trades', () => {
    const h = ready();
    touchTap(h, bidAt(h, '100.00'));
    expect(h.sent).toEqual([
      { intent: 'buy', params: { symbol: 'X', price: '100.00', quantity: '1' } },
    ]);
  });

  it('M1: a touch tap within the backstop window of a re-lay is refused', () => {
    const h = harness({ mapped: ['buy'], options: { quantity: '1' } });
    h.rows.push(...book());
    mounted(h);
    clock += RELAY_GUARD_MS - 1;
    touchTap(h, bidAt(h, '100.00'));
    expect(statusOf(h)).toBe(MOVED_TEXT);
    expect(h.sent).toEqual([]);
  });

  it('M1: a re-lay during the hold is refused, though the leave re-arms before the click', () => {
    const h = ready();
    const bid = bidAt(h, '100.00');
    touchTap(h, bid, () => {
      Object.defineProperty(rootOf(h), 'clientWidth', { configurable: true, get: () => 555 });
      for (const o of observers) o.cb();
      runFrames(); // a width change painted while the finger is down: disarms
    });
    expect(statusOf(h)).toBe(DISARMED_TEXT);
    expect(h.sent).toEqual([]);
  });

  it('m1: geometry is read after layout, so the first press over a quiet book is armed', () => {
    const h = harness({ mapped: ['buy'], options: { quantity: '1' } });
    const tbody = (): HTMLElement => {
      const b = h.element.querySelector<HTMLElement>('tbody');
      if (b === null) throw new Error('no tbody');
      return b;
    };
    h.rows.push(...book());
    // As a browser reports it: a zero box while the table is display:none, its place once shown.
    const table = (): HTMLElement | null => h.element.querySelector('.sc-fin-dl__table');
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (
      this: HTMLElement
    ) {
      return this === tbody() && table()?.style.display !== 'none'
        ? new DOMRect(10, 60, 300, 500)
        : new DOMRect(0, 0, 0, 0);
    });
    // Empty first (the table hidden), then the book: the paint that brings the table out of
    // display:none is the one that must record where the rows ended up.
    const rows = h.rows.splice(0);
    mounted(h);
    h.rows.push(...rows);
    h.change();
    runFrames();
    clock += RELAY_GUARD_MS + 1;
    rootOf(h).dispatchEvent(new PointerEvent('pointerenter'));
    const bid = bidAt(h, '100.00');
    ev(bid, 'pointerdown');
    ev(bid, 'pointerup');
    ev(bid, 'click');
    expect(rootOf(h).hasAttribute('data-disarmed')).toBe(false);
    expect(h.sent).toHaveLength(1);
  });

  it('m2: the backstop judges when the press happened (its timeStamp), not when its handler ran', () => {
    const h = harness({ mapped: ['buy'], options: { quantity: '1' } });
    h.rows.push(...book());
    mounted(h); // re-laid at clock 0
    clock = 2000; // the handler runs late...
    const bid = bidAt(h, '100.00');
    // ...for a press made 100 ms after the re-lay.
    bid.dispatchEvent(
      Object.defineProperty(
        new PointerEvent('pointerdown', { bubbles: true, button: 0, isPrimary: true }),
        'timeStamp',
        { value: 100 }
      )
    );
    ev(bid, 'pointerup');
    ev(bid, 'click');
    expect(statusOf(h)).toBe(MOVED_TEXT);
    expect(h.sent).toEqual([]);
  });

  it('N11: a panel shown again starts the backstop: the rows just appeared', () => {
    const h = ready();
    h.setVisible(false);
    clock += 10_000;
    h.setVisible(true);
    runFrames();
    clock += RELAY_GUARD_MS - 1;
    const bid = bidAt(h, '100.00');
    ev(bid, 'pointerdown');
    ev(bid, 'pointerup');
    ev(bid, 'click');
    expect(statusOf(h)).toBe(MOVED_TEXT);
  });
});

describe('finance.depth-ladder: review round 7 (#299)', () => {
  let clock = 0;
  beforeEach(() => {
    clock = 0;
    vi.spyOn(performance, 'now').mockImplementation(() => clock);
  });
  afterEach(() => {
    vi.restoreAllMocks();
  });
  const bidAt = (h: Harness, price: string): HTMLElement => {
    const c = rowsOf(h)
      .find((r) => r.getAttribute('data-price') === price)
      ?.querySelector<HTMLElement>('.sc-fin-dl__bid');
    if (c === undefined || c === null) throw new Error(`no bid at ${price}`);
    return c;
  };
  const pe = (target: Element, type: string, init: PointerEventInit = {}): void => {
    target.dispatchEvent(
      new PointerEvent(type, { bubbles: true, button: 0, isPrimary: true, pointerId: 1, ...init })
    );
  };
  const click = (target: Element, detail = 1): void => {
    target.dispatchEvent(new MouseEvent('click', { bubbles: true, button: 0, detail }));
  };
  const ready = (): Harness => {
    const h = harness({ mapped: ['buy'], options: { quantity: '1', levels: 5 } });
    h.rows.push(...book());
    mounted(h);
    resized(h, 1000);
    runFrames();
    clock += RELAY_GUARD_MS + 1;
    return h;
  };
  const enter = (h: Harness, pointerId = 1): void => {
    rootOf(h).dispatchEvent(new PointerEvent('pointerenter', { pointerId }));
  };
  const leave = (h: Harness, pointerId = 1): void => {
    rootOf(h).dispatchEvent(new PointerEvent('pointerleave', { pointerId }));
  };

  it('a press made on a DISARMED ladder never trades, though a mid-hold leave and return re-arm it', () => {
    const h = ready();
    enter(h);
    h.rows.splice(0, h.rows.length, ...book({ symbol: 'Y' }));
    h.change();
    runFrames(); // a link change under the resting mouse: disarmed
    expect(rootOf(h).hasAttribute('data-disarmed')).toBe(true);
    clock += RELAY_GUARD_MS + 1;
    const bid = bidAt(h, '100.01');
    pe(bid, 'pointerdown');
    leave(h); // the held mouse slips out...
    runFrames();
    enter(h); // ...and back: re-armed
    pe(bid, 'pointerup');
    click(bid);
    expect(h.sent).toEqual([]);
  });

  it('a press held across a hide and show never trades', () => {
    const h = ready();
    enter(h);
    h.rows.splice(0, h.rows.length, ...book({ symbol: 'Y' }));
    h.change();
    runFrames();
    clock += RELAY_GUARD_MS + 1;
    const bid = bidAt(h, '100.01');
    pe(bid, 'pointerdown');
    h.setVisible(false);
    h.setVisible(true);
    runFrames();
    clock += RELAY_GUARD_MS + 1;
    enter(h);
    pe(bid, 'pointerup');
    click(bid);
    expect(h.sent).toEqual([]);
  });

  it('a pointercancel voids the gesture; a release by ANOTHER pointer is not this gesture’s', () => {
    const h = ready();
    const bid = bidAt(h, '100.00');
    pe(bid, 'pointerdown', { pointerType: 'touch', pointerId: 7 });
    pe(bid, 'pointercancel', { pointerType: 'touch', pointerId: 7 });
    pe(bid, 'pointerup', { pointerId: 1 }); // a mouse's release cannot adopt the cancelled press
    click(bid);
    expect(h.sent).toEqual([]);
    pe(bid, 'pointerdown', { pointerId: 2 });
    pe(bid, 'pointerup', { pointerId: 3 });
    click(bid);
    expect(h.sent).toEqual([]);
  });

  it('a gesture whose click lands elsewhere in the ladder is consumed there, and a press outside the rows resets the records', () => {
    const h = ready();
    const bid = bidAt(h, '100.00');
    const caption = rootOf(h).querySelector('.sc-fin-dl__caption') ?? rootOf(h);
    pe(bid, 'pointerdown');
    pe(caption, 'pointerdown'); // a new press outside the rows: the old press is gone
    pe(bid, 'pointerup');
    click(bid);
    expect(h.sent).toEqual([]);
    pe(bid, 'pointerdown');
    pe(bid, 'pointerup');
    // The gesture's click landed elsewhere in the ladder (the bar): consumed there.
    click(rootOf(h).querySelector('.sc-fin-dl__caption') ?? rootOf(h));
    click(bid); // a later click with no pointer gesture of its own
    expect(h.sent).toEqual([]);
  });

  it('a click with no pointer behind it (detail 0: keyboard, assistive tech, el.click()) is silent', () => {
    const h = ready();
    const bid = bidAt(h, '100.00');
    pe(bid, 'pointerdown');
    pe(bid, 'pointerup');
    click(bid, 0);
    bid.click();
    expect(h.sent).toEqual([]);
    expect(h.element.querySelector('.sc-fin-dl__status')?.textContent).toBe('');
  });

  it('leaving the book state clears a pending gesture', () => {
    const h = ready();
    const bid = bidAt(h, '100.00');
    pe(bid, 'pointerdown');
    h.rows.splice(0, h.rows.length);
    h.change();
    runFrames(); // empty
    h.rows.push(...book());
    h.change();
    runFrames();
    clock += RELAY_GUARD_MS + 1;
    const again = bidAt(h, '100.00');
    pe(again, 'pointerup');
    click(again);
    expect(h.sent).toEqual([]);
  });

  it('the pause is per pointer: a finger leaving does not unpause under a resting mouse', () => {
    const h = ready();
    expect(middle(h)).toBe('100.01');
    enter(h, 1); // the mouse rests over the ladder
    enter(h, 9); // a finger taps the quantity field...
    leave(h, 9); // ...and leaves
    expect(rootOf(h).hasAttribute('data-paused')).toBe(true);
    h.rows.splice(0, h.rows.length, ...book({ last: '100.04' }));
    h.change();
    runFrames();
    expect(middle(h)).toBe('100.01'); // still held
    leave(h, 1);
    runFrames();
    expect(rootOf(h).hasAttribute('data-paused')).toBe(false);
    expect(middle(h)).toBe('100.04');
  });

  it('another pointer leaving mid-hold re-arms, but a press made while disarmed still does not trade', () => {
    const h = ready();
    enter(h, 9); // a finger is over the ladder: paused
    h.rows.splice(0, h.rows.length, ...book({ symbol: 'Y' }));
    h.change();
    runFrames(); // a link change: disarmed
    clock += RELAY_GUARD_MS + 1;
    const bid = bidAt(h, '100.01');
    pe(bid, 'pointerdown', { pointerId: 1 }); // a mouse whose enter was never recorded presses
    leave(h, 9); // the finger leaves: the set empties and re-arms
    expect(rootOf(h).hasAttribute('data-disarmed')).toBe(false);
    pe(bid, 'pointerup', { pointerId: 1 });
    click(bid);
    expect(h.sent).toEqual([]);
    expect(h.element.querySelector('.sc-fin-dl__status')?.textContent).toBe(DISARMED_TEXT);
  });

  it('a whole gesture by one pointer still trades', () => {
    const h = ready();
    enter(h);
    const bid = bidAt(h, '100.00');
    pe(bid, 'pointerdown');
    pe(bid, 'pointerup');
    click(bid);
    expect(h.sent).toHaveLength(1);
  });
});

describe('finance.depth-ladder: code review of !490 (each guard alone)', () => {
  let clock = 0;
  beforeEach(() => {
    clock = 0;
    vi.spyOn(performance, 'now').mockImplementation(() => clock);
  });
  afterEach(() => {
    vi.restoreAllMocks();
  });
  const cellAt2 = (h: Harness, price: string, name: 'bid' | 'ask'): HTMLElement => {
    const c = rowsOf(h)
      .find((r) => r.getAttribute('data-price') === price)
      ?.querySelector<HTMLElement>(`.sc-fin-dl__${name}`);
    if (c === undefined || c === null) throw new Error(`no ${name} at ${price}`);
    return c;
  };
  const pe = (target: Element, type: string, init: PointerEventInit = {}): void => {
    target.dispatchEvent(
      new PointerEvent(type, { bubbles: true, button: 0, isPrimary: true, pointerId: 1, ...init })
    );
  };
  const click = (target: Element): void => {
    target.dispatchEvent(new MouseEvent('click', { bubbles: true, button: 0, detail: 1 }));
  };
  const ready = (mapped: readonly ('buy' | 'sell')[] = ['buy', 'sell']): Harness => {
    const h = harness({ mapped, options: { quantity: '1', levels: 5 } });
    h.rows.push(...book());
    mounted(h);
    resized(h, 1000);
    runFrames();
    clock += RELAY_GUARD_MS + 1;
    return h;
  };
  const enter = (h: Harness, pointerId = 1, pointerType = 'mouse'): void => {
    rootOf(h).dispatchEvent(new PointerEvent('pointerenter', { pointerId, pointerType }));
  };
  const leave = (h: Harness, pointerId = 1, pointerType = 'mouse'): void => {
    rootOf(h).dispatchEvent(new PointerEvent('pointerleave', { pointerId, pointerType }));
  };
  /** The rows' box as the next read reports it (jsdom lays nothing out: the paint recorded 0,0). */
  const rowsAt = (h: Harness, left: number, top: number): void => {
    const tbody = h.element.querySelector('tbody');
    if (tbody === null) throw new Error('no tbody');
    vi.spyOn(tbody, 'getBoundingClientRect').mockReturnValue(new DOMRect(left, top, 300, 100));
  };

  it('the symbol check alone: a link change painted between a touch release and its click', () => {
    const h = ready();
    const bid = cellAt2(h, '100.00', 'bid');
    enter(h, 5, 'touch');
    pe(bid, 'pointerdown', { pointerId: 5, pointerType: 'touch' });
    pe(bid, 'pointerup', { pointerId: 5, pointerType: 'touch' });
    leave(h, 5, 'touch'); // unpaused: the re-lay below does not disarm
    h.rows.splice(0, h.rows.length, ...book({ symbol: 'Y' }));
    h.change();
    runFrames();
    expect(bid.parentElement?.getAttribute('data-price')).toBe('100.00'); // the same price, now Y's
    click(bid);
    expect(h.sent).toEqual([]);
  });

  it('the cell check alone: the click lands on the same row’s OTHER side', () => {
    const h = ready();
    const bid = cellAt2(h, '100.00', 'bid');
    enter(h, 5, 'touch');
    pe(bid, 'pointerdown', { pointerId: 5, pointerType: 'touch' });
    pe(bid, 'pointerup', { pointerId: 5, pointerType: 'touch' });
    leave(h, 5, 'touch');
    click(cellAt2(h, '100.00', 'ask'));
    expect(h.sent).toEqual([]);
  });

  it('Center alone under the pointer does not disarm (the user moved the prices)', () => {
    const h = ready();
    enter(h);
    key(h, 'ArrowUp'); // suspends auto-center: Center shows
    runFrames();
    centerButton(h).click();
    runFrames();
    expect(rootOf(h).hasAttribute('data-disarmed')).toBe(false);
  });

  it('the position check at the PRESS alone: rows moved at the press and back by the release', () => {
    const h = ready();
    enter(h);
    const bid = cellAt2(h, '100.00', 'bid');
    rowsAt(h, 0, 30);
    pe(bid, 'pointerdown');
    rowsAt(h, 0, 0);
    pe(bid, 'pointerup');
    click(bid);
    expect(h.sent).toEqual([]);
    expect(rootOf(h).hasAttribute('data-disarmed')).toBe(true);
  });

  it('the position check at the RELEASE alone: rows moved during the hold', () => {
    const h = ready();
    enter(h);
    const bid = cellAt2(h, '100.00', 'bid');
    pe(bid, 'pointerdown');
    rowsAt(h, 0, 30);
    pe(bid, 'pointerup');
    click(bid);
    expect(h.sent).toEqual([]);
  });

  it('the position check compares left as well as top', () => {
    const h = ready();
    enter(h);
    const bid = cellAt2(h, '100.00', 'bid');
    rowsAt(h, 40, 0);
    pe(bid, 'pointerdown');
    pe(bid, 'pointerup');
    click(bid);
    expect(h.sent).toEqual([]);
  });

  it('the mid-hold void alone: an ARMED press, then a leave and return, does not trade', () => {
    const h = ready();
    enter(h);
    const bid = cellAt2(h, '100.00', 'bid');
    pe(bid, 'pointerdown');
    leave(h);
    enter(h);
    pe(bid, 'pointerup');
    click(bid);
    expect(h.sent).toEqual([]);
  });

  it('hiding clears an ARMED press: held across a hide and show, it does not trade', () => {
    const h = ready();
    enter(h);
    const bid = cellAt2(h, '100.00', 'bid');
    pe(bid, 'pointerdown');
    h.setVisible(false);
    h.setVisible(true);
    runFrames();
    clock += RELAY_GUARD_MS + 1;
    enter(h);
    pe(bid, 'pointerup');
    click(bid);
    expect(h.sent).toEqual([]);
  });
});
