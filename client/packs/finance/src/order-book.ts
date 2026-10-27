/**
 * `finance.order-book`: one instrument's bid and ask levels side by side, best at the top, with the
 * spread and a size bar per level (#295; docs/design/features/packs/finance-order-book.md).
 *
 * Built on the public contract only. Whether the rows are one instrument's whole book is the shared
 * draw rule (`bookState`), since a pack panel has no link state. Rendering is plain DOM, UPDATED IN
 * PLACE: the level rows persist across paints and only their text and attributes change, so a mouse
 * press that spans a paint still clicks, focus stays put, and a screen reader is not re-announced
 * (design round 3). The bid and ask colours are resolved values, re-read on every paint, which a
 * theme or colour-setting change schedules.
 */
import type { MountPanel, PanelContext, PanelInstance, SlotRow } from '@soliscode/panel-sdk';

import { bookState, hasSize } from './book-state.js';
import { bookModel, type Level, type SizeBar } from './order-book-model.js';

export const BID_COLOR = 'finance.orderBook.bidColor';
export const ASK_COLOR = 'finance.orderBook.askColor';
const FALLBACK_BID = '#1ea672';
const FALLBACK_ASK = '#dc2626';

export const SELECT_TEXT = 'Select an instrument';
export const EMPTY_TEXT = 'No order book to show';

/**
 * Whether a string is a CSS colour. A setting that is not one falls back to the theme, rather than leave
 * the previous colour on the persistent cells. Without `CSS.supports` (no CSSOM), it is accepted and the
 * CSSOM assignment drops it.
 */
function isColor(value: string): boolean {
  return typeof CSS === 'undefined' || typeof CSS.supports !== 'function'
    ? true
    : CSS.supports('color', value);
}

/** The bid and ask colours: a valid colour setting, else the theme's chart up/down tokens. */
export function bookColors(ctx: PanelContext): { bid: string; ask: string } {
  const pick = (setting: string, tokens: readonly string[], fallback: string): string => {
    const set = ctx.settings.get<unknown>(setting);
    if (typeof set === 'string' && set !== '' && isColor(set)) {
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
    bid: pick(BID_COLOR, ['--sc-chart-up', '--sc-up'], FALLBACK_BID),
    ask: pick(ASK_COLOR, ['--sc-chart-down', '--sc-down'], FALLBACK_ASK),
  };
}

/** Set an element's text only when it differs, so an unchanged value keeps a selection inside it. */
function setText(node: HTMLElement, text: string): void {
  if (node.textContent !== text) {
    node.textContent = text;
  }
}

/** Set or remove an attribute only when it differs (`undefined` removes it). */
function setAttr(node: HTMLElement, name: string, value: string | undefined): void {
  if (value === undefined) {
    if (node.hasAttribute(name)) {
      node.removeAttribute(name);
    }
  } else if (node.getAttribute(name) !== value) {
    node.setAttribute(name, value);
  }
}

function sizeBarOption(value: unknown): SizeBar {
  return value === 'cumulative' || value === 'none' ? value : 'level';
}

function levelsOption(value: unknown): number {
  return typeof value === 'number' && Number.isInteger(value) && value >= 1
    ? Math.min(value, 50)
    : 10;
}

function el<K extends keyof HTMLElementTagNameMap>(
  tag: K,
  className: string,
  text?: string
): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  node.className = className;
  if (text !== undefined) {
    node.textContent = text;
  }
  return node;
}

const ROOT_STYLE = [
  'height:100%',
  'overflow:auto',
  'font-size:var(--sc-font-size, 13px)',
  'color:var(--sc-color-text, inherit)',
  'font-variant-numeric:tabular-nums',
].join(';');

/** The mount. */
export function orderBookMount(): MountPanel {
  return (element, ctx) => mount(element, ctx);
}

type Side = 'bid' | 'ask';
const SIDES: readonly Side[] = ['bid', 'ask'];
const ordersFormat = new Intl.NumberFormat();

/** One side of one level row: its cells, persistent across paints. */
interface SideCells {
  readonly price: HTMLTableCellElement;
  readonly button: HTMLButtonElement;
  readonly size: HTMLTableCellElement;
  readonly sizeText: Text;
  readonly bar: HTMLSpanElement;
  readonly orders: HTMLTableCellElement | undefined;
}

interface LevelRow {
  readonly tr: HTMLTableRowElement;
  readonly bid: SideCells;
  readonly ask: SideCells;
}

const CELL_STYLE = 'padding:0 6px;text-align:right;height:var(--sc-row-height, 22px)';
// Targeted resets, never `all:unset`: that would also reset `outline` and remove the browser's focus
// ring, which the keyboard design (one tab stop, arrows) depends on (WCAG 2.4.7). `display` is set per
// paint, so an empty level's button is really gone (an inline display would override `hidden`).
const BUTTON_STYLE =
  'background:none;border:0;padding:0;margin:0;cursor:pointer;min-width:100%;' +
  'text-align:inherit;font:inherit;color:inherit';

function mount(element: HTMLElement, ctx: PanelContext): PanelInstance {
  const data = ctx.data;
  if (data.mode !== 'rows') {
    ctx.reportProblem({ title: 'An order book needs a rows feed.' });
    return { dispose: () => undefined };
  }
  const levels = levelsOption(ctx.options['levels']);
  const sizeBar = sizeBarOption(ctx.options['sizeBar']);
  const ordersBound = { bid: ctx.bound('bidOrders'), ask: ctx.bound('askOrders') };
  const root = el('div', 'sc-fin-ob');
  root.setAttribute('style', ROOT_STYLE);
  element.append(root);

  /** The selected level's row key; cleared (and reported) when that level leaves the book. */
  let selected: string | undefined;
  /** The keyboard's position: the one tab stop among the level buttons (roving tabindex). */
  let cursor: { side: Side; index: number } = { side: 'bid', index: 0 };
  let frame: number | undefined;
  let stale = true;
  let visible = ctx.visibility.visible;
  let disposed = false;
  let failed = false;

  // The book view, built once and kept while the state is 'book'.
  let table: HTMLTableElement | undefined;
  let spreadCell: HTMLTableCellElement | undefined;
  let body: HTMLTableSectionElement | undefined;
  const rowsOut: LevelRow[] = [];
  /** The rows painted at each button, by side and index: what a click or a key selects. */
  const painted: Record<Side, (SlotRow | undefined)[]> = { bid: [], ask: [] };

  const sideCells = (side: Side): SideCells => {
    const price = el('td', `sc-fin-ob__price sc-fin-ob__price--${side}`);
    price.setAttribute('style', CELL_STYLE);
    const button = el('button', 'sc-fin-ob__level-button');
    button.type = 'button';
    button.setAttribute('style', BUTTON_STYLE);
    button.tabIndex = -1;
    button.dataset['side'] = side;
    price.append(button);
    const size = el('td', 'sc-fin-ob__size');
    size.setAttribute('style', CELL_STYLE);
    size.style.position = 'relative';
    const bar = el('span', 'sc-fin-ob__bar');
    bar.setAttribute(
      'style',
      `position:absolute;top:1px;bottom:1px;${side === 'bid' ? 'right' : 'left'}:0;width:0;` +
        'opacity:0.18;pointer-events:none'
    );
    const sizeText = document.createTextNode('');
    size.append(bar, sizeText);
    let orders: HTMLTableCellElement | undefined;
    if (ordersBound[side]) {
      orders = el('td', 'sc-fin-ob__orders');
      orders.setAttribute('style', CELL_STYLE);
    }
    return { price, button, size, sizeText, bar, orders };
  };

  const addRow = (): LevelRow => {
    const tr = el('tr', 'sc-fin-ob__level');
    const bid = sideCells('bid');
    const ask = sideCells('ask');
    tr.append(
      ...(bid.orders ? [bid.orders] : []),
      bid.size,
      bid.price,
      ask.price,
      ask.size,
      ...(ask.orders ? [ask.orders] : [])
    );
    const row = { tr, bid, ask };
    rowsOut.push(row);
    body?.append(tr);
    return row;
  };

  const buildTable = (): void => {
    table = el('table', 'sc-fin-ob__table');
    table.setAttribute('style', 'width:100%;border-collapse:collapse');
    const head = el('thead', 'sc-fin-ob__head');
    const headRow = el('tr', '');
    const labels = [
      ...(ordersBound.bid ? ['Orders'] : []),
      'Size',
      'Bid',
      'Ask',
      'Size',
      ...(ordersBound.ask ? ['Orders'] : []),
    ];
    for (const label of labels) {
      const th = el('th', 'sc-fin-ob__label', label);
      th.setAttribute(
        'style',
        'padding:0 6px;text-align:right;font-weight:normal;' +
          'color:var(--sc-color-text-muted, inherit);' +
          'border-bottom:1px solid var(--sc-color-border-subtle, #ddd)'
      );
      headRow.append(th);
    }
    head.append(headRow);
    const spreadRow = el('tr', 'sc-fin-ob__spread-row');
    spreadCell = el('td', 'sc-fin-ob__spread');
    spreadCell.colSpan = labels.length;
    spreadCell.setAttribute(
      'style',
      'padding:2px 6px;text-align:center;color:var(--sc-color-text-muted, inherit)'
    );
    spreadRow.append(spreadCell);
    head.append(spreadRow);
    body = el('tbody', 'sc-fin-ob__levels');
    rowsOut.length = 0;
    table.append(head, body);
    root.replaceChildren(table);
  };

  /** Fill one side's cells from a level, or blank them when that side has no level at this index. */
  const fill = (cells: SideCells, side: Side, level: Level | undefined, color: string): void => {
    const key = level?.row.key;
    // Every write only on change: writing even the same text collapses a selection in the node, and
    // writing the same attribute (or `hidden`, `tabIndex`) is still a DOM mutation a screen reader's
    // buffer hears, ten times a second on a live book. Inline styles need no guard: CSSOM's
    // setProperty makes no mutation when the value is unchanged (pinned by the no-mutation test).
    setText(cells.button, level?.price ?? '');
    if (cells.button.hidden !== (level === undefined)) {
      cells.button.hidden = level === undefined;
    }
    cells.button.style.setProperty('display', level === undefined ? 'none' : 'inline-block');
    cells.price.style.setProperty('color', color);
    const sizeText = level?.sizeText ?? '';
    if (cells.sizeText.data !== sizeText) {
      cells.sizeText.data = sizeText;
    }
    const width = level && level.bar > 0 ? `${(level.bar * 100).toFixed(1)}%` : '0';
    cells.bar.style.setProperty('width', width);
    cells.bar.style.setProperty('background-color', color); // CSSOM, a colour property only: never injected
    setAttr(cells.bar, 'data-bar', width);
    if (cells.orders) {
      setText(cells.orders, level?.orders === undefined ? '' : ordersFormat.format(level.orders));
    }
    const isSelected = key !== undefined && key === selected;
    for (const cell of [cells.price, cells.size, ...(cells.orders ? [cells.orders] : [])]) {
      cell.style.setProperty(
        'background',
        isSelected ? 'var(--sc-color-selected, rgba(0,0,0,0.08))' : ''
      );
      cell.classList.toggle('sc-fin-ob__cell--selected', isSelected); // no mutation when unchanged
      cell.style.setProperty('cursor', level ? 'pointer' : '');
      setAttr(cell, 'data-key', key);
    }
    setAttr(cells.button, 'aria-pressed', key === undefined ? undefined : String(isSelected));
    setAttr(
      cells.button,
      'aria-label',
      key === undefined ? undefined : `${side === 'bid' ? 'Bid' : 'Ask'} ${level?.price ?? ''}`
    );
  };

  /** The button at a side and index, if a level is there. */
  const buttonAt = (side: Side, index: number): HTMLButtonElement | undefined => {
    const row = rowsOut[index];
    const cells = row?.[side];
    return cells && !cells.button.hidden ? cells.button : undefined;
  };

  /** Clamp the cursor to a level that exists: same side, else the other; same index, else the last. */
  const settleCursor = (): void => {
    for (const side of [cursor.side, cursor.side === 'bid' ? 'ask' : 'bid'] as const) {
      const count = painted[side].filter((r) => r !== undefined).length;
      if (count > 0) {
        cursor = { side, index: Math.min(cursor.index, count - 1) };
        return;
      }
    }
    cursor = { side: 'bid', index: 0 };
  };

  const message = (text: string, kind: string): void => {
    table = undefined;
    spreadCell = undefined;
    body = undefined;
    rowsOut.length = 0;
    const note = el('div', `sc-fin-ob__message sc-fin-ob__message--${kind}`, text);
    note.setAttribute(
      'style',
      'padding:16px;text-align:center;color:var(--sc-color-text-muted, inherit)'
    );
    root.replaceChildren(note);
  };

  const paint = (): void => {
    frame = undefined;
    if (disposed || failed || !visible) {
      return;
    }
    stale = false;
    try {
      const rows = data.rows();
      const state = bookState(rows, data.total());
      painted.bid = [];
      painted.ask = [];
      if (state.kind !== 'book') {
        if (root.dataset['state'] !== state.kind) {
          message(state.kind === 'empty' ? EMPTY_TEXT : SELECT_TEXT, state.kind);
        }
      } else {
        if (table === undefined) {
          buildTable();
        }
        const model = bookModel(rows, levels, sizeBar, ordersBound);
        const stillALevel = (r: SlotRow): boolean =>
          r.key === selected && (hasSize(r, 'bidSize') || hasSize(r, 'askSize'));
        if (selected !== undefined && !rows.some(stillALevel)) {
          // The selected level left the BOOK (traded away, or a link change), not merely the levels
          // shown (it may sit beyond the `levels` cap): the selection goes too.
          selected = undefined;
          ctx.selection.report(null);
        }
        const colors = bookColors(ctx);
        const depth = Math.max(model.bids.length, model.asks.length);
        // Rows change only at the tail, so the rows a user is pressing or focused on stay in place.
        while (rowsOut.length < depth) {
          addRow();
        }
        const focusWasInBook = focusInBook();
        while (rowsOut.length > depth) {
          rowsOut.pop()?.tr.remove();
        }
        for (let i = 0; i < depth; i++) {
          const row = rowsOut[i];
          if (row) {
            fill(row.bid, 'bid', model.bids[i], colors.bid);
            fill(row.ask, 'ask', model.asks[i], colors.ask);
          }
          painted.bid[i] = model.bids[i]?.row;
          painted.ask[i] = model.asks[i]?.row;
        }
        if (spreadCell) {
          setText(spreadCell, model.spread === undefined ? '' : `Spread ${model.spread}`);
        }
        settleCursor();
        for (const [i, row] of rowsOut.entries()) {
          for (const side of SIDES) {
            const tabIndex = side === cursor.side && i === cursor.index ? 0 : -1;
            if (row[side].button.tabIndex !== tabIndex) {
              row[side].button.tabIndex = tabIndex;
            }
          }
        }
        // Focus was inside the book but its button emptied or was removed: keep it on the cursor's
        // button (without scrolling the panel), never let it fall to the page.
        if (
          focusWasInBook &&
          !(
            document.activeElement instanceof HTMLButtonElement &&
            root.contains(document.activeElement) &&
            !document.activeElement.hidden
          )
        ) {
          buttonAt(cursor.side, cursor.index)?.focus({ preventScroll: true });
        }
      }
      setAttr(root, 'data-state', state.kind);
      // A paint counter, read by the dev-harness browser spec to tell a live feed from a mount.
      element.dataset['scPaints'] = String(Number(element.dataset['scPaints'] ?? '0') + 1);
    } catch (error) {
      failed = true;
      ctx.reportProblem({
        title: 'The order book could not draw its data.',
        detail: error instanceof Error ? error.message : String(error),
      });
    }
  };

  /** Whether a level button has focus. */
  const focusInBook = (): boolean => {
    const active = document.activeElement;
    return active instanceof HTMLButtonElement && root.contains(active);
  };

  const schedule = (): void => {
    stale = true;
    if (frame === undefined && !disposed) {
      frame = requestAnimationFrame(paint);
    }
  };

  /** Select (or clear) the level at a side and index, as painted. */
  const toggleAt = (side: Side, index: number): boolean => {
    const row = painted[side][index];
    if (row === undefined) {
      return false;
    }
    selected = selected === row.key ? undefined : row.key;
    ctx.selection.report(selected === undefined ? null : row);
    schedule();
    return true;
  };

  /** Where a cell sits: its side and level index, from the persistent row it belongs to. */
  const positionOf = (target: EventTarget | null): { side: Side; index: number } | undefined => {
    if (!(target instanceof Element)) {
      return undefined;
    }
    const tr = target.closest('tr.sc-fin-ob__level');
    const index = rowsOut.findIndex((r) => r.tr === tr);
    if (index < 0) {
      return undefined;
    }
    const row = rowsOut[index];
    if (!row) {
      return undefined;
    }
    for (const side of SIDES) {
      const cells = row[side];
      if ([cells.price, cells.size, cells.orders].some((c) => c?.contains(target))) {
        return { side, index };
      }
    }
    return undefined;
  };

  // ONE activation path: the click. A mouse click on any cell of a level, and the button's own click
  // from Enter, Space, a screen reader's press or voice control (all `detail` 0), land here.
  const onClick = (event: MouseEvent): void => {
    if (event.detail > 1) {
      return; // the second click of a double-click: one press of the level, one toggle
    }
    const at = positionOf(event.target);
    if (at && toggleAt(at.side, at.index)) {
      cursor = at;
    }
  };

  const onKey = (event: KeyboardEvent): void => {
    const at = positionOf(event.target);
    if (!at) {
      return;
    }
    const move = (side: Side, index: number): void => {
      const button = buttonAt(side, index);
      if (button) {
        cursor = { side, index };
        for (const row of rowsOut) {
          for (const s of SIDES) {
            row[s].button.tabIndex = -1;
          }
        }
        button.tabIndex = 0;
        button.focus();
      }
    };
    switch (event.key) {
      case 'ArrowDown':
        event.preventDefault();
        move(at.side, at.index + 1);
        return;
      case 'ArrowUp':
        event.preventDefault();
        move(at.side, at.index - 1);
        return;
      case 'ArrowLeft':
      case 'ArrowRight': {
        // Switch sides at the same level, or the other side's last level when it is shorter.
        event.preventDefault();
        const other: Side = event.key === 'ArrowLeft' ? 'bid' : 'ask';
        const count = painted[other].filter((r) => r !== undefined).length;
        if (count > 0) {
          move(other, Math.min(at.index, count - 1));
        }
        return;
      }
      default:
        return;
    }
  };
  /** Focus that arrives any way (Tab, a click, a screen reader) moves the one tab stop with it. */
  const onFocusIn = (event: FocusEvent): void => {
    const at = positionOf(event.target);
    if (at && painted[at.side][at.index] !== undefined) {
      cursor = at;
      for (const row of rowsOut) {
        for (const s of SIDES) {
          row[s].button.tabIndex = row === rowsOut[at.index] && s === at.side ? 0 : -1;
        }
      }
    }
  };
  root.addEventListener('click', onClick);
  root.addEventListener('keydown', onKey);
  root.addEventListener('focusin', onFocusIn);

  const offs = [
    data.onChange(schedule),
    ctx.settings.watch(BID_COLOR, schedule),
    ctx.settings.watch(ASK_COLOR, schedule),
    ctx.theme.onChange(schedule),
    ctx.visibility.onChange((now) => {
      visible = now;
      if (now && stale) {
        schedule();
      }
    }),
  ];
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
      root.removeEventListener('click', onClick);
      root.removeEventListener('keydown', onKey);
      root.removeEventListener('focusin', onFocusIn);
      root.remove();
    },
  };
}
