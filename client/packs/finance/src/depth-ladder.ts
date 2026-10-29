/**
 * `finance.depth-ladder`: a price ladder for one instrument, a fixed column of prices one tick apart
 * with the bid and ask sizes, the last trade and the volume at each price (#298;
 * docs/design/features/packs/finance-depth-ladder.md).
 *
 * Built on the public contract only. The mount receives the pack's narrowed context
 * (`read-only-context.ts`: no `selection`, only `get`/`watch` of the settings) plus contract 2's
 * `commands`, which the application maps (click to trade, #299, ADR-0048). With no mapping it trades
 * nothing. The ladder model (`ladder-model.ts`) is pure; this module is the DOM: `n` rows created when
 * `n` changes and updated in place otherwise, text and attributes written only on change.
 *
 * While the pointer is over the ladder, auto-center is PAUSED, so no price moves under it. A re-lay the
 * user did not cause (a link change, a resize, the tick refining) DISARMS trading until the pointer
 * leaves (`disarms` in the model), and a press and its release must land on the same cell at the same
 * price.
 */
import type {
  CommandOutcome,
  MountPanel2,
  PanelCommands,
  PanelInstance,
} from '@soliscode/panel-sdk';

import { EMPTY_TEXT, SELECT_TEXT, bookState } from './book-state.js';
import { isPlainDecimal, isPositiveDecimal } from './decimal.js';
import { toText } from './exact.js';
import {
  INITIAL_CENTER,
  ROW_HEIGHT,
  cellText,
  centered,
  disarms,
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
  type Layout,
} from './ladder-model.js';
import { narrowContext, type ReadOnlyContext } from './read-only-context.js';
import { sideColors, type SideColors } from './side-colors.js';

export const BID_COLOR = 'finance.depthLadder.bidColor';
export const ASK_COLOR = 'finance.depthLadder.askColor';
export const UNPLOTTABLE_TEXT = 'This book cannot be laddered';
export const SPAN_TEXT = 'This book cannot be laddered: set tickSize';
/** The bar's fixed height, in px: one line of caption and the "Center" control. */
export const BAR_HEIGHT = 24;
export const PAUSED_TEXT = 'Paused';
export const DISARMED_TEXT = 'Prices moved: move off the ladder and back to trade';
export const MOVED_TEXT = 'Prices moved, click again';
export const QUANTITY_TEXT = 'Enter a positive quantity';
/**
 * The backstop (round 5): a press this soon after a re-lay the user did not cause is refused, paused or
 * not. The pause and the disarm protect a pointer that is ALREADY over the ladder; this covers the
 * moment before it got there: a touch (no hover: the pointer enters with the tap), a fast entry, an
 * overlay lifting off a resting pointer.
 */
export const RELAY_GUARD_MS = 500;
/** The longest quantity the field sends, as the SDK's decimal intent param (ADR-0048 D1). */
const MAX_QUANTITY_LENGTH = 64;
const ROW_HEIGHT_TOKEN = '--sc-row-height';

export interface LadderOptions {
  readonly levels: number;
  /** The given tick, or `undefined` to derive it from the data. */
  readonly tick: Exact | undefined;
  /** A non-empty `tickSize` that is not a positive decimal: derived, and the caption says so. */
  readonly invalidTick: boolean;
  readonly autoCenter: boolean;
  readonly volumeColumn: boolean;
  /** The quantity field's starting value: a positive plain decimal, else empty. */
  readonly quantity: string;
}

/** A quantity the ladder will send: a positive plain decimal of at most 64 characters. */
function validQuantity(text: string): boolean {
  return text.length <= MAX_QUANTITY_LENGTH && isPositiveDecimal(text);
}

/** The options, each read through a guard: a config value is not trusted to fit its declaration. */
export function ladderOptions(options: Readonly<Record<string, unknown>>): LadderOptions {
  const levels = options['levels'];
  const tickSize = options['tickSize'];
  const autoCenter = options['autoCenter'];
  const volumeColumn = options['volumeColumn'];
  const quantity = options['quantity'];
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
    quantity: typeof quantity === 'string' && validQuantity(quantity) ? quantity : '',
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
.sc-fin-dl__paused{flex:0 0 auto;font-size:11px;opacity:.75}
.sc-fin-dl__status{flex:0 1 auto;min-width:0;max-width:45%;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.sc-fin-dl__qty{flex:0 0 auto;width:7ch;height:${String(BAR_HEIGHT - 6)}px;box-sizing:border-box;font:inherit;text-align:right}
.sc-fin-dl__table td[data-trade]{cursor:pointer}
.sc-fin-dl__table td[data-trade]:hover{outline:1px dashed currentColor;outline-offset:-2px}
.sc-fin-dl[data-disarmed] .sc-fin-dl__table td[data-trade]{cursor:not-allowed;opacity:.55}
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

/** The trading sides: a bid cell sends `buy`, an ask cell `sell` (ADR-0048 D4). */
const INTENT: Readonly<Record<'bid' | 'ask', 'buy' | 'sell'>> = { bid: 'buy', ask: 'sell' };
const SIDE_LABEL: Readonly<Record<'buy' | 'sell', string>> = { buy: 'Buy', sell: 'Sell' };

/** The mount: the narrowed context, plus the commands only this panel of the pack receives. */
export function depthLadderMount(): MountPanel2 {
  return (element, ctx) => mount(element, narrowContext(ctx), ctx.commands);
}

function mount(
  element: HTMLElement,
  ctx: ReadOnlyContext,
  commands: PanelCommands | undefined
): PanelInstance {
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
  const pausedLabel = document.createElement('span');
  pausedLabel.className = 'sc-fin-dl__paused';
  pausedLabel.textContent = PAUSED_TEXT;
  pausedLabel.style.setProperty('display', 'none');
  // Trading: decided once, at mount (`available` never turns true later; `send` is the fence).
  const tradeSides = {
    bid: commands?.available('buy') === true,
    ask: commands?.available('sell') === true,
  };
  const trading = tradeSides.bid || tradeSides.ask;
  const quantity = document.createElement('input');
  quantity.type = 'text';
  quantity.inputMode = 'decimal';
  quantity.className = 'sc-fin-dl__qty';
  quantity.setAttribute('aria-label', 'Order quantity');
  quantity.value = options.quantity;
  const status = document.createElement('span');
  status.className = 'sc-fin-dl__status';
  bar.append(caption, pausedLabel, ...(trading ? [status, quantity] : []), center);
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
  /** A pointer is over the ladder: auto-center holds the anchor (#299). */
  let paused = false;
  /**
   * The pointers over the ladder, by id (round 7): PAUSED while any is. Boundary events are per
   * pointer, so a finger's leave must not unpause under a mouse that still rests here.
   */
  const over = new Set<number>();
  /** Trading is allowed: false after a re-lay the user did not cause, while paused, until leave. */
  let armed = true;
  /** The last paint's layout, and the anchor the user's own input put in place since it. */
  let laidOut: Layout | undefined;
  let userAnchor: Exact | undefined;
  /** The symbol on screen (book state only): a click reads the PAINTED symbol, never `data.rows()`. */
  let shownSymbol: string | undefined;
  /** When the last re-lay the user did not cause was painted (the backstop's clock). */
  let relaidAt = Number.NEGATIVE_INFINITY;
  /** The press a click must match: its cell, its row's price and the symbol; `recent` per the backstop. */
  let pressed:
    | {
        pointerId: number;
        cell: Element;
        price: string | null;
        symbol: string | undefined;
        recent: boolean;
        /** Armed at the press (round 7): a press made on a disarmed ladder never trades. */
        armed: boolean;
      }
    | undefined;
  /**
   * The release (round 6): the gesture is judged as it stood at `pointerup`. A pointer that cannot
   * hover (a touch) gets `pointerleave` AFTER `pointerup` and BEFORE `click`, and the leave re-arms; so
   * whether the ladder was armed is taken here, and a disarm during the hold survives the leave.
   */
  let released:
    | {
        cell: Element | undefined;
        price: string | null;
        symbol: string | undefined;
        armed: boolean;
      }
    | undefined;
  /** The latest send: an older one settling later does not overwrite the status line. */
  let sends = 0;

  const createRow = (): RowNodes => {
    const tr = document.createElement('tr');
    tr.className = 'sc-fin-dl__row';
    const cells: Partial<Record<Column, HTMLTableCellElement>> = {};
    for (const column of columns) {
      const td = document.createElement('td');
      td.className = `sc-fin-dl__${column}`;
      if ((column === 'bid' || column === 'ask') && tradeSides[column]) {
        td.dataset['trade'] = INTENT[column];
      }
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
      shownSymbol = undefined;
      clearGesture(); // no gesture survives the rows it was made on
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
      let layoutNow: Layout = {
        state: book.kind,
        symbol: book.kind === 'book' ? book.symbol : undefined,
        tick: undefined,
        origin: undefined,
        anchor: undefined,
        n: 0,
        rowHeight,
        width: 0,
        columns: columns.join(','),
        top: 0,
        left: 0,
      };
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
          layoutNow = { ...layoutNow, state: 'unplottable' };
        } else {
          n = layout(options.levels);
          centerState = recenter(centerState, book.symbol, ladder, n, options.autoCenter, paused);
          show('book', '');
          shown = ladder;
          shownSymbol = book.symbol;
          render(ladder, book.symbol);
          layoutNow = {
            ...layoutNow,
            tick: ladder.tick,
            origin: ladder.origin,
            anchor: centerState.anchor,
            n,
            rowHeight,
          };
        }
      }
      // Geometry is read AFTER show() and render() have laid the rows out (round 6): read before, a
      // table coming out of display:none records a zero box, and the next paint sees a move.
      layoutNow = { ...layoutNow, width: root.clientWidth, ...rowsPosition() };
      // A paint that re-laid the rows without the user: while paused it disarms trading (#299); paused
      // or not, it starts the backstop's clock (a first paint is a re-lay: the rows just appeared).
      const relaid = laidOut === undefined || disarms(laidOut, layoutNow, userAnchor);
      if (relaid) {
        relaidAt = performance.now();
        if (paused) {
          disarm();
        }
      }
      laidOut = layoutNow;
      userAnchor = undefined;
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
    userAnchor = centerState.anchor;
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
    userAnchor = centerState.anchor;
    wheel = 0;
    // With auto-center on the control hides itself: focus moves to the ladder so the keys keep
    // working. With it off the control stays, and keeps focus (a second Enter centers again).
    if (options.autoCenter) {
      root.focus({ preventScroll: true });
    }
    schedule();
  };

  /** Where the rows sit in the viewport now. */
  function rowsPosition(): { top: number; left: number } {
    const box = body.getBoundingClientRect();
    return { top: box.top, left: box.left };
  }
  function disarm(): void {
    if (armed) {
      armed = false;
      setAttr(root, 'data-disarmed', '');
    }
  }

  const setPaused = (next: boolean): void => {
    if (next === paused) {
      return;
    }
    paused = next;
    setAttr(root, 'data-paused', next ? '' : undefined);
    setProperty(pausedLabel, 'display', next ? '' : 'none');
    if (!next) {
      // Leaving re-arms; the next enter starts armed, on rows the user can now see. The paint
      // re-centers at once if the focus left the band meanwhile.
      armed = true;
      setAttr(root, 'data-disarmed', undefined);
      schedule();
    }
  };
  /** The press and release records, gone: they belong to one gesture (round 7). */
  function clearGesture(): void {
    pressed = undefined;
    released = undefined;
  }
  const onEnter = (event: PointerEvent): void => {
    if (!disposed) {
      over.add(event.pointerId);
      setPaused(true);
    }
  };
  /** A pointer leaving (or cancelled): a press it is still holding is void; the last one unpauses. */
  const onLeave = (event: PointerEvent): void => {
    if (disposed) {
      return;
    }
    // Mid-hold only: a touch's leave comes AFTER its release, and must not discard the gesture.
    if (pressed?.pointerId === event.pointerId && released === undefined) {
      pressed = undefined;
    }
    over.delete(event.pointerId);
    if (over.size === 0) {
      setPaused(false);
    }
  };
  /** A cancelled pointer is a leaving one: its unreleased press is void (a cancel never follows an up). */
  const onCancel = onLeave;

  const tradeCell = (target: EventTarget | null): HTMLElement | undefined => {
    const cell = target instanceof Element ? target.closest('td[data-trade]') : null;
    return cell instanceof HTMLElement && body.contains(cell) ? cell : undefined;
  };
  const say = (text: string, outcome?: string): void => {
    setText(status, text);
    if (outcome !== undefined) {
      setAttr(root, 'data-outcome', outcome);
    }
  };
  /** A move with no resize schedules no paint (round 5): re-checked at the press and the release. */
  const checkPosition = (): void => {
    if (paused && laidOut !== undefined) {
      const at = rowsPosition();
      if (at.top !== laidOut.top || at.left !== laidOut.left) {
        disarm();
      }
    }
  };
  const onPress = (event: PointerEvent): void => {
    checkPosition();
    released = undefined;
    // When the press HAPPENED, not when its handler ran (round 6): a stalled main thread must not let
    // a press made right after a re-lay through. No later than now, on the same timeline.
    const at = Math.min(event.timeStamp, performance.now());
    const cell = event.button === 0 && event.isPrimary ? tradeCell(event.target) : undefined;
    pressed =
      cell === undefined
        ? undefined
        : {
            pointerId: event.pointerId,
            armed,
            cell,
            price: cell.parentElement?.getAttribute('data-price') ?? null,
            symbol: shownSymbol,
            recent: at - relaidAt < RELAY_GUARD_MS,
          };
  };
  const onRelease = (event: PointerEvent): void => {
    if (pressed === undefined || event.pointerId !== pressed.pointerId) {
      return; // another pointer's release: not this gesture's
    }
    if (event.button !== 0 || !event.isPrimary) {
      clearGesture();
      return;
    }
    checkPosition();
    const cell = tradeCell(event.target);
    released = {
      cell,
      price: cell?.parentElement?.getAttribute('data-price') ?? null,
      symbol: shownSymbol,
      armed,
    };
  };
  const onClick = (event: MouseEvent): void => {
    const press = pressed;
    const release = released;
    pressed = undefined;
    released = undefined;
    if (
      disposed ||
      commands === undefined ||
      event.button !== 0 ||
      event.ctrlKey ||
      event.metaKey ||
      event.altKey ||
      event.shiftKey ||
      event.detail !== 1
    ) {
      // Not a trading gesture: a secondary button, a modifier, a double click's second, or a click
      // with no pointer behind it (`detail` 0: keyboard or assistive activation, `el.click()`).
      return;
    }
    const cell = tradeCell(event.target);
    const side = cell?.dataset['trade'];
    if (cell === undefined || (side !== 'buy' && side !== 'sell') || state !== 'book') {
      return;
    }
    // Armed at BOTH ends (round 7). The press's half is needed: ANOTHER pointer's leave that empties
    // `over` re-arms mid-hold without voiding this press (a finger leaves while an untracked mouse holds;
    // design round 8, B), and only this check refuses it.
    if ((press !== undefined && !press.armed) || (release !== undefined && !release.armed)) {
      say(DISARMED_TEXT);
      return;
    }
    const price = cell.parentElement?.getAttribute('data-price') ?? null;
    const symbol = shownSymbol;
    if (
      press === undefined ||
      release === undefined ||
      press.recent ||
      release.cell !== cell ||
      release.price !== price ||
      release.symbol !== symbol ||
      press.cell !== cell ||
      press.price !== price ||
      press.symbol !== symbol ||
      price === null ||
      symbol === undefined
    ) {
      say(MOVED_TEXT);
      return;
    }
    const qty = quantity.value.trim();
    if (!validQuantity(qty)) {
      say(QUANTITY_TEXT);
      return;
    }
    const seq = ++sends;
    const what = `${SIDE_LABEL[side]} ${qty} @ ${price}`;
    say(`${what}: sending`, 'sending');
    void commands.send(side, { symbol, price, quantity: qty }).then((outcome) => {
      if (!disposed && seq === sends) {
        say(outcomeText(what, outcome), outcome.status);
      }
    });
  };

  root.addEventListener('wheel', onWheel, { passive: false });
  root.addEventListener('keydown', onKey);
  root.addEventListener('pointerenter', onEnter);
  root.addEventListener('pointerleave', onLeave);
  root.addEventListener('pointercancel', onCancel);
  center.addEventListener('click', onCenter);
  // On the ROOT, not the rows (round 7): any gesture anywhere in the ladder starts, ends or consumes
  // the records, so none outlives its own gesture into a later click.
  if (trading) {
    root.addEventListener('pointerdown', onPress);
    root.addEventListener('pointerup', onRelease);
    root.addEventListener('click', onClick);
  }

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
      if (!now) {
        // A hidden panel has no pointer over it, whether or not a leave arrived; nor a gesture.
        over.clear();
        clearGesture();
        setPaused(false);
      }
      if (now) {
        // Shown again: the rows just appeared under wherever the pointer is (round 6, N11).
        relaidAt = performance.now();
      }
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
      root.removeEventListener('pointerenter', onEnter);
      root.removeEventListener('pointerleave', onLeave);
      root.removeEventListener('pointercancel', onCancel);
      center.removeEventListener('click', onCenter);
      if (trading) {
        root.removeEventListener('pointerdown', onPress);
        root.removeEventListener('pointerup', onRelease);
        root.removeEventListener('click', onClick);
      }
      root.remove();
    },
  };
}

/** The status line for a settled send: the outcome, and the shell's message when there is one. */
function outcomeText(what: string, outcome: CommandOutcome): string {
  switch (outcome.status) {
    case 'done':
      return `${what}: done`;
    case 'refused':
      return `${what}: refused: ${outcome.message}`;
    case 'unknown':
      return `${what}: outcome unknown: ${outcome.message}`;
    case 'not-sent':
      return `${what}: not sent: ${outcome.message}`;
  }
}
