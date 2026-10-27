/**
 * `finance.order-book`: one instrument's bid and ask levels side by side, best at the top, with the
 * spread and a size bar per level (#295; docs/design/features/packs/finance-order-book.md).
 *
 * Built on the public contract only. Whether the rows are one instrument's whole book is the shared
 * draw rule (`bookState`), since a pack panel has no link state. Rendering is plain DOM styled with the
 * theme's CSS variables, so a theme change restyles it with no repaint; the colour settings and the
 * theme's up/down tokens are re-read on change.
 */
import type { MountPanel, PanelContext, PanelInstance, SlotRow } from '@soliscode/panel-sdk';

import { bookState } from './book-state.js';
import { bookModel, type Level, type SizeBar } from './order-book-model.js';

export const BID_COLOR = 'finance.orderBook.bidColor';
export const ASK_COLOR = 'finance.orderBook.askColor';
const FALLBACK_BID = '#1ea672';
const FALLBACK_ASK = '#dc2626';

export const SELECT_TEXT = 'Select an instrument';
export const EMPTY_TEXT = 'No order book for this instrument';

/** The bid and ask colours: a setting when set, else the theme's chart up/down tokens. */
export function bookColors(ctx: PanelContext): { bid: string; ask: string } {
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
    bid: pick(BID_COLOR, ['--sc-chart-up', '--sc-up'], FALLBACK_BID),
    ask: pick(ASK_COLOR, ['--sc-chart-down', '--sc-down'], FALLBACK_ASK),
  };
}

function sizeBarOption(value: unknown): SizeBar {
  return value === 'cumulative' || value === 'none' ? value : 'level';
}

function levelsOption(value: unknown): number {
  return typeof value === 'number' && Number.isInteger(value) && value >= 1
    ? Math.min(value, 50)
    : 10;
}

const sizeFormat = new Intl.NumberFormat();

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
  'font-family:var(--sc-font-family, inherit)',
  'font-size:var(--sc-font-size, 13px)',
  'color:var(--sc-color-text, inherit)',
  'font-variant-numeric:tabular-nums',
].join(';');

/** The mount. */
export function orderBookMount(): MountPanel {
  return (element, ctx) => mount(element, ctx);
}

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

  let selected: string | undefined;
  let frame: number | undefined;
  let stale = true;
  let visible = ctx.visibility.visible;
  let disposed = false;
  let failed = false;

  const levelCell = (
    level: Level | undefined,
    side: 'bid' | 'ask',
    color: string
  ): HTMLElement[] => {
    const cells: HTMLElement[] = [];
    const price = el('td', `sc-fin-ob__price sc-fin-ob__price--${side}`, level?.price ?? '');
    price.style.color = color;
    const size = el('td', 'sc-fin-ob__size', level?.sizeText ?? '');
    size.style.position = 'relative';
    if (level && level.bar > 0) {
      const bar = el('span', 'sc-fin-ob__bar');
      const pct = `${(level.bar * 100).toFixed(1)}%`;
      bar.dataset['bar'] = pct;
      bar.setAttribute(
        'style',
        `position:absolute;top:1px;bottom:1px;${side === 'bid' ? 'right' : 'left'}:0;width:${pct};` +
          `background:${color};opacity:0.18;pointer-events:none`
      );
      size.prepend(bar);
    }
    const orders = ordersBound[side]
      ? el(
          'td',
          'sc-fin-ob__orders',
          level?.orders === undefined ? '' : sizeFormat.format(level.orders)
        )
      : undefined;
    for (const cell of [price, size, orders]) {
      if (cell) {
        cell.style.padding = '0 6px';
        cell.style.textAlign = 'right';
        cell.style.height = 'var(--sc-row-height, 22px)';
      }
    }
    if (side === 'bid') {
      cells.push(...(orders ? [orders] : []), size, price);
    } else {
      cells.push(price, size, ...(orders ? [orders] : []));
    }
    if (level) {
      for (const cell of cells) {
        cell.dataset['key'] = level.row.key;
        cell.style.cursor = 'pointer';
        if (level.row.key === selected) {
          cell.style.background = 'var(--sc-color-selected, rgba(0,0,0,0.08))';
          cell.classList.add('sc-fin-ob__cell--selected');
        }
      }
      // The keyboard's way in: the price cell is a toggle button (Tab to it, Enter or Space selects).
      price.tabIndex = 0;
      price.setAttribute('role', 'button');
      price.setAttribute('aria-pressed', String(level.row.key === selected));
      price.setAttribute('aria-label', `${side === 'bid' ? 'Bid' : 'Ask'} ${level.price}`);
    }
    return cells;
  };

  const message = (text: string, kind: string): void => {
    const note = el('div', `sc-fin-ob__message sc-fin-ob__message--${kind}`, text);
    note.setAttribute(
      'style',
      'padding:16px;text-align:center;color:var(--sc-color-text-muted, inherit)'
    );
    root.replaceChildren(note);
  };

  /** The rows by key, as last painted: what a click selects. */
  let painted = new Map<string, SlotRow>();

  const paint = (): void => {
    frame = undefined;
    if (disposed || failed || !visible) {
      return;
    }
    stale = false;
    try {
      const rows = data.rows();
      const state = bookState(rows, data.total());
      painted = new Map();
      if (state.kind === 'empty') {
        message(EMPTY_TEXT, 'empty');
      } else if (state.kind === 'select') {
        message(SELECT_TEXT, 'select');
      } else {
        const model = bookModel(rows, levels, sizeBar, ordersBound);
        const colors = bookColors(ctx);
        const table = el('table', 'sc-fin-ob__table');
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
        const spreadCell = el(
          'td',
          'sc-fin-ob__spread',
          model.spread === undefined ? '' : `Spread ${model.spread}`
        );
        spreadCell.colSpan = labels.length;
        spreadCell.setAttribute(
          'style',
          'padding:2px 6px;text-align:center;color:var(--sc-color-text-muted, inherit)'
        );
        spreadRow.append(spreadCell);
        head.append(spreadRow);
        const body = el('tbody', 'sc-fin-ob__levels');
        const depth = Math.max(model.bids.length, model.asks.length);
        for (let i = 0; i < depth; i++) {
          const tr = el('tr', 'sc-fin-ob__level');
          const bid = model.bids[i];
          const ask = model.asks[i];
          tr.append(...levelCell(bid, 'bid', colors.bid), ...levelCell(ask, 'ask', colors.ask));
          body.append(tr);
          for (const level of [bid, ask]) {
            if (level) {
              painted.set(level.row.key, level.row);
            }
          }
        }
        table.append(head, body);
        // A paint replaces the DOM, many times a second: put keyboard focus back on the same level.
        const focused =
          document.activeElement instanceof HTMLElement && root.contains(document.activeElement)
            ? document.activeElement.dataset['key']
            : undefined;
        root.replaceChildren(table);
        if (focused !== undefined) {
          for (const button of root.querySelectorAll<HTMLElement>('[role="button"]')) {
            if (button.dataset['key'] === focused) {
              button.focus();
            }
          }
        }
      }
      root.dataset['state'] = state.kind;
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

  const schedule = (): void => {
    stale = true;
    if (frame === undefined && !disposed) {
      frame = requestAnimationFrame(paint);
    }
  };

  const toggle = (target: EventTarget | null): boolean => {
    const cell = target instanceof Element ? target.closest('[data-key]') : null;
    const key = cell instanceof HTMLElement ? cell.dataset['key'] : undefined;
    const row = key === undefined ? undefined : painted.get(key);
    if (key === undefined || row === undefined) {
      return false;
    }
    selected = selected === key ? undefined : key;
    ctx.selection.report(selected === undefined ? null : row);
    schedule();
    return true;
  };
  const onClick = (event: MouseEvent): void => {
    toggle(event.target);
  };
  const onKey = (event: KeyboardEvent): void => {
    if ((event.key === 'Enter' || event.key === ' ') && toggle(event.target)) {
      event.preventDefault(); // Space would otherwise scroll the panel
    }
  };
  root.addEventListener('click', onClick);
  root.addEventListener('keydown', onKey);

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
      root.remove();
    },
  };
}
