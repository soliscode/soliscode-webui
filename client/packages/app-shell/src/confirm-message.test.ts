import { describe, expect, it } from 'vitest';

import { isKnownPlaceholder, placeholdersOf, resolveConfirmMessage } from './confirm-message.js';

describe('confirm placeholders (ADR-0029 §9b)', () => {
  it('resolves the three permitted shapes by LOOKUP', () => {
    expect(
      resolveConfirmMessage(
        'Cancel {selection.count} order(s) starting {row.key} ({row.symbol})?',
        {
          selection: { count: 3, keys: ['O-1'], rows: [] },
          row: { key: 'O-1', symbol: 'SIM1' },
        }
      )
    ).toEqual({ kind: 'ok', message: 'Cancel 3 order(s) starting O-1 (SIM1)?' });
  });

  it('ABORTS on a permitted placeholder with no value, rather than showing a broken sentence', () => {
    // The user is about to say yes to a command. A sentence the author did not write is worse than
    // not asking — so this returns `unresolved` and the caller submits nothing.
    expect(
      resolveConfirmMessage('Cancel {selection.count} order(s)?', { row: { key: 'O-1' } })
    ).toEqual({ kind: 'unresolved', placeholder: 'selection.count' });
  });

  it('reports the FIRST unresolvable placeholder, so the diagnostic names one thing', () => {
    expect(
      resolveConfirmMessage('{row.missing} then {row.alsoMissing}', { row: { key: 'K' } })
    ).toEqual({ kind: 'unresolved', placeholder: 'row.missing' });
  });

  it('does not evaluate — an expression is just an unknown placeholder', () => {
    // The whole reason this is a lookup: `{a + b}` must not become legal in UI copy.
    expect(isKnownPlaceholder('a + b')).toBe(false);
    expect(isKnownPlaceholder('selection.count')).toBe(true);
    expect(isKnownPlaceholder('row.key')).toBe(true);
    expect(isKnownPlaceholder('row.venue')).toBe(true);
    expect(isKnownPlaceholder('row.')).toBe(false);
    expect(isKnownPlaceholder('selection.keys')).toBe(false);
  });

  it('treats a null column as UNRESOLVED — "null" is not a word for a confirm sentence', () => {
    expect(
      resolveConfirmMessage('Cancel {row.venue}?', { row: { key: 'K', venue: null } })
    ).toEqual({
      kind: 'unresolved',
      placeholder: 'row.venue',
    });
  });

  it('renders a falsy-but-present value rather than aborting on it', () => {
    // 0 and '' are values the row genuinely holds. Aborting on them would make the guard fire for
    // data that is perfectly well-formed.
    expect(resolveConfirmMessage('Qty {row.qty}?', { row: { key: 'K', qty: 0 } })).toEqual({
      kind: 'ok',
      message: 'Qty 0?',
    });
  });

  it('leaves a message with no placeholders exactly as written', () => {
    expect(resolveConfirmMessage('Are you sure?', {})).toEqual({
      kind: 'ok',
      message: 'Are you sure?',
    });
  });

  it('lists every placeholder including repeats, for the publish check', () => {
    expect(placeholdersOf('{row.key} and {row.key} and {selection.count}')).toEqual([
      'row.key',
      'row.key',
      'selection.count',
    ]);
  });

  it('has no row values to read when the action carries no row context', () => {
    // A view-scope multi-select confirm asks about `{selection.count}`, never about an arbitrary row.
    expect(
      resolveConfirmMessage('Cancel {row.key}?', { selection: { count: 4, keys: [], rows: [] } })
    ).toEqual({ kind: 'unresolved', placeholder: 'row.key' });
  });
});
