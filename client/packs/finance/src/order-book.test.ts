import type { PanelContext, PanelProblem, SlotRow, SlotValue } from '@soliscode/panel-sdk';
import type { SettingsAccessor } from '@soliscode/settings';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { EMPTY_TEXT, SELECT_TEXT } from './book-state.js';
import { ASK_COLOR, BID_COLOR, bookColors, orderBookMount } from './order-book.js';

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

/** A real mouse click (detail 1): a keyboard activation of a button has detail 0 and is ignored. */
const mouseClick = (node: Element | null | undefined): void => {
  node?.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, detail: 1 }));
};
const key = (node: Element | null | undefined, k: string): KeyboardEvent => {
  const event = new KeyboardEvent('keydown', { key: k, bubbles: true, cancelable: true });
  node?.dispatchEvent(event);
  return event;
};
const levelButton = (h: Harness, side: 'bid' | 'ask', index = 0): HTMLButtonElement | undefined =>
  h.element.querySelectorAll<HTMLButtonElement>(`.sc-fin-ob__price--${side} button`)[index];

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
    const bars = [...h.element.querySelectorAll<HTMLElement>('.sc-fin-ob__bar')];
    expect(bars.map((b) => b.dataset['bar'])).toEqual(['0', '0']);
  });

  it('a hostile colour setting cannot inject declarations into the bar', () => {
    const h = harness();
    h.settings.set(BID_COLOR, 'red;position:fixed;inset:0;z-index:9999');
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    const bar = h.element
      .querySelector<HTMLElement>('.sc-fin-ob__price--bid')
      ?.closest('tr')
      ?.querySelector<HTMLElement>('.sc-fin-ob__bar');
    expect(bar?.style.position).toBe('absolute');
    expect(bar?.style.zIndex).toBe('');
    expect(bar?.style.background).toBe('');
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

  it('an empty subscription: "no order book to show"', () => {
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
    mouseClick(h.element.querySelector('.sc-fin-ob__price--bid'));
    expect(h.selections.map((r) => r?.key)).toEqual(['X|100.01']);
    runFrames();
    expect(h.element.querySelectorAll('.sc-fin-ob__cell--selected').length).toBeGreaterThan(0);
    mouseClick(h.element.querySelector('.sc-fin-ob__size'));
    expect(h.selections.at(-1)).toBeNull();
  });

  it('a mouse press that spans a repaint still clicks: the level cells persist', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    const cell = h.element.querySelector('.sc-fin-ob__price--bid');
    // mousedown here … a live paint lands … mouseup and click on the SAME node.
    h.rows.splice(0, h.rows.length, ...book('X'));
    h.change();
    runFrames();
    expect(h.element.querySelector('.sc-fin-ob__price--bid')).toBe(cell);
    expect(cell?.isConnected).toBe(true);
    mouseClick(cell);
    expect(h.selections.map((r) => r?.key)).toEqual(['X|100.01']);
  });

  it('a selection whose level leaves the book is cleared and reported', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    mouseClick(h.element.querySelector('.sc-fin-ob__price--bid'));
    h.rows.splice(
      0,
      h.rows.length,
      row('X|100.03', { symbol: 'X', price: '100.03', bidSize: 0, askSize: 100 }),
      row('X|99.99', { symbol: 'X', price: '99.99', bidSize: 300, askSize: 0 })
    );
    h.change();
    runFrames();
    expect(h.selections.map((r) => r?.key ?? null)).toEqual(['X|100.01', null]);
    expect(h.element.querySelectorAll('.sc-fin-ob__cell--selected')).toHaveLength(0);
  });

  it('a selected level pushed past the `levels` cap stays selected: it is still in the book', () => {
    const h = harness({ options: { levels: 1 } });
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    mouseClick(h.element.querySelector('.sc-fin-ob__price--bid'));
    // A better bid arrives: 100.01 is now the second bid, beyond levels=1, but still a level.
    h.rows.splice(
      2,
      0,
      row('X|100.02b', { symbol: 'X', price: '100.02', bidSize: 50, askSize: 0 })
    );
    h.change();
    runFrames();
    expect(h.selections.map((r) => r?.key ?? null)).toEqual(['X|100.01']);
  });

  it('activation is the button click alone: Enter, Space, a screen-reader press (detail 0) toggle once', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    const bid = levelButton(h, 'bid');
    const ask = levelButton(h, 'ask');
    expect(bid?.tagName).toBe('BUTTON');
    expect(bid?.type).toBe('button');
    expect([bid?.tabIndex, ask?.tabIndex]).toEqual([0, -1]);
    expect(ask?.getAttribute('aria-pressed')).toBe('false');
    expect(ask?.getAttribute('aria-label')).toBe('Ask 100.03');
    // The keydown itself does nothing (the browser turns Enter/Space on a button into its click) …
    expect(key(ask, 'Enter').defaultPrevented).toBe(false);
    expect(h.selections).toHaveLength(0);
    // … and that click, like an assistive technology's press, has detail 0 and toggles once.
    ask?.dispatchEvent(new MouseEvent('click', { bubbles: true, detail: 0 }));
    expect(h.selections.map((r) => r?.key)).toEqual(['X|100.03']);
    runFrames();
    expect(ask?.getAttribute('aria-pressed')).toBe('true');
    expect([bid?.tabIndex, ask?.tabIndex]).toEqual([-1, 0]);
    ask?.click();
    expect(h.selections.at(-1)).toBeNull();
  });

  it('an empty level has no rendered button', () => {
    const h = harness();
    h.rows.push(
      row('a2', { symbol: 'X', price: '3', bidSize: 0, askSize: 1 }),
      row('a1', { symbol: 'X', price: '2', bidSize: 0, askSize: 1 }),
      row('b1', { symbol: 'X', price: '1', bidSize: 1, askSize: 0 })
    );
    orderBookMount()(h.element, h.ctx);
    runFrames();
    const emptyBid = levelButton(h, 'bid', 1);
    expect(emptyBid?.hidden).toBe(true);
    expect(emptyBid?.style.display).toBe('none');
    expect(emptyBid?.hasAttribute('aria-label')).toBe(false);
    expect(levelButton(h, 'bid', 0)?.style.display).toBe('inline-block');
  });

  it('focus arriving any way moves the one tab stop with it', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    levelButton(h, 'ask')?.focus();
    expect([levelButton(h, 'bid')?.tabIndex, levelButton(h, 'ask')?.tabIndex]).toEqual([-1, 0]);
  });

  it('arrow keys move the one tab stop between levels and sides', () => {
    const h = harness();
    h.rows.push(
      row('a2', { symbol: 'X', price: '3', bidSize: 0, askSize: 1 }),
      row('a1', { symbol: 'X', price: '2', bidSize: 0, askSize: 1 }),
      row('b1', { symbol: 'X', price: '1', bidSize: 1, askSize: 0 }),
      row('b2', { symbol: 'X', price: '0.5', bidSize: 1, askSize: 0 })
    );
    orderBookMount()(h.element, h.ctx);
    runFrames();
    levelButton(h, 'bid', 0)?.focus();
    expect(key(document.activeElement, 'ArrowDown').defaultPrevented).toBe(true);
    expect(document.activeElement).toBe(levelButton(h, 'bid', 1));
    key(document.activeElement, 'ArrowRight');
    expect(document.activeElement).toBe(levelButton(h, 'ask', 1));
    key(document.activeElement, 'ArrowUp');
    expect(document.activeElement).toBe(levelButton(h, 'ask', 0));
    key(document.activeElement, 'ArrowUp'); // no level above: stays
    expect(document.activeElement).toBe(levelButton(h, 'ask', 0));
    key(document.activeElement, 'ArrowLeft');
    expect(document.activeElement).toBe(levelButton(h, 'bid', 0));
    const tabStops = [...h.element.querySelectorAll<HTMLButtonElement>('button')].filter(
      (b) => b.tabIndex === 0
    );
    expect(tabStops).toEqual([levelButton(h, 'bid', 0)]);
  });

  it('focus stays on the same button across repaints, and moves to a level that exists when its own goes', () => {
    const h = harness();
    h.rows.push(
      row('a1', { symbol: 'X', price: '2', bidSize: 0, askSize: 1 }),
      row('b1', { symbol: 'X', price: '1', bidSize: 1, askSize: 0 }),
      row('b2', { symbol: 'X', price: '0.5', bidSize: 1, askSize: 0 })
    );
    orderBookMount()(h.element, h.ctx);
    runFrames();
    levelButton(h, 'bid', 0)?.focus();
    key(document.activeElement, 'ArrowDown');
    const focused = document.activeElement;
    expect(focused).toBe(levelButton(h, 'bid', 1));
    h.change();
    runFrames();
    expect(document.activeElement).toBe(focused); // same node: nothing re-announced, no scroll
    // The second bid level goes: that row is removed, and focus lands on the last bid level.
    h.rows.splice(2, 1);
    h.change();
    runFrames();
    expect(document.activeElement).toBe(levelButton(h, 'bid', 0));
    expect(levelButton(h, 'bid', 0)?.tabIndex).toBe(0);
  });

  it('a double-click is one toggle, not a select then a clear', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    const cell = h.element.querySelector('.sc-fin-ob__price--bid');
    mouseClick(cell);
    cell?.dispatchEvent(new MouseEvent('click', { bubbles: true, detail: 2 }));
    expect(h.selections.map((r) => r?.key)).toEqual(['X|100.01']);
  });

  it('focus moves when its side empties at that index but the row stays (the other side is deeper)', () => {
    const h = harness();
    h.rows.push(
      row('a3', { symbol: 'X', price: '4', bidSize: 0, askSize: 1 }),
      row('a2', { symbol: 'X', price: '3', bidSize: 0, askSize: 1 }),
      row('a1', { symbol: 'X', price: '2', bidSize: 0, askSize: 1 }),
      row('b1', { symbol: 'X', price: '1', bidSize: 1, askSize: 0 }),
      row('b2', { symbol: 'X', price: '0.5', bidSize: 1, askSize: 0 })
    );
    orderBookMount()(h.element, h.ctx);
    runFrames();
    levelButton(h, 'bid', 0)?.focus();
    key(document.activeElement, 'ArrowDown');
    expect(document.activeElement).toBe(levelButton(h, 'bid', 1));
    h.rows.splice(4, 1); // the second bid goes; its row stays for the third ask
    h.change();
    runFrames();
    expect(levelButton(h, 'bid', 1)?.hidden).toBe(true);
    expect(document.activeElement).toBe(levelButton(h, 'bid', 0));
  });

  it('a repaint with unchanged data makes no DOM mutation but its paint counter (Codex !484)', async () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    mouseClick(h.element.querySelector('.sc-fin-ob__price--bid'));
    runFrames();
    // The whole host, not just the book: an absence claim needs its instrument over all of it.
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
    // The one intended write: the host's `data-sc-paints` counter, which the browser spec reads to
    // tell a live feed from a mount. It is on the host, not in the book's content.
    expect(records.map((r) => `${r.type}:${r.attributeName ?? ''}`)).toEqual([
      'attributes:data-sc-paints',
    ]);
    expect(records[0]?.target).toBe(h.element);
  });

  it('a resync keeps the selection: no null through select/empty, revalidated on the next book', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    mouseClick(h.element.querySelector('.sc-fin-ob__price--bid'));
    // The resync's clear: an empty frame, then a partial image (select), then the whole book.
    h.rows.splice(0, h.rows.length);
    h.change();
    runFrames();
    expect(state(h)).toBe('empty');
    h.rows.push(book('X')[0] as SlotRow);
    h.change();
    runFrames();
    expect(state(h)).toBe('select');
    h.rows.splice(0, h.rows.length, ...book('X'));
    h.change();
    runFrames();
    expect(state(h)).toBe('book');
    expect(h.selections.map((r) => r?.key ?? null)).toEqual(['X|100.01']);
    expect(levelButton(h, 'bid')?.getAttribute('aria-pressed')).toBe('true');
    // A second resync whose image no longer holds the selected level: cleared when the book returns.
    h.rows.splice(0, h.rows.length);
    h.change();
    runFrames();
    h.rows.push(
      row('X|100.03', { symbol: 'X', price: '100.03', bidSize: 0, askSize: 100 }),
      row('X|99.99', { symbol: 'X', price: '99.99', bidSize: 300, askSize: 0 })
    );
    h.change();
    runFrames();
    expect(h.selections.map((r) => r?.key ?? null)).toEqual(['X|100.01', null]);
  });

  it('a text selection inside a cell survives a repaint with unchanged data', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    const size = h.element.querySelector('.sc-fin-ob__size');
    const text = [...(size?.childNodes ?? [])].find((n) => n.nodeType === Node.TEXT_NODE);
    expect(text?.textContent).toBe('400');
    const range = document.createRange();
    range.setStart(text as Node, 1);
    range.setEnd(text as Node, 3);
    const selection = window.getSelection();
    selection?.removeAllRanges();
    selection?.addRange(range);
    h.change();
    runFrames();
    expect(selection?.toString()).toBe('00');
    expect(selection?.isCollapsed).toBe(false);
    // The same in an order-count cell (an element's text, not the size's own text node).
    const orders = h.element.querySelector('.sc-fin-ob__orders');
    const ordersText = orders?.firstChild;
    expect(ordersText?.textContent).toBe('4');
    const whole = document.createRange();
    whole.selectNodeContents(orders as Node);
    selection?.removeAllRanges();
    selection?.addRange(whole);
    h.change();
    runFrames();
    expect(selection?.toString()).toBe('4');
    expect(orders?.firstChild).toBe(ordersText);
  });

  it('arrow left or right lands on the other side’s last level when that side is shorter', () => {
    const h = harness();
    h.rows.push(
      row('a1', { symbol: 'X', price: '2', bidSize: 0, askSize: 1 }),
      row('b1', { symbol: 'X', price: '1', bidSize: 1, askSize: 0 }),
      row('b2', { symbol: 'X', price: '0.5', bidSize: 1, askSize: 0 })
    );
    orderBookMount()(h.element, h.ctx);
    runFrames();
    levelButton(h, 'bid', 0)?.focus();
    key(document.activeElement, 'ArrowDown');
    key(document.activeElement, 'ArrowRight');
    expect(document.activeElement).toBe(levelButton(h, 'ask', 0));
  });

  it('a click outside a level selects nothing', () => {
    const h = harness();
    h.rows.push(...book('X'));
    orderBookMount()(h.element, h.ctx);
    runFrames();
    mouseClick(h.element.querySelector('.sc-fin-ob__spread'));
    expect(h.selections).toEqual([]);
  });
});

describe('finance.order-book: colours, visibility, lifecycle', () => {
  it('a colour setting that is not a colour falls back to the theme', () => {
    const h = harness();
    vi.stubGlobal('CSS', { supports: (_p: string, v: string) => v.startsWith('#') });
    h.settings.set(BID_COLOR, 'url(/x)');
    h.settings.set(ASK_COLOR, '#654321');
    expect(bookColors(h.ctx)).toEqual({ bid: '#00aa00', ask: '#654321' });
  });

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
