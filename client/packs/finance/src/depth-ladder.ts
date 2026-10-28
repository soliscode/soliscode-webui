/**
 * `finance.depth-ladder`: a price ladder for one instrument, a fixed column of prices one tick apart
 * with the bid and ask sizes, the last trade and the volume at each price (#298;
 * docs/design/features/packs/finance-depth-ladder.md).
 *
 * Built on the public contract only, and read-only BY CONSTRUCTION: the mount receives the pack's
 * narrowed context (`read-only-context.ts`), which has no `selection` and only `get`/`watch` of the
 * settings. The ladder model (`ladder-model.ts`) is pure; this module is the DOM: `n` rows created
 * when `n` changes and updated in place otherwise, text and attributes written only on change.
 */
import type { MountPanel, PanelInstance } from '@soliscode/panel-sdk';

import { EMPTY_TEXT, SELECT_TEXT, bookState } from './book-state.js';
import { isPlainDecimal } from './decimal.js';
import { toText } from './exact.js';
import {
  INITIAL_CENTER,
  ROW_HEIGHT,
  cellText,
  centered,
  key,
  ladderBook,
  pageTicks,
  priceLabel,
  priorGrid,
  recenter,
  rowsShown,
  scrolled,
  shownPrices,
  tickOption,
  wheelTicks,
  type CenterState,
  type Exact,
  type LadderBook,
} from './ladder-model.js';
import { narrowContext, type ReadOnlyContext } from './read-only-context.js';
import { sideColors, type SideColors } from './side-colors.js';

export const BID_COLOR = 'finance.depthLadder.bidColor';
export const ASK_COLOR = 'finance.depthLadder.askColor';
export const UNPLOTTABLE_TEXT = 'This book cannot be laddered';
export const SPAN_TEXT = 'This book cannot be laddered: set tickSize';
/** The bar's fixed height, in px: one line of caption and the "Center" control. */
export const BAR_HEIGHT = 24;
const ROW_HEIGHT_TOKEN = '--sc-row-height';

export interface LadderOptions {
  readonly levels: number;
  /** The given tick, or `undefined` to derive it from the data. */
  readonly tick: Exact | undefined;
  /** A non-empty `tickSize` that is not a positive decimal: derived, and the caption says so. */
  readonly invalidTick: boolean;
  readonly autoCenter: boolean;
  readonly volumeColumn: boolean;
}

/** The options, each read through a guard: a config value is not trusted to fit its declaration. */
export function ladderOptions(options: Readonly<Record<string, unknown>>): LadderOptions {
  const levels = options['levels'];
  const tickSize = options['tickSize'];
  const autoCenter = options['autoCenter'];
  const volumeColumn = options['volumeColumn'];
  const tick = tickOption(tickSize);
  return {
    levels:
      typeof levels === 'number' && Number.isInteger(levels)
        ? Math.min(Math.max(levels, 5), 101)
        : 25,
    tick,
    invalidTick: typeof tickSize === 'string' && tickSize !== '' && tick === undefined,
    autoCenter: typeof autoCenter === 'boolean' ? autoCenter : true,
    volumeColumn: typeof volumeColumn === 'boolean' ? volumeColumn : true,
  };
}

/** The bid and ask colours: a colour setting, else the theme's chart up/down tokens, else a fallback. */
function ladderColors(ctx: Pick<ReadOnlyContext, 'settings' | 'theme'>): SideColors {
  return sideColors(ctx, BID_COLOR, ASK_COLOR);
}

/** The row height: the density axis's `--sc-row-height` (a positive px length), else 20 px. */
export function rowHeightOf(ctx: Pick<ReadOnlyContext, 'theme'>): number {
  const value = ctx.theme.token(ROW_HEIGHT_TOKEN);
  const length = value?.trim().endsWith('px') === true ? value.trim().slice(0, -2) : '';
  const px = isPlainDecimal(length) ? Number(length) : Number.NaN;
  return Number.isFinite(px) && px >= 1 ? px : ROW_HEIGHT;
}

/** The caption, the tick first so an ellipsis cuts the symbol, not the tick. */
function captionText(
  book: Extract<LadderBook, { kind: 'plot' }>,
  symbol: string,
  invalidTick: boolean
): string {
  const note = book.derived
    ? invalidTick
      ? ' (derived: tickSize is not a positive decimal)'
      : ' (derived)'
    : '';
  return `tick ${toText(book.tick)}${note} · Depth ladder for ${symbol}`;
}

// Static: no value is ever interpolated into it (colours reach CSS as custom properties, through the
// CSSOM, one property at a time).
const STYLESHEET = `
.sc-fin-dl{height:100%;overflow:hidden;display:flex;flex-direction:column;font-variant-numeric:tabular-nums;outline-offset:-2px}
.sc-fin-dl__bar{flex:0 0 ${String(BAR_HEIGHT)}px;height:${String(BAR_HEIGHT)}px;display:flex;align-items:center;gap:8px;padding:0 6px;overflow:hidden;box-sizing:border-box}
.sc-fin-dl__caption{flex:1 1 auto;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.sc-fin-dl__center{flex:0 0 auto}
.sc-fin-dl__message{padding:8px;color:var(--sc-color-text-muted, inherit)}
.sc-fin-dl__table{width:100%;border-collapse:collapse;table-layout:fixed}
.sc-fin-dl__table th,.sc-fin-dl__table td{height:var(--sc-fin-dl-row);line-height:var(--sc-fin-dl-row);max-height:var(--sc-fin-dl-row);padding:0 6px;overflow:hidden;white-space:nowrap;text-overflow:ellipsis;text-align:right;box-sizing:border-box}
.sc-fin-dl__table .sc-fin-dl__price{text-align:center}
.sc-fin-dl__table tr[data-best-bid] .sc-fin-dl__bid{background:color-mix(in srgb, var(--sc-fin-dl-bid) 28%, transparent)}
.sc-fin-dl__table tr[data-best-ask] .sc-fin-dl__ask{background:color-mix(in srgb, var(--sc-fin-dl-ask) 28%, transparent)}
.sc-fin-dl__table tr[data-last] .sc-fin-dl__price{font-weight:600;outline:1px solid currentColor;outline-offset:-1px}
`;

type Column = 'volume' | 'bid' | 'price' | 'ask';
const HEADINGS: Record<Column, string> = {
  volume: 'Volume',
  bid: 'Bid',
  price: 'Price',
  ask: 'Ask',
};

interface RowNodes {
  readonly tr: HTMLTableRowElement;
  readonly cells: Readonly<Record<Column, HTMLTableCellElement | undefined>>;
}

type State = 'book' | 'select' | 'empty' | 'unplottable';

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

function setProperty(node: HTMLElement, name: string, value: string): void {
  if (node.style.getPropertyValue(name) !== value) {
    node.style.setProperty(name, value);
  }
}

let captionIds = 0;

/** The mount. */
export function depthLadderMount(): MountPanel {
  return (element, ctx) => mount(element, narrowContext(ctx));
}

function mount(element: HTMLElement, ctx: ReadOnlyContext): PanelInstance {
  const data = ctx.data;
  if (data.mode !== 'rows') {
    ctx.reportProblem({ title: 'A depth ladder needs a rows feed.' });
    return { dispose: () => undefined };
  }
  const options = ladderOptions(ctx.options);
  const columns: Column[] = [
    ...(options.volumeColumn && ctx.bound('volume') ? (['volume'] as const) : []),
    'bid',
    'price',
    'ask',
  ];

  const root = document.createElement('div');
  root.className = 'sc-fin-dl';
  root.tabIndex = 0;
  root.setAttribute('role', 'group');
  root.setAttribute('aria-label', 'Depth ladder');
  const style = document.createElement('style');
  style.textContent = STYLESHEET;
  const bar = document.createElement('div');
  bar.className = 'sc-fin-dl__bar';
  const caption = document.createElement('span');
  caption.className = 'sc-fin-dl__caption';
  caption.id = `sc-fin-dl-caption-${String(++captionIds)}`;
  const center = document.createElement('button');
  center.type = 'button';
  center.className = 'sc-fin-dl__center';
  center.textContent = 'Center';
  center.style.setProperty('display', 'none');
  bar.append(caption, center);
  const message = document.createElement('div');
  message.className = 'sc-fin-dl__message';
  const table = document.createElement('table');
  table.className = 'sc-fin-dl__table';
  table.setAttribute('aria-labelledby', caption.id);
  const head = document.createElement('thead');
  const headRow = document.createElement('tr');
  for (const column of columns) {
    const th = document.createElement('th');
    th.scope = 'col';
    th.className = `sc-fin-dl__${column}`;
    th.textContent = HEADINGS[column];
    headRow.append(th);
  }
  head.append(headRow);
  const body = document.createElement('tbody');
  body.className = 'sc-fin-dl__rows';
  table.append(head, body);
  root.append(style, bar, message, table);
  element.replaceChildren(root);

  let rowNodes: RowNodes[] = [];
  let state: State | undefined;
  let centerState: CenterState = INITIAL_CENTER;
  /** The book on screen (book state only): what scrolling and "Center" act on. */
  let shown: Extract<LadderBook, { kind: 'plot' }> | undefined;
  let n = 0;
  let rowHeight = ROW_HEIGHT;
  let wheel = 0;
  let frame: number | undefined;
  let stale = true;
  let visible = ctx.visibility.visible;
  let disposed = false;
  let failed = false;

  const createRow = (): RowNodes => {
    const tr = document.createElement('tr');
    tr.className = 'sc-fin-dl__row';
    const cells: Partial<Record<Column, HTMLTableCellElement>> = {};
    for (const column of columns) {
      const td = document.createElement('td');
      td.className = `sc-fin-dl__${column}`;
      cells[column] = td;
      tr.append(td);
    }
    return { tr, cells: cells as RowNodes['cells'] };
  };

  const show = (next: State, text: string): void => {
    setText(message, text);
    if (next === state) {
      return;
    }
    state = next;
    setAttr(root, 'data-state', next);
    message.style.setProperty('display', next === 'book' ? 'none' : '');
    table.style.setProperty('display', next === 'book' ? '' : 'none');
    if (next !== 'book') {
      shown = undefined;
      setText(caption, '');
      setProperty(center, 'display', 'none');
    }
  };

  /** The rows shown for the root's height less the bar and the header (both fixed). */
  const layout = (levels: number): number => {
    rowHeight = rowHeightOf(ctx);
    setProperty(root, '--sc-fin-dl-row', `${String(rowHeight)}px`);
    // 0 is an unlaid-out (or hidden) root: unmeasured. A laid-out root has a height.
    const height = root.clientHeight;
    return rowsShown(
      height > 0 ? Math.max(0, height - BAR_HEIGHT - rowHeight) : undefined,
      levels,
      rowHeight
    );
  };

  const render = (book: Extract<LadderBook, { kind: 'plot' }>, symbol: string): void => {
    const anchor = centerState.anchor;
    if (anchor === undefined) {
      return;
    }
    if (rowNodes.length !== n) {
      rowNodes = Array.from({ length: n }, createRow);
      body.replaceChildren(...rowNodes.map((r) => r.tr));
    }
    const colors = ladderColors(ctx);
    setProperty(root, '--sc-fin-dl-bid', colors.bid);
    setProperty(root, '--sc-fin-dl-ask', colors.ask);
    setText(caption, captionText(book, symbol, options.invalidTick));
    setAttr(root, 'aria-label', `Depth ladder for ${symbol}`);
    setProperty(center, 'display', centerState.suspended || !options.autoCenter ? '' : 'none');
    const bestBid = book.bestBid === undefined ? undefined : key(book.bestBid);
    const bestAsk = book.bestAsk === undefined ? undefined : key(book.bestAsk);
    shownPrices(anchor, book.tick, n).forEach((price, i) => {
      const nodes = rowNodes[i];
      if (nodes === undefined) {
        return;
      }
      const k = key(price);
      const row = book.rows.get(k);
      const label = priceLabel(price, book.scale);
      setAttr(nodes.tr, 'data-price', label);
      setAttr(nodes.tr, 'data-best-bid', k === bestBid ? '' : undefined);
      setAttr(nodes.tr, 'data-best-ask', k === bestAsk ? '' : undefined);
      setAttr(nodes.tr, 'data-last', row?.last === true ? '' : undefined);
      const { volume, bid, ask } = nodes.cells;
      if (nodes.cells.price) {
        setText(nodes.cells.price, label);
      }
      if (volume) {
        setText(volume, row ? cellText(row.volume) : '');
      }
      if (bid) {
        setText(bid, row ? cellText(row.bid) : '');
      }
      if (ask) {
        setText(ask, row ? cellText(row.ask) : '');
      }
    });
  };

  const paint = (): void => {
    frame = undefined;
    if (disposed || failed || !visible) {
      return;
    }
    stale = false;
    try {
      const rows = data.rows();
      const book = bookState(rows, data.total());
      if (book.kind === 'empty') {
        show('empty', EMPTY_TEXT);
      } else if (book.kind === 'select') {
        show('select', SELECT_TEXT);
      } else {
        const ladder = ladderBook(rows, options.tick, priorGrid(centerState, book.symbol));
        if (ladder.kind === 'unplottable') {
          if (ladder.reason === 'span') {
            // Keep the refinement until a link change (a noisy feed stays unplottable rather than
            // flicker); on a new symbol, its grid with no anchor, so its first plottable book centers.
            centerState =
              centerState.symbol === book.symbol
                ? { ...centerState, grid: ladder.grid }
                : { anchor: undefined, symbol: book.symbol, grid: ladder.grid, suspended: false };
          }
          show('unplottable', ladder.reason === 'span' ? SPAN_TEXT : UNPLOTTABLE_TEXT);
        } else {
          n = layout(options.levels);
          centerState = recenter(centerState, book.symbol, ladder, n, options.autoCenter);
          show('book', '');
          shown = ladder;
          render(ladder, book.symbol);
        }
      }
      // A paint counter, as every finance panel keeps (browser specs read it to tell a live feed from
      // a mount).
      element.dataset['scPaints'] = String(Number(element.dataset['scPaints'] ?? '0') + 1);
    } catch (error) {
      failed = true;
      ctx.reportProblem({
        title: 'The depth ladder could not draw its data.',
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

  /** Moves the anchor `ticks` (positive: up) and suspends auto-center; book state only. */
  const scrollBy = (ticks: number): void => {
    if (shown === undefined || ticks === 0) {
      return;
    }
    centerState = scrolled(centerState, ticks, shown.tick);
    schedule();
  };

  const onWheel = (event: WheelEvent): void => {
    // Ctrl+wheel (and a trackpad pinch) is the browser's zoom: left alone.
    // A horizontal swipe (no deltaY) is left alone too: the macOS back-swipe, a parent's scroll.
    if (disposed || event.ctrlKey || event.deltaY === 0 || shown === undefined) {
      return;
    }
    event.preventDefault();
    const result = wheelTicks(wheel, event.deltaY, event.deltaMode, n, rowHeight);
    wheel = result.accumulated;
    scrollBy(result.ticks);
  };
  const onKey = (event: KeyboardEvent): void => {
    if (disposed || shown === undefined || event.target !== root) {
      return;
    }
    const ticks =
      event.key === 'ArrowUp'
        ? 1
        : event.key === 'ArrowDown'
          ? -1
          : event.key === 'PageUp'
            ? pageTicks(n)
            : event.key === 'PageDown'
              ? -pageTicks(n)
              : 0;
    if (ticks !== 0) {
      event.preventDefault();
      scrollBy(ticks);
    }
  };
  const onCenter = (): void => {
    if (disposed || shown === undefined) {
      return;
    }
    centerState = centered(centerState, shown.focus);
    wheel = 0;
    // With auto-center on the control hides itself: focus moves to the ladder so the keys keep
    // working. With it off the control stays, and keeps focus (a second Enter centers again).
    if (options.autoCenter) {
      root.focus({ preventScroll: true });
    }
    schedule();
  };
  root.addEventListener('wheel', onWheel, { passive: false });
  root.addEventListener('keydown', onKey);
  center.addEventListener('click', onCenter);

  const resize =
    typeof ResizeObserver === 'undefined'
      ? undefined
      : new ResizeObserver(() => {
          schedule();
        });
  resize?.observe(root);

  const offs = [
    data.onChange(schedule),
    ctx.settings.watch(BID_COLOR, schedule),
    ctx.settings.watch(ASK_COLOR, schedule),
    // A density change alters the row height without resizing anything: the paint re-reads it.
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
      resize?.disconnect();
      root.removeEventListener('wheel', onWheel);
      root.removeEventListener('keydown', onKey);
      center.removeEventListener('click', onCenter);
      root.remove();
    },
  };
}
