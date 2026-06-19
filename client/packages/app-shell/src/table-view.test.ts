import { humanizeColumnTitle } from '@soliscode/components';
import type { DecodedColumn } from '@soliscode/connection';
import { describe, expect, it } from 'vitest';

import type { ViewModel } from './interpreter.js';
import { resolveGridColumns } from './table-view.js';

function view(over: Partial<ViewModel> = {}): ViewModel {
  return {
    id: 'view.prices',
    title: 'Prices',
    panelType: 'table',
    table: 'prices',
    columns: [],
    defaultSort: [],
    requiredRoles: [],
    ...over,
  };
}

describe('humanizeColumnTitle', () => {
  it('title-cases plain and camelCase refs', () => {
    expect(humanizeColumnTitle('symbol')).toBe('Symbol');
    expect(humanizeColumnTitle('price')).toBe('Price');
    expect(humanizeColumnTitle('bidSize')).toBe('Bid Size');
    expect(humanizeColumnTitle('lastUpdate')).toBe('Last Update');
  });

  it('splits snake/kebab separators', () => {
    expect(humanizeColumnTitle('bid_size')).toBe('Bid size');
    expect(humanizeColumnTitle('ask-size')).toBe('Ask size');
  });
});

describe('resolveGridColumns', () => {
  const schema: DecodedColumn[] = [
    { id: 'symbol', type: 1 },
    { id: 'price', type: 2 },
    { id: 'bidSize', type: 3 },
  ];

  it("uses the view's configured columns (ref, title, flash) when present", () => {
    const columns = resolveGridColumns(
      view({
        columns: [
          { ref: 'symbol', flashOnChange: false },
          { ref: 'price', flashOnChange: true },
        ],
      }),
      schema
    );
    expect(columns).toEqual([
      { id: 'symbol', title: 'Symbol', flashOnChange: false },
      { id: 'price', title: 'Price', flashOnChange: true },
    ]);
  });

  it('falls back to the runtime SUBSCRIBED schema when the view configures no columns', () => {
    const columns = resolveGridColumns(view({ columns: [] }), schema);
    expect(columns).toEqual([
      { id: 'symbol', title: 'Symbol' },
      { id: 'price', title: 'Price' },
      { id: 'bidSize', title: 'Bid Size' },
    ]);
  });

  it('yields no columns when neither the view nor the runtime schema has any', () => {
    expect(resolveGridColumns(view({ columns: [] }), [])).toEqual([]);
  });
});
