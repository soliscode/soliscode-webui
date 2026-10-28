/**
 * `finance.time-and-sales`: a trade tape, newest first, each price coloured by its tick (#297;
 * docs/design/features/packs/finance-time-and-sales.md).
 *
 * Built on the public contract only, and read-only BY CONSTRUCTION: the mount receives the pack's
 * narrowed context (`read-only-context.ts`), which has no `selection` and only `get`/`watch` of the
 * settings. Rendering is plain DOM, one row per row KEY, reused across paints and moved only when the
 * order changes; text, attributes and colours are written only when they change.
 */
import type { MountPanel, PanelInstance, SlotValue } from '@soliscode/panel-sdk';

import { priceText, sizeText } from './order-book-model.js';
import { narrowContext, type ReadOnlyContext } from './read-only-context.js';
import { sideColors, type SideColors } from './side-colors.js';
import { tapeModel, type Trade } from './tape-model.js';

export const UP_COLOR = 'finance.timeAndSales.upColor';
export const DOWN_COLOR = 'finance.timeAndSales.downColor';
export const EMPTY_TEXT = 'No trades to show';
const MAX_ROWS = 200;

export interface TapeOptions {
  readonly rows: number;
  readonly largeSize: number;
  readonly symbolColumn: boolean;
}

/** The options, each read through a guard: a config value is not trusted to fit its declaration. */
export function tapeOptions(options: Readonly<Record<string, unknown>>): TapeOptions {
  const rows = options['rows'];
  const largeSize = options['largeSize'];
  const symbolColumn = options['symbolColumn'];
  return {
    rows:
      typeof rows === 'number' && Number.isInteger(rows)
        ? Math.min(Math.max(rows, 1), MAX_ROWS)
        : 50,
    largeSize:
      typeof largeSize === 'number' && Number.isSafeInteger(largeSize) && largeSize >= 0
        ? largeSize
        : 0,
    symbolColumn: typeof symbolColumn === 'boolean' ? symbolColumn : true,
  };
}

/** The up and down colours: a colour setting, else the theme's chart up/down tokens, else a fallback. */
export function tapeColors(ctx: Pick<ReadOnlyContext, 'settings' | 'theme'>): {
  up: string;
  down: string;
} {
  const colors: SideColors = sideColors(ctx, UP_COLOR, DOWN_COLOR);
  return { up: colors.bid, down: colors.ask };
}

const pad = (n: number, width: number): string => String(n).padStart(width, '0');

/**
 * A trade time as `HH:MM:SS.mmm` in local time. The value is epoch MICROSECONDS, floored to
 * milliseconds (the shell's own rule, value-format.ts: `-1` µs is the millisecond before the epoch);
 * a missing, non-finite or out-of-range value is blank.
 */
export function formatTime(value: SlotValue | undefined): string {
  if (typeof value !== 'number' || !Number.isFinite(value)) {
    return '';
  }
  const date = new Date(Math.floor(value / 1000));
  if (Number.isNaN(date.getTime())) {
    return '';
  }
  return `${pad(date.getHours(), 2)}:${pad(date.getMinutes(), 2)}:${pad(date.getSeconds(), 2)}.${pad(date.getMilliseconds(), 3)}`;
}

const ROOT_STYLE = 'height:100%;overflow:auto;font-variant-numeric:tabular-nums';
const CELL_STYLE = 'padding:1px 6px;text-align:right;white-space:nowrap';
const CAPTION_STYLE =
  'position:absolute;width:1px;height:1px;overflow:hidden;clip:rect(0 0 0 0);white-space:nowrap';

type Column = 'time' | 'symbol' | 'price' | 'size' | 'side';
const HEADINGS: Record<Column, string> = {
  time: 'Time',
  symbol: 'Symbol',
  price: 'Price',
  size: 'Size',
  side: 'Side',
};

interface RowNodes {
  readonly tr: HTMLTableRowElement;
  readonly cells: Readonly<Record<Column, HTMLTableCellElement | undefined>>;
}

function setText(node: HTMLElement, text: string): void {
  if (node.textContent !== text) {
    node.textContent = text;
  }
}

function setAttr(node: HTMLElement, name: string, value: string | undefined): void {
  if (value === undefined) {
    if (node.hasAttribute(name)) {
      node.removeAttribute(name);
    }
  } else if (node.getAttribute(name) !== value) {
    node.setAttribute(name, value);
  }
}

/** The mount. */
export function timeAndSalesMount(): MountPanel {
  return (element, ctx) => mount(element, narrowContext(ctx));
}

function mount(element: HTMLElement, ctx: ReadOnlyContext): PanelInstance {
  const data = ctx.data;
  if (data.mode !== 'rows') {
    ctx.reportProblem({ title: 'A time and sales tape needs a rows feed.' });
    return { dispose: () => undefined };
  }
  const options = tapeOptions(ctx.options);
  const columns: Column[] = [
    'time',
    ...(options.symbolColumn ? (['symbol'] as const) : []),
    'price',
    'size',
    ...(ctx.bound('side') ? (['side'] as const) : []),
  ];

  const root = document.createElement('div');
  root.className = 'sc-fin-ts';
  root.setAttribute('style', ROOT_STYLE);
  const message = document.createElement('div');
  message.className = 'sc-fin-ts__message';
  message.setAttribute('style', 'padding:8px;color:var(--sc-color-text-muted, inherit)');
  const table = document.createElement('table');
  table.className = 'sc-fin-ts__table';
  table.setAttribute('style', 'width:100%;border-collapse:collapse');
  const caption = document.createElement('caption');
  caption.textContent = 'Time and sales';
  caption.setAttribute('style', CAPTION_STYLE);
  const head = document.createElement('thead');
  const headRow = document.createElement('tr');
  for (const column of columns) {
    const th = document.createElement('th');
    th.scope = 'col';
    th.textContent = HEADINGS[column];
    th.setAttribute('style', CELL_STYLE);
    headRow.append(th);
  }
  head.append(headRow);
  const body = document.createElement('tbody');
  body.className = 'sc-fin-ts__rows';
  table.append(caption, head, body);
  root.append(message, table);
  element.replaceChildren(root);

  const rowsByKey = new Map<string, RowNodes>();
  let state: 'tape' | 'empty' | undefined;
  let frame: number | undefined;
  let stale = true;
  let visible = ctx.visibility.visible;
  let disposed = false;
  let failed = false;

  const createRow = (): RowNodes => {
    const tr = document.createElement('tr');
    tr.className = 'sc-fin-ts__row';
    const cells: Partial<Record<Column, HTMLTableCellElement>> = {};
    for (const column of columns) {
      const td = document.createElement('td');
      td.className = `sc-fin-ts__${column}`;
      td.setAttribute('style', CELL_STYLE);
      cells[column] = td;
      tr.append(td);
    }
    return { tr, cells: cells as RowNodes['cells'] };
  };

  const fill = (nodes: RowNodes, trade: Trade, colors: { up: string; down: string }): void => {
    const { row } = trade;
    setAttr(nodes.tr, 'data-key', row.key);
    const sequence = row.get('sequence');
    setAttr(nodes.tr, 'data-sequence', sequence === undefined ? undefined : String(sequence));
    setAttr(nodes.tr, 'data-large', trade.large ? '' : undefined);
    nodes.tr.style.setProperty('font-weight', trade.large ? '600' : '');
    const { time, symbol, price, size, side } = nodes.cells;
    if (time) {
      setText(time, formatTime(row.get('time')));
    }
    if (symbol) {
      const value = row.get('symbol');
      setText(symbol, typeof value === 'string' ? value : '');
    }
    if (price) {
      setText(price, priceText(row.get('price')) ?? '');
      setAttr(price, 'data-tick', trade.tick);
      price.style.setProperty(
        'color',
        trade.tick === 'up' ? colors.up : trade.tick === 'down' ? colors.down : ''
      );
    }
    if (size) {
      setText(size, sizeText(row.get('size')));
    }
    if (side) {
      const value = row.get('side');
      setText(side, typeof value === 'string' ? value : '');
    }
  };

  const show = (next: 'tape' | 'empty'): void => {
    if (next === state) {
      return;
    }
    state = next;
    setAttr(root, 'data-state', next);
    message.style.setProperty('display', next === 'empty' ? '' : 'none');
    table.style.setProperty('display', next === 'tape' ? '' : 'none');
    setText(message, next === 'empty' ? EMPTY_TEXT : '');
  };

  const paint = (): void => {
    frame = undefined;
    if (disposed || failed || !visible) {
      return;
    }
    stale = false;
    try {
      const rows = data.rows();
      if (rows.length === 0) {
        show('empty');
      } else {
        show('tape');
        // The tick over the WHOLE window, then the cap: the oldest shown row ticks against an older
        // trade the cap hides.
        const shown = tapeModel(rows, options.largeSize).slice(0, options.rows);
        const colors = tapeColors(ctx);
        const keep = new Set<string>();
        shown.forEach((trade, i) => {
          keep.add(trade.row.key);
          let nodes = rowsByKey.get(trade.row.key);
          if (nodes === undefined) {
            nodes = createRow();
            rowsByKey.set(trade.row.key, nodes);
          }
          fill(nodes, trade, colors);
          const at = body.children[i];
          if (at !== nodes.tr) {
            body.insertBefore(nodes.tr, at ?? null);
          }
        });
        for (const [key, nodes] of rowsByKey) {
          if (!keep.has(key)) {
            nodes.tr.remove();
            rowsByKey.delete(key);
          }
        }
      }
      // A paint counter, as every finance panel keeps (browser specs read it to tell a live feed from a
      // mount; the tape's spec reads data-sequence instead).
      element.dataset['scPaints'] = String(Number(element.dataset['scPaints'] ?? '0') + 1);
    } catch (error) {
      failed = true;
      ctx.reportProblem({
        title: 'The time and sales tape could not draw its data.',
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
    ctx.settings.watch(UP_COLOR, schedule),
    ctx.settings.watch(DOWN_COLOR, schedule),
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
      root.remove();
    },
  };
}
