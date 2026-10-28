/**
 * The finance book panels' draw rule (#295; the design is #294's): from the rows of a window and the
 * subscription's total, is this one instrument's whole book? A pack panel has no link state, so the
 * answer comes from the rows alone. Shared by `finance.order-book`, the depth chart and the depth ladder,
 * and pinned by `metadata/vectors/packs/finance-book-state.json`, which the simulator's Java oracle runs
 * too (docs/design/features/packs/finance-order-book.md, "The draw rule").
 */
import type { SlotRow } from '@soliscode/panel-sdk';

import { isPositiveDecimal } from './decimal.js';

/** What the book panels show when the rows are not one instrument's whole book (`select`). */
export const SELECT_TEXT = 'Select an instrument';
/** What they show for an empty subscription (`empty`). */
export const EMPTY_TEXT = 'No order book to show';

export type BookState =
  /**
   * The subscription is empty: linked to a symbol the source has no book for, the moment after mount
   * before the first frame, or between a resync's clear and its image.
   */
  | { readonly kind: 'empty' }
  /** Not one instrument's whole book: several symbols, a fragment, or one side only. */
  | { readonly kind: 'select' }
  | { readonly kind: 'book'; readonly symbol: string };

/**
 * Whether a side has a level at this row: its size is above zero, decided EXACTLY. A decimal size is
 * a string, judged on its digits, so a tiny positive one is a level and a huge one is not lost (a
 * `Number()` coercion would underflow to 0 or overflow to Infinity). Missing or non-numeric is no level.
 */
export function hasSize(row: SlotRow, slot: 'bidSize' | 'askSize'): boolean {
  const raw = row.get(slot);
  if (typeof raw === 'string') {
    return isPositiveDecimal(raw);
  }
  return typeof raw === 'number' && raw > 0;
}

/**
 * - `total === 0` → empty;
 * - every row the same string `symbol`, the whole subscription in the window (`total === rows.length`),
 *   and a bid level and an ask level → book;
 * - anything else → select.
 */
export function bookState(rows: readonly SlotRow[], total: number): BookState {
  if (total === 0) {
    return { kind: 'empty' };
  }
  if (rows.length === 0 || total !== rows.length) {
    return { kind: 'select' };
  }
  const first = rows[0]?.get('symbol');
  if (typeof first !== 'string') {
    return { kind: 'select' };
  }
  let bid = false;
  let ask = false;
  for (const row of rows) {
    if (row.get('symbol') !== first) {
      return { kind: 'select' };
    }
    bid ||= hasSize(row, 'bidSize');
    ask ||= hasSize(row, 'askSize');
  }
  return bid && ask ? { kind: 'book', symbol: first } : { kind: 'select' };
}
