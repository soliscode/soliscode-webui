import { describe, expect, it } from 'vitest';

import { humanizeColumnTitle, resolveColumnModel } from './column-model.js';
import type { GridViewState } from './grid-view-state.js';
import type { TableColumnConfig, TableViewConfig } from './table-config.js';

describe('humanizeColumnTitle', () => {
  it('title-cases plain and camelCase refs and splits snake/kebab separators', () => {
    expect(humanizeColumnTitle('symbol')).toBe('Symbol');
    expect(humanizeColumnTitle('bidSize')).toBe('Bid Size');
    expect(humanizeColumnTitle('lastUpdate')).toBe('Last Update');
    expect(humanizeColumnTitle('bid_size')).toBe('Bid size');
    expect(humanizeColumnTitle('ask-size')).toBe('Ask size');
  });
});

function config(over: Partial<TableViewConfig> = {}): TableViewConfig {
  return {
    columns: [],
    columnGroups: [],
    editable: [],
    userFilter: false,
    search: false,
    defaultSort: [],
    ...over,
  };
}

function col(ref: string, over: Partial<TableColumnConfig> = {}): TableColumnConfig {
  return { ref, flashOnChange: false, ...over };
}

const NO_STATE: GridViewState = {};

describe('resolveColumnModel', () => {
  it('resolves configured columns in order with title + presentation; one header row when ungrouped', () => {
    const model = resolveColumnModel(
      config({
        columns: [
          col('symbol'),
          col('price', {
            format: { via: 'pattern' as const, grammar: 'number' as const, pattern: 'price' },
            align: 'right',
            width: 90,
            flashOnChange: true,
          }),
        ],
      }),
      ['symbol', 'price'],
      NO_STATE
    );
    expect(model.leaves).toEqual([
      { id: 'symbol', title: 'Symbol', flashOnChange: false },
      {
        id: 'price',
        title: 'Price',
        format: { via: 'pattern' as const, grammar: 'number' as const, pattern: 'price' },
        align: 'right',
        width: 90,
        flashOnChange: true,
      },
    ]);
    expect(model.headerRows).toHaveLength(1);
    expect(model.headerRows[0]?.map((c) => c.id)).toEqual(['symbol', 'price']);
  });

  it('keeps a configured view to its curated columns: drops stale ones, does not append new schema columns', () => {
    const model = resolveColumnModel(
      config({ columns: [col('a'), col('zzz')] }), // zzz no longer exists in the schema
      ['a', 'b', 'c'], // b, c exist but are not configured
      NO_STATE
    );
    expect(model.leaves.map((l) => l.id)).toEqual(['a']);
  });

  it('renders every schema column (schema order) when the view configures none, or all configured are stale', () => {
    expect(
      resolveColumnModel(config({ columns: [] }), ['a', 'b', 'c'], NO_STATE).leaves.map((l) => l.id)
    ).toEqual(['a', 'b', 'c']);
    // A view whose every configured column vanished from the schema falls back to show-all, not empty.
    expect(
      resolveColumnModel(config({ columns: [col('gone')] }), ['a', 'b'], NO_STATE).leaves.map(
        (l) => l.id
      )
    ).toEqual(['a', 'b']);
  });

  it('dedupes schema ids', () => {
    const model = resolveColumnModel(config(), ['a', 'a', 'b'], NO_STATE);
    expect(model.leaves.map((l) => l.id)).toEqual(['a', 'b']);
  });

  it('applies a persisted columnOrder, keeping unlisted columns in base order', () => {
    const model = resolveColumnModel(
      config({ columns: [col('a'), col('b'), col('c')] }),
      ['a', 'b', 'c'],
      { columnOrder: ['c', 'a'] }
    );
    expect(model.leaves.map((l) => l.id)).toEqual(['c', 'a', 'b']);
  });

  it('a persisted columnOrder only reorders the curated subset — it cannot reintroduce an excluded column', () => {
    const model = resolveColumnModel(
      config({ columns: [col('a'), col('b')] }), // curated: a, b (c exists in schema but is excluded)
      ['a', 'b', 'c'],
      { columnOrder: ['c', 'b', 'a'] } // stale order references c
    );
    expect(model.leaves.map((l) => l.id)).toEqual(['b', 'a']); // c stays excluded
  });

  it('excludes hidden columns from leaves but keeps their position for a later unhide', () => {
    const cfg = config({ columns: [col('a'), col('b'), col('c')] });
    expect(
      resolveColumnModel(cfg, ['a', 'b', 'c'], { hidden: { b: true } }).leaves.map((l) => l.id)
    ).toEqual(['a', 'c']);
    // Unhiding (no hidden) restores b between a and c — its position was never lost.
    expect(resolveColumnModel(cfg, ['a', 'b', 'c'], NO_STATE).leaves.map((l) => l.id)).toEqual([
      'a',
      'b',
      'c',
    ]);
  });

  it('builds two header rows with group spans; ungrouped columns span both rows', () => {
    const model = resolveColumnModel(
      config({
        columns: [col('symbol'), col('bid'), col('ask'), col('vol')],
        columnGroups: [{ title: 'Quote', children: ['bid', 'ask'] }],
      }),
      ['symbol', 'bid', 'ask', 'vol'],
      NO_STATE
    );
    expect(model.headerRows).toHaveLength(2);
    expect(model.headerRows[0]).toEqual([
      { id: 'symbol', title: 'Symbol', leafIds: ['symbol'], colSpan: 1, rowSpan: 2 },
      { id: 'group:g0', title: 'Quote', leafIds: ['bid', 'ask'], colSpan: 2, rowSpan: 1 },
      { id: 'vol', title: 'Vol', leafIds: ['vol'], colSpan: 1, rowSpan: 2 },
    ]);
    expect(model.headerRows[1]?.map((c) => c.id)).toEqual(['bid', 'ask']);
  });

  it('keeps distinct groups that share a title separate (stable keys, no id collision)', () => {
    const model = resolveColumnModel(
      config({
        columns: [col('a'), col('b'), col('c'), col('d')],
        columnGroups: [
          { title: 'G', children: ['a', 'b'] },
          { title: 'G', children: ['c', 'd'] },
        ],
      }),
      ['a', 'b', 'c', 'd'],
      NO_STATE
    );
    const top = model.headerRows[0] ?? [];
    expect(top.map((c) => c.id)).toEqual(['group:g0', 'group:g1']); // distinct ids despite same title
    expect(top.map((c) => c.leafIds)).toEqual([
      ['a', 'b'],
      ['c', 'd'],
    ]); // not merged
    expect(top.every((c) => c.title === 'G')).toBe(true);
  });

  it('reads prototype-named column ids as data, not prototype members', () => {
    // No width/pin override for `constructor`: must not pick up Object.prototype.constructor.
    const model = resolveColumnModel(
      config({ columns: [col('constructor')] }),
      ['constructor'],
      {}
    );
    expect(model.leaves[0]).toEqual({
      id: 'constructor',
      title: 'Constructor',
      flashOnChange: false,
    });
  });

  it('projects a persisted order that splits a group back to contiguous', () => {
    const model = resolveColumnModel(
      config({
        columns: [col('sym'), col('bid'), col('ask')],
        columnGroups: [{ title: 'Q', children: ['bid', 'ask'] }],
      }),
      ['sym', 'bid', 'ask'],
      { columnOrder: ['bid', 'sym', 'ask'] } // would interleave the group
    );
    // Walking [bid, sym, ask]: bid pulls its whole group (bid, ask) contiguous, then sym.
    expect(model.leaves.map((l) => l.id)).toEqual(['bid', 'ask', 'sym']);
  });

  it('resolves effective pins: explicit pin, null unpins a metadata-pinned column, absent uses the default', () => {
    const model = resolveColumnModel(
      config({ columns: [col('a', { pinned: 'left' }), col('b'), col('c', { pinned: 'right' })] }),
      ['a', 'b', 'c'],
      { pinned: { a: null, b: 'right' } }
    );
    expect(model.leaves.map((l) => l.pinned)).toEqual([undefined, 'right', 'right']);
  });

  it('takes width from the overlay over the config default', () => {
    const model = resolveColumnModel(
      config({ columns: [col('a', { width: 80 }), col('b')] }),
      ['a', 'b'],
      { columnWidths: { a: 120, b: 50 } }
    );
    expect(model.leaves.map((l) => l.width)).toEqual([120, 50]);
  });

  it('attaches an editable binding to its column', () => {
    const binding = { column: 'qty', command: 'cmd.amend', valueParam: 'newQty' };
    const model = resolveColumnModel(
      config({ columns: [col('qty')], editable: [binding] }),
      ['qty'],
      NO_STATE
    );
    expect(model.leaves[0]?.editable).toEqual(binding);
  });

  it('renders leaves in pin order (left, centre, right) while allColumns stays logical', () => {
    const model = resolveColumnModel(
      config({
        columns: [col('a'), col('b', { pinned: 'right' }), col('c', { pinned: 'left' }), col('d')],
      }),
      ['a', 'b', 'c', 'd'],
      {}
    );
    // leaves = render order: left-pinned (c), centre (a, d), right-pinned (b) — each region stable.
    expect(model.leaves.map((l) => l.id)).toEqual(['c', 'a', 'd', 'b']);
    expect(model.leaves.map((l) => l.pinned)).toEqual(['left', undefined, undefined, 'right']);
    // allColumns stays in logical order (what reorder/persistence + the chooser use).
    expect(model.allColumns.map((c) => c.id)).toEqual(['a', 'b', 'c', 'd']);
  });

  it('splits a header group at a pin-region boundary (adjacent members in different regions)', () => {
    const model = resolveColumnModel(
      config({
        columns: [col('bid', { pinned: 'left' }), col('ask')],
        columnGroups: [{ title: 'Quote', children: ['bid', 'ask'] }],
      }),
      ['bid', 'ask'],
      {}
    );
    // render order [bid(left), ask(centre)] — adjacent + same group, but a single sticky group cell
    // can't span the left/centre boundary, so the run is split into two group cells.
    const groupCells = (model.headerRows[0] ?? []).filter((c) => c.id.startsWith('group:'));
    expect(groupCells.map((c) => c.leafIds)).toEqual([['bid'], ['ask']]);
  });

  it('reports allColumns in full order with hidden flags (hidden excluded from leaves but listed)', () => {
    const model = resolveColumnModel(
      config({ columns: [col('a'), col('b'), col('c')] }),
      ['a', 'b', 'c'],
      { hidden: { b: true } }
    );
    expect(model.leaves.map((l) => l.id)).toEqual(['a', 'c']); // b hidden from the rendered leaves
    expect(model.allColumns).toEqual([
      { id: 'a', title: 'A', hidden: false },
      { id: 'b', title: 'B', hidden: true }, // still listed (the chooser un-hides it)
      { id: 'c', title: 'C', hidden: false },
    ]);
  });

  it('ignores empty groups (no title or no children)', () => {
    const model = resolveColumnModel(
      config({
        columns: [col('a')],
        columnGroups: [
          { title: '', children: ['a'] },
          { title: 'G', children: [] },
        ],
      }),
      ['a'],
      NO_STATE
    );
    expect(model.headerRows).toHaveLength(1);
  });
});

/**
 * A column can be declared available-but-off, and the user's own choice overrides it (#230).
 *
 * The pair that makes this work is `effectiveHidden` + the override MAP: a flat list of hidden ids
 * cannot tell "the user showed this" from "the user never touched it", so a declared default could
 * never be overridden in a way that survives, and a republish that newly hid a column could never
 * reach a panel that already had state. `pinned` answered the identical question first; this follows
 * it rather than inventing a second shape.
 */
describe('resolveColumnModel — declared `hidden` and its override (#230)', () => {
  const cols = () => [col('a'), { ...col('b'), hidden: true }, col('c')];

  it('leaves a declared-hidden column out of the rendered leaves', () => {
    const model = resolveColumnModel(config({ columns: cols() }), ['a', 'b', 'c'], {});
    expect(model.leaves.map((l) => l.id)).toEqual(['a', 'c']);
  });

  it('still lists it in the chooser, where it can be turned on', () => {
    const model = resolveColumnModel(config({ columns: cols() }), ['a', 'b', 'c'], {});
    expect(model.allColumns.map((d) => `${d.id}:${String(d.hidden)}`)).toEqual([
      'a:false',
      'b:true',
      'c:false',
    ]);
  });

  it('an explicit show beats the declaration', () => {
    const model = resolveColumnModel(config({ columns: cols() }), ['a', 'b', 'c'], {
      hidden: { b: false },
    });
    expect(model.leaves.map((l) => l.id)).toEqual(['a', 'b', 'c']);
  });

  it('an explicit hide beats a declaration of visible', () => {
    const model = resolveColumnModel(config({ columns: cols() }), ['a', 'b', 'c'], {
      hidden: { a: true },
    });
    expect(model.leaves.map((l) => l.id)).toEqual(['c']);
  });

  /**
   * The case the map exists for: an untouched column follows the declaration, so an author who newly
   * hides a column reaches panels that already have state. With a list of ids this was impossible —
   * the id simply would not be in the list, and the republish would silently do nothing.
   */
  it('an untouched column follows the declaration even when OTHER columns were overridden', () => {
    const model = resolveColumnModel(config({ columns: cols() }), ['a', 'b', 'c'], {
      hidden: { c: true },
    });
    expect(model.leaves.map((l) => l.id)).toEqual(['a']);
  });

  /** A hidden column's pin is latent: it resolves, and applies the moment the column is shown. */
  it('keeps a declared pin on a hidden column, to apply when it is shown', () => {
    const columns = [col('a'), { ...col('b'), hidden: true, pinned: 'left' as const }];
    const hiddenModel = resolveColumnModel(config({ columns }), ['a', 'b'], {});
    expect(hiddenModel.allColumns.find((d) => d.id === 'b')?.pinned).toBe('left');
    const shown = resolveColumnModel(config({ columns }), ['a', 'b'], { hidden: { b: false } });
    expect(shown.leaves.find((l) => l.id === 'b')?.pinned).toBe('left');
  });
});
