import { readFileSync } from 'node:fs';
import { join } from 'node:path';

import type { PanelContext, PanelProblem, SlotRow, SlotValue } from '@soliscode/panel-sdk';
import type { SettingsAccessor } from '@soliscode/settings';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  DOWN_COLOR,
  EMPTY_TEXT,
  UP_COLOR,
  formatTime,
  tapeColors,
  tapeOptions,
  timeAndSalesMount,
} from './time-and-sales.js';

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
  return { key, get: (slot) => fields[slot], num: () => undefined, time: () => undefined };
}

const T0 = Date.UTC(2026, 9, 28, 12, 0, 0) * 1000; // epoch micros
/** A trade on symbol X with sequence `seq` (newest has the highest), price as a decimal string. */
const trade = (seq: number, price: string, extra: Record<string, SlotValue> = {}): SlotRow =>
  row(`X#${String(seq % 50)}`, {
    sequence: seq,
    time: T0 + seq * 1000,
    price,
    size: 100,
    symbol: 'X',
    side: 'BUY',
    ...extra,
  });

interface Harness {
  ctx: PanelContext;
  element: HTMLElement;
  rows: SlotRow[];
  problems: PanelProblem[];
  settings: Map<string, unknown>;
  tokens: Map<string, string>;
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
  const bound = new Set(opts.bound ?? ['sequence', 'time', 'price', 'size', 'symbol', 'side']);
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
            total: () => rows.length,
            onChange: (cb) => add(dataCbs, cb),
          },
    bound: (slot) => bound.has(slot),
    options: { rows: 50, largeSize: 0, symbolColumn: true, ...opts.options },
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

const rowsOf = (h: Harness): HTMLTableRowElement[] => [
  ...h.element.querySelectorAll<HTMLTableRowElement>('.sc-fin-ts__row'),
];
const col = (h: Harness, name: string): string[] =>
  [...h.element.querySelectorAll(`tbody .sc-fin-ts__${name}`)].map((c) => c.textContent);
const ticks = (h: Harness): (string | null)[] =>
  [...h.element.querySelectorAll('tbody .sc-fin-ts__price')].map((c) =>
    c.getAttribute('data-tick')
  );
const stateOf = (h: Harness): string | null =>
  h.element.querySelector('.sc-fin-ts')?.getAttribute('data-state') ?? null;

/** Newest first, as the window delivers: sequences 5..1, prices oldest→newest 100, 101, 101, 99, 99. */
const window5 = (): SlotRow[] =>
  [trade(1, '100'), trade(2, '101'), trade(3, '101'), trade(4, '99'), trade(5, '99')].reverse();

describe('finance.time-and-sales: the tape', () => {
  it('shows the window newest first, with the tick per trade', () => {
    const h = harness();
    h.rows.push(...window5());
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    expect(stateOf(h)).toBe('tape');
    expect(rowsOf(h).map((r) => r.dataset['sequence'])).toEqual(['5', '4', '3', '2', '1']);
    expect(col(h, 'price')).toEqual(['99', '99', '101', '101', '100']);
    // Oldest first: neutral, up, up (equal keeps up), down, down (equal keeps down).
    expect(ticks(h)).toEqual(['down', 'down', 'up', 'up', 'neutral']);
    const prices = [...h.element.querySelectorAll<HTMLElement>('tbody .sc-fin-ts__price')];
    expect(prices.map((p) => p.style.color)).toEqual([
      'rgb(170, 0, 0)',
      'rgb(170, 0, 0)',
      'rgb(0, 170, 0)',
      'rgb(0, 170, 0)',
      '',
    ]);
    expect(h.problems).toEqual([]);
  });

  it('caps the rows shown, ticking over the WHOLE window first', () => {
    const h = harness({ options: { rows: 2 } });
    // Oldest first: 100, 101, 101. Shown: the newest two. The oldest SHOWN (101, seq 2) ticks up
    // against seq 1 (100), which the cap hides.
    h.rows.push(...[trade(1, '100'), trade(2, '101'), trade(3, '101')].reverse());
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    expect(rowsOf(h).map((r) => r.dataset['sequence'])).toEqual(['3', '2']);
    expect(ticks(h)).toEqual(['up', 'up']);
  });

  it('columns: side only when bound, symbol by option; headers match', () => {
    const h = harness({
      bound: ['sequence', 'time', 'price', 'size', 'symbol'],
      options: { symbolColumn: false },
    });
    h.rows.push(...window5());
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    const headers = [...h.element.querySelectorAll('thead th')].map((t) => t.textContent);
    expect(headers).toEqual(['Time', 'Price', 'Size']);
    const full = harness();
    full.rows.push(...window5());
    timeAndSalesMount()(full.element, full.ctx);
    runFrames();
    expect([...full.element.querySelectorAll('thead th')].map((t) => t.textContent)).toEqual([
      'Time',
      'Symbol',
      'Price',
      'Size',
      'Side',
    ]);
    expect(col(full, 'side')[0]).toBe('BUY');
    expect(col(full, 'symbol')[0]).toBe('X');
    expect(full.element.querySelector('caption')?.textContent).toBe('Time and sales');
  });

  it('side BOUND but absent in every row: the column shows, with empty cells', () => {
    const h = harness();
    const noSide = (seq: number, price: string): SlotRow =>
      row(`X#${String(seq)}`, { sequence: seq, time: T0, price, size: 1, symbol: 'X' });
    h.rows.push(noSide(2, '101'), noSide(1, '100'));
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    expect([...h.element.querySelectorAll('thead th')].map((t) => t.textContent)).toContain('Side');
    expect(col(h, 'side')).toEqual(['', '']);
  });

  it('values reach the page as TEXT, never markup (hostile symbol, side, price and size)', () => {
    const h = harness();
    const hostile = '<img src=x onerror="alert(1)"><b>x</b>';
    h.rows.push(trade(1, hostile, { symbol: hostile, side: hostile, size: hostile }));
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    expect(h.element.querySelectorAll('img, b, script')).toHaveLength(0);
    expect(col(h, 'symbol')).toEqual([hostile]);
    expect(col(h, 'side')).toEqual([hostile]);
    expect(col(h, 'size')).toEqual([hostile]);
  });

  it('carries no aria-live region: a tape announcing every trade would drown a screen reader', () => {
    const h = harness();
    h.rows.push(...window5());
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    expect(h.element.querySelectorAll('[aria-live]')).toHaveLength(0);
  });

  it('formats time from epoch microseconds (floored), sizes and prices as sent', () => {
    const at = new Date(Math.floor(T0 / 1000) + 5);
    const p = (n: number, w: number): string => String(n).padStart(w, '0');
    expect(formatTime(T0 + 5000)).toBe(
      `${p(at.getHours(), 2)}:${p(at.getMinutes(), 2)}:${p(at.getSeconds(), 2)}.${p(at.getMilliseconds(), 3)}`
    );
    // -1 µs is the millisecond BEFORE the epoch (floored), not the epoch itself.
    const before = new Date(-1);
    expect(formatTime(-1)).toBe(
      `${p(before.getHours(), 2)}:${p(before.getMinutes(), 2)}:${p(before.getSeconds(), 2)}.${p(before.getMilliseconds(), 3)}`
    );
    expect(formatTime(2 ** 63)).toBe(''); // int64 max as the double it arrives as: outside the Date range
    expect(formatTime(Number.NaN)).toBe('');
    expect(formatTime(undefined)).toBe('');
    expect(formatTime('123')).toBe('');
    const h = harness();
    h.rows.push(trade(1, '100.10', { size: '1.50' }));
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    expect(col(h, 'price')).toEqual(['100.10']);
    expect(col(h, 'size')).toEqual(['1.50']);
  });

  it('marks large trades', () => {
    const h = harness({ options: { largeSize: 500 } });
    h.rows.push(trade(2, '1', { size: 500 }), trade(1, '1', { size: 10 }));
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    expect(rowsOf(h).map((r) => r.hasAttribute('data-large'))).toEqual([true, false]);
    expect(rowsOf(h)[0]?.style.fontWeight).toBe('600');
  });

  it('an empty subscription shows the empty state', () => {
    const h = harness();
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    expect(stateOf(h)).toBe('empty');
    expect(h.element.querySelector('.sc-fin-ts__message')?.textContent).toBe(EMPTY_TEXT);
    expect(EMPTY_TEXT).toBe('No trades to show');
  });
});

describe('finance.time-and-sales: rows reused by key', () => {
  it('a new trade at the top keeps the other rows nodes, and moves them down', () => {
    const h = harness();
    h.rows.push(...window5());
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    const before = rowsOf(h);
    h.rows.unshift(trade(6, '98'));
    h.change();
    runFrames();
    const after = rowsOf(h);
    expect(after.map((r) => r.dataset['sequence'])).toEqual(['6', '5', '4', '3', '2', '1']);
    // Identity, not isEqualNode (`toEqual` on nodes compares structure: stand-in review).
    expect(after.slice(1).every((r, i) => r === before[i])).toBe(true);
  });

  it('a paint with unchanged data makes no DOM mutation but the host paint counter', async () => {
    const h = harness();
    h.rows.push(...window5());
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    const records: MutationRecord[] = [];
    const observer = new MutationObserver((r) => records.push(...r));
    observer.observe(h.element, {
      subtree: true,
      childList: true,
      attributes: true,
      characterData: true,
    });
    h.change();
    runFrames();
    await Promise.resolve();
    records.push(...observer.takeRecords());
    observer.disconnect();
    expect(records.map((r) => `${r.type}:${r.attributeName ?? ''}`)).toEqual([
      'attributes:data-sc-paints',
    ]);
  });

  it('a ring slot overwritten by a new trade moves its node and rewrites every cell', () => {
    const h = harness({ options: { largeSize: 500 } });
    // Oldest first: seq 1 (key X#1) large and up-ticked later... seq 1 100 (size 900), seq 2 101.
    h.rows.push(trade(2, '101'), trade(1, '100', { size: 900, side: 'SELL' }));
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    const oldRow = rowsOf(h)[1];
    expect(oldRow?.dataset['key']).toBe('X#1');
    expect(oldRow?.hasAttribute('data-large')).toBe(true);
    // The ring overwrites slot X#1 with trade 51 (same key), now the newest; trade 1 is gone.
    h.rows.splice(0, h.rows.length, trade(51, '99', { size: 10 }), trade(2, '101'));
    h.change();
    runFrames();
    const rows = rowsOf(h);
    expect(rows.map((r) => r.dataset['key'])).toEqual(['X#1', 'X#2']);
    expect(rows[0]).toBe(oldRow); // the same node, moved to the top
    expect(rows[0]?.dataset['sequence']).toBe('51');
    expect(rows[0]?.hasAttribute('data-large')).toBe(false);
    expect(rows[0]?.style.fontWeight).toBe('');
    expect(col(h, 'price')).toEqual(['99', '101']);
    expect(col(h, 'side')).toEqual(['BUY', 'BUY']);
    // Its tick is recomputed: 99 after 101 is down; the new oldest (101) is neutral.
    expect(ticks(h)).toEqual(['down', 'neutral']);
    const oldest = h.element.querySelectorAll<HTMLElement>('tbody .sc-fin-ts__price')[1];
    expect(oldest?.style.color).toBe('');
  });
});

describe('finance.time-and-sales: rows leave, cells rewrite, states switch (stand-in review)', () => {
  it('a row that leaves the window, or falls below the cap, leaves the DOM', () => {
    const h = harness({ options: { rows: 3 } });
    h.rows.push(...[trade(1, '1'), trade(2, '2'), trade(3, '3')].reverse());
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    h.rows.unshift(trade(4, '4'));
    h.change();
    runFrames();
    expect(h.element.querySelectorAll('tbody tr')).toHaveLength(3);
    expect(rowsOf(h).map((r) => r.dataset['sequence'])).toEqual(['4', '3', '2']);
    h.rows.splice(1); // the window shrinks to one row
    h.change();
    runFrames();
    expect(h.element.querySelectorAll('tbody tr')).toHaveLength(1);
  });

  it('a ring overwrite rewrites the time and size cells too', () => {
    const h = harness();
    h.rows.push(trade(2, '101'), trade(1, '100', { size: 900 }));
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    h.rows.splice(0, h.rows.length, trade(51, '99', { size: 10 }), trade(2, '101'));
    h.change();
    runFrames();
    expect(col(h, 'size')).toEqual(['10', '100']);
    expect(col(h, 'time')[0]).toBe(formatTime(T0 + 51 * 1000));
  });

  it('tape to empty hides the previous rows; empty to tape shows them again', () => {
    const h = harness();
    h.rows.push(...window5());
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    h.rows.splice(0);
    h.change();
    runFrames();
    expect(stateOf(h)).toBe('empty');
    const table = h.element.querySelector<HTMLElement>('.sc-fin-ts__table');
    expect(table?.style.display).toBe('none');
    h.rows.push(...window5());
    h.change();
    runFrames();
    expect(stateOf(h)).toBe('tape');
    expect(table?.style.display).toBe('');
  });

  it('a down-colour setting change repaints', () => {
    const h = harness();
    h.rows.push(trade(2, '99'), trade(1, '100'));
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    h.settings.set(DOWN_COLOR, '#654321');
    h.settingChanged(DOWN_COLOR);
    runFrames();
    expect(h.element.querySelector<HTMLElement>('tbody .sc-fin-ts__price')?.style.color).toBe(
      'rgb(101, 67, 33)'
    );
  });

  it('time is in the viewer LOCAL zone (pinned under a fixed non-UTC zone)', () => {
    const saved = process.env['TZ'];
    // Takes effect only in a real process: vitest.config.ts pins the forks pool for this reason.
    process.env['TZ'] = 'Asia/Kolkata'; // UTC+5:30, no DST
    try {
      expect(formatTime(Date.UTC(2026, 9, 28, 12, 0, 0, 5) * 1000)).toBe('17:30:00.005');
    } finally {
      if (saved === undefined) {
        delete process.env['TZ'];
      } else {
        process.env['TZ'] = saved;
      }
    }
  });
});

describe('finance.time-and-sales: options, colours, lifecycle', () => {
  it('each option is read through a guard', () => {
    expect(tapeOptions({})).toEqual({ rows: 50, largeSize: 0, symbolColumn: true });
    expect(tapeOptions({ rows: 0, largeSize: -1, symbolColumn: 'no' })).toEqual({
      rows: 1,
      largeSize: 0,
      symbolColumn: true,
    });
    expect(tapeOptions({ rows: 999, largeSize: 2 ** 53, symbolColumn: false })).toEqual({
      rows: 200,
      largeSize: 0,
      symbolColumn: false,
    });
    expect(tapeOptions({ rows: 2.5, largeSize: 1.5 })).toEqual({
      rows: 50,
      largeSize: 0,
      symbolColumn: true,
    });
    expect(tapeOptions({ rows: 7, largeSize: 2 ** 53 - 1 })).toEqual({
      rows: 7,
      largeSize: 2 ** 53 - 1,
      symbolColumn: true,
    });
  });

  it('colours: a setting, else a theme token, else the fallback; a setting change repaints', () => {
    const h = harness();
    expect(tapeColors(h.ctx)).toEqual({ up: '#00aa00', down: '#aa0000' });
    h.tokens.clear();
    expect(tapeColors(h.ctx)).toEqual({ up: '#1ea672', down: '#dc2626' });
    h.tokens.set('--sc-chart-up', '#00aa00');
    h.rows.push(trade(2, '101'), trade(1, '100'));
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    h.settings.set(UP_COLOR, '#123456');
    h.settingChanged(UP_COLOR);
    runFrames();
    expect(h.element.querySelector<HTMLElement>('tbody .sc-fin-ts__price')?.style.color).toBe(
      'rgb(18, 52, 86)'
    );
    h.settings.set(DOWN_COLOR, '#654321');
    expect(tapeColors(h.ctx).down).toBe('#654321');
  });

  it('a hidden panel does not paint, and catches up when shown; a theme change repaints', () => {
    const h = harness({ visible: false });
    h.rows.push(...window5());
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    expect(stateOf(h)).toBeNull();
    h.setVisible(true);
    runFrames();
    expect(stateOf(h)).toBe('tape');
    h.tokens.set('--sc-chart-down', '#0000ff');
    h.themeChanged();
    runFrames();
    expect(h.element.querySelector<HTMLElement>('tbody .sc-fin-ts__price')?.style.color).toBe(
      'rgb(0, 0, 255)'
    );
  });

  it('a series feed is a contract defect, reported', () => {
    const h = harness({ mode: 'series' });
    timeAndSalesMount()(h.element, h.ctx);
    expect(h.problems.map((p) => p.title)).toEqual(['A time and sales tape needs a rows feed.']);
  });

  it('a paint that throws is reported once, and never painted again', () => {
    const h = harness();
    h.rows.push(...window5());
    timeAndSalesMount()(h.element, h.ctx);
    runFrames();
    expect(h.element.dataset['scPaints']).toBe('1');
    h.failRows.value = true;
    h.change();
    runFrames();
    h.failRows.value = false;
    h.change();
    runFrames();
    expect(h.problems.map((p) => [p.title, p.detail])).toEqual([
      ['The time and sales tape could not draw its data.', 'feed broke'],
    ]);
    expect(h.element.dataset['scPaints']).toBe('1');
  });

  it('dispose removes the DOM, every listener and a queued frame', () => {
    const h = harness();
    const cancelled: number[] = [];
    vi.stubGlobal('cancelAnimationFrame', (id: number) => {
      cancelled.push(id);
    });
    const view = timeAndSalesMount()(h.element, h.ctx);
    expect(h.listeners()).toBe(5);
    view.dispose();
    expect(h.listeners()).toBe(0);
    expect(cancelled).toEqual([1]);
    expect(h.element.querySelector('.sc-fin-ts')).toBeNull();
  });

  it('read-only by construction: the only mount call passes the narrowed context', () => {
    const source = readFileSync(join(import.meta.dirname, 'time-and-sales.ts'), 'utf8');
    expect(source.match(/\bmount\(element, /g)).toEqual(['mount(element, ']);
    expect(source).toContain('return (element, ctx) => mount(element, narrowContext(ctx));');
    expect(source).toMatch(/function mount\(\s*element: HTMLElement,\s*ctx: ReadOnlyContext/);
  });

  it('read-only, as a second check: no module of the tape names ctx.selection or reaches ctx otherwise', () => {
    // The whole local import graph (checked complete), code only: the arrow cannot do anything with
    // ctx but narrow it, and nothing downstream names `selection` (stand-in review: the arrow alone
    // was unpinned).
    const files = [
      'time-and-sales.ts',
      'tape-model.ts',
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
});
