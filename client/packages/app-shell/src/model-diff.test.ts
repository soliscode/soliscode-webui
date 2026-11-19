import { describe, expect, it } from 'vitest';

import { parseAppModel, type AppModel, type PanelModel } from './interpreter.js';
import { changedViewIds, classifyPanelChange } from './model-diff.js';
import { mountKeyOf } from './pack-commands.js';

/** A minimal Application Definition with one source table `t` and one table panel `p` over it. */
function def(opts: {
  columns?: { id: string; type: string }[];
  key?: string[];
  view?: unknown;
  panels?: unknown[];
  commands?: unknown[];
  version?: string;
}): AppModel {
  const columns = opts.columns ?? [
    { id: 'symbol', type: 'string' },
    { id: 'price', type: 'decimal' },
  ];
  const view = opts.view ?? {
    id: 'v',
    type: 'table',
    table: 't',
    config: { columns: [{ ref: 'symbol' }] },
  };
  const panels = opts.panels ?? [{ id: 'p', title: 'P', view }];
  return parseAppModel(
    JSON.stringify({
      ...(opts.version === undefined ? {} : { metadataVersion: opts.version }),
      app: { id: 'a', version: '1.0.0', title: 'A' },
      tables: [{ id: 't', type: 'source', columns, key: opts.key ?? ['symbol'] }],
      panels,
      commands: opts.commands ?? [],
    })
  );
}

const panel = (m: AppModel): ReturnType<AppModel['panels']['get']> => m.panels.get('p');

/** The panel `p`, asserted present — for the changedViewIds helper, which requires both panels. */
function mustPanel(m: AppModel): PanelModel {
  const p = m.panels.get('p');
  if (!p) {
    throw new Error('panel p missing');
  }
  return p;
}

describe('classifyPanelChange', () => {
  it('unchanged when nothing differs', () => {
    const a = def({});
    const b = def({});
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('unchanged');
  });

  // #131: a view TITLE is panel chrome (the region caption), repainted from the live model on its
  // own path — so a rename is not a content change at all. With `title` in the comparison the
  // rename ran the leaf through readopt, which the table view refuses, badging the whole panel for
  // reload over a word in its caption.
  const titled = (title: string): unknown => ({
    id: 'v',
    type: 'table',
    table: 't',
    title,
    config: { columns: [{ ref: 'symbol' }] },
  });

  it('unchanged when only a view TITLE differs — the caption is chrome, not content (#131)', () => {
    const a = def({ view: titled('Quotes') });
    const b = def({ view: titled('Bids') });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('unchanged');
    expect([...changedViewIds(mustPanel(a), mustPanel(b), a, b)]).toEqual([]);
  });

  it('a title change ALONGSIDE a real content change still reports the view changed (#131)', () => {
    const a = def({ view: titled('Quotes') });
    const b = def({
      view: {
        id: 'v',
        type: 'table',
        table: 't',
        title: 'Bids',
        config: { columns: [{ ref: 'symbol' }, { ref: 'price' }] },
      },
    });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('additive');
    expect([...changedViewIds(mustPanel(a), mustPanel(b), a, b)]).toEqual(['v']);
  });

  it('additive when a view surfaces a new column', () => {
    const a = def({});
    const b = def({
      view: {
        id: 'v',
        type: 'table',
        table: 't',
        config: { columns: [{ ref: 'symbol' }, { ref: 'price' }] },
      },
    });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('additive');
    expect([...changedViewIds(mustPanel(a), mustPanel(b), a, b)]).toEqual(['v']);
  });

  // #75: link wiring is captured at mount (wireViewLinking) and not readopted, so any add/change/remove
  // of a view's `linking` must be breaking — else the panel keeps broadcasting/consuming the old rules.
  const withLinking = (linking: unknown): unknown => ({
    id: 'v',
    type: 'table',
    table: 't',
    config: { columns: [{ ref: 'symbol' }] },
    linking,
  });
  const emitInstrument = {
    emits: [{ trigger: 'selection', type: 'fdc3.instrument', fields: { 'id.ticker': 'symbol' } }],
  };

  it('breaking when the bound table is RE-KEYED, though its columns are unchanged', () => {
    // ADR-0032: the panel-event origin rides the same `wireViewLinking` call as the emit/consume
    // wiring and is captured identically at mount. Re-keying a table without touching its columns
    // is invisible to `tableColumnsBroke`, so without an explicit rule this classifies as additive,
    // the view is adopted rather than remounted, and it reports the OLD key columns in every event
    // for the rest of its life.
    const a = def({ key: ['symbol'] });
    const b = def({ key: ['symbol', 'price'] });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('breaking when linking is ADDED to a view', () => {
    const a = def({});
    const b = def({ view: withLinking(emitInstrument) });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('breaking when linking is REMOVED from a view', () => {
    const a = def({ view: withLinking(emitInstrument) });
    const b = def({});
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('breaking when a view CHANGES its linking rules', () => {
    const a = def({ view: withLinking(emitInstrument) });
    const b = def({
      view: withLinking({
        emits: [
          { trigger: 'selection', type: 'fdc3.instrument', fields: { 'id.ticker': 'price' } },
        ],
      }),
    });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('unchanged when linking is identical', () => {
    const a = def({ view: withLinking(emitInstrument) });
    const b = def({ view: withLinking(emitInstrument) });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('unchanged');
  });

  it('breaking when the panel was removed', () => {
    const a = def({});
    const b = def({ panels: [] });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('breaking when a bound table column is removed', () => {
    const a = def({});
    const b = def({ columns: [{ id: 'symbol', type: 'string' }] }); // price removed from the schema
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('breaking when a bound table column is retyped', () => {
    const a = def({});
    const b = def({
      columns: [
        { id: 'symbol', type: 'string' },
        { id: 'price', type: 'string' }, // decimal → string
      ],
    });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('breaking when a view changes type', () => {
    const a = def({});
    const b = def({ view: { id: 'v', type: 'chart', table: 't', config: {} } });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('breaking when a view rebinds to a different table', () => {
    const a = def({});
    const b = def({
      view: { id: 'v', type: 'table', table: 'other', config: { columns: [{ ref: 'symbol' }] } },
    });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('breaking when the layout shape changes (a view added)', () => {
    const a = def({});
    const b = def({
      panels: [
        {
          id: 'p',
          title: 'P',
          layout: {
            direction: 'column',
            children: [
              {
                size: 1,
                view: {
                  id: 'v',
                  type: 'table',
                  table: 't',
                  config: { columns: [{ ref: 'symbol' }] },
                },
              },
              {
                size: 1,
                view: {
                  id: 'v2',
                  type: 'table',
                  table: 't',
                  config: { columns: [{ ref: 'price' }] },
                },
              },
            ],
          },
        },
      ],
    });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('additive when a form command gains an optional param', () => {
    const formPanel = {
      id: 'p',
      title: 'P',
      view: { id: 'v', type: 'form', config: { command: 'c' } },
    };
    const a = def({
      panels: [formPanel],
      commands: [{ id: 'c', params: [{ id: 'symbol', type: 'string', required: true }] }],
    });
    const b = def({
      panels: [formPanel],
      commands: [
        {
          id: 'c',
          params: [
            { id: 'symbol', type: 'string', required: true },
            { id: 'qty', type: 'int64', required: false },
          ],
        },
      ],
    });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('additive');
    expect(changedViewIds(mustPanel(a), mustPanel(b), a, b).has('v')).toBe(true);
  });

  describe('a form view at 1.34 (ADR-0055 D9)', () => {
    const commands = [
      {
        id: 'c',
        params: [
          { id: 'symbol', type: 'string', required: true },
          { id: 'px', type: 'decimal' },
        ],
      },
    ];
    const form = (extra: Record<string, unknown>): AppModel =>
      def({
        version: '1.34',
        commands,
        panels: [{ id: 'p', title: 'P', view: { id: 'v', type: 'form', command: 'c', ...extra } }],
      });
    const row = (load: Record<string, string>): Record<string, unknown> => ({
      table: 't',
      params: { symbol: { scopes: 'symbol' } },
      config: { load },
    });

    it('re-adopts a changed layout or onSuccess in place (presentation)', () => {
      const a = form({ config: { onSuccess: 'keep' } });
      const b = form({
        config: { onSuccess: 'reset', layout: { sections: [{ fields: ['symbol', 'px'] }] } },
      });
      expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('additive');
      expect(changedViewIds(mustPanel(a), mustPanel(b), a, b).has('v')).toBe(true);
    });

    it('is breaking when the row a form edits changes: load, params, or the binding itself', () => {
      const a = form(row({ symbol: 'symbol' }));
      const loadChanged = form(row({ symbol: 'symbol', px: 'price' }));
      const unbound = form({});
      const rescoped = form({
        ...row({ symbol: 'symbol' }),
        params: { sym: { scopes: 'symbol' } },
      });
      expect(classifyPanelChange(panel(a), panel(loadChanged), a, loadChanged)).toBe('breaking');
      expect(classifyPanelChange(panel(a), panel(unbound), a, unbound)).toBe('breaking');
      expect(classifyPanelChange(panel(a), panel(rescoped), a, rescoped)).toBe('breaking');
    });

    it('is breaking when the source params of the table a row-editing form scopes change', () => {
      const a = form(row({ symbol: 'symbol' }));
      const withParams = (paramId: string): AppModel => {
        const m = form(row({ symbol: 'symbol' }));
        const v = m.panels.get('p')?.layout;
        if (v?.kind === 'view') {
          (v.view as { sourceParams?: unknown }).sourceParams = [{ id: paramId, column: 'symbol' }];
        }
        return m;
      };
      expect(classifyPanelChange(panel(withParams('sym')), panel(withParams('ticker')), a, a)).toBe(
        'breaking'
      );
    });
  });

  it('breaking when a form command is removed', () => {
    const formPanel = {
      id: 'p',
      title: 'P',
      view: { id: 'v', type: 'form', config: { command: 'c' } },
    };
    const a = def({ panels: [formPanel], commands: [{ id: 'c', params: [] }] });
    const b = def({ panels: [formPanel], commands: [] });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('breaking when a form command gains a REQUIRED param, removes one, or retypes one', () => {
    const formPanel = {
      id: 'p',
      title: 'P',
      view: { id: 'v', type: 'form', config: { command: 'c' } },
    };
    const base = def({
      panels: [formPanel],
      commands: [{ id: 'c', params: [{ id: 'symbol', type: 'string', required: true }] }],
    });
    const addedRequired = def({
      panels: [formPanel],
      commands: [
        {
          id: 'c',
          params: [
            { id: 'symbol', type: 'string', required: true },
            { id: 'qty', type: 'int64', required: true },
          ],
        },
      ],
    });
    const removed = def({ panels: [formPanel], commands: [{ id: 'c', params: [] }] });
    const retyped = def({
      panels: [formPanel],
      commands: [{ id: 'c', params: [{ id: 'symbol', type: 'int64', required: true }] }],
    });
    expect(classifyPanelChange(panel(base), panel(addedRequired), base, addedRequired)).toBe(
      'breaking'
    );
    expect(classifyPanelChange(panel(base), panel(removed), base, removed)).toBe('breaking');
    expect(classifyPanelChange(panel(base), panel(retyped), base, retyped)).toBe('breaking');
  });

  it('breaking when an editable column’s bound command retypes a param', () => {
    const tablePanel = {
      id: 'p',
      title: 'P',
      view: {
        id: 'v',
        type: 'table',
        table: 't',
        config: {
          columns: [{ ref: 'price' }],
          editable: [{ column: 'price', command: 'c', valueParam: 'px' }],
        },
      },
    };
    const a = def({
      panels: [tablePanel],
      commands: [{ id: 'c', params: [{ id: 'px', type: 'decimal', required: true }] }],
    });
    const b = def({
      panels: [tablePanel],
      commands: [{ id: 'c', params: [{ id: 'px', type: 'string', required: true }] }],
    });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('breaking when a panel split size changes (mounted flex layout must be rebuilt)', () => {
    const twoUp = (sizes: [number, number]): unknown => ({
      id: 'p',
      title: 'P',
      layout: {
        direction: 'column',
        children: [
          { size: sizes[0], view: { id: 'v', type: 'table', table: 't', config: {} } },
          { size: sizes[1], view: { id: 'v2', type: 'table', table: 't', config: {} } },
        ],
      },
    });
    const a = def({ panels: [twoUp([1, 1])] });
    const b = def({ panels: [twoUp([2, 1])] });
    expect(classifyPanelChange(panel(a), panel(b), a, b)).toBe('breaking');
  });

  it('breaking when a form command removes an enum value or tightens a numeric bound', () => {
    const formPanel = {
      id: 'p',
      title: 'P',
      view: { id: 'v', type: 'form', config: { command: 'c' } },
    };
    const param = { id: 'qty', type: 'int64', required: true, values: ['1', '2'], maximum: 100 };
    const base = def({ panels: [formPanel], commands: [{ id: 'c', params: [param] }] });
    const enumShrunk = def({
      panels: [formPanel],
      commands: [{ id: 'c', params: [{ ...param, values: ['1'] }] }],
    });
    const tightened = def({
      panels: [formPanel],
      commands: [{ id: 'c', params: [{ ...param, maximum: 50 }] }],
    });
    expect(classifyPanelChange(panel(base), panel(enumShrunk), base, enumShrunk)).toBe('breaking');
    expect(classifyPanelChange(panel(base), panel(tightened), base, tightened)).toBe('breaking');
  });

  it('additive when a form command widens a bound (no existing param tightened)', () => {
    const formPanel = {
      id: 'p',
      title: 'P',
      view: { id: 'v', type: 'form', config: { command: 'c' } },
    };
    const base = def({
      panels: [formPanel],
      commands: [{ id: 'c', params: [{ id: 'qty', type: 'int64', required: true, maximum: 100 }] }],
    });
    const widened = def({
      panels: [formPanel],
      commands: [{ id: 'c', params: [{ id: 'qty', type: 'int64', required: true, maximum: 200 }] }],
    });
    expect(classifyPanelChange(panel(base), panel(widened), base, widened)).toBe('additive');

    // Decimal bounds are carried as strings for precision; widening one must also stay additive.
    const strBase = def({
      panels: [formPanel],
      commands: [
        { id: 'c', params: [{ id: 'px', type: 'decimal', required: true, maximum: '100.5' }] },
      ],
    });
    const strWidened = def({
      panels: [formPanel],
      commands: [
        { id: 'c', params: [{ id: 'px', type: 'decimal', required: true, maximum: '200.5' }] },
      ],
    });
    expect(classifyPanelChange(panel(strBase), panel(strWidened), strBase, strWidened)).toBe(
      'additive'
    );

    // A tightening beyond IEEE-754 precision (both Number() to 100) must NOT be lost — treat as breaking.
    const hiPrecBase = def({
      panels: [formPanel],
      commands: [
        {
          id: 'c',
          params: [
            { id: 'px', type: 'decimal', required: true, maximum: '100.000000000000000001' },
          ],
        },
      ],
    });
    const hiPrecTight = def({
      panels: [formPanel],
      commands: [
        {
          id: 'c',
          params: [
            { id: 'px', type: 'decimal', required: true, maximum: '100.000000000000000000' },
          ],
        },
      ],
    });
    expect(
      classifyPanelChange(panel(hiPrecBase), panel(hiPrecTight), hiPrecBase, hiPrecTight)
    ).toBe('breaking');
  });
});

/**
 * ADR-0048 D2's invariant (#299, design round 5): a pack view's mount key changes ONLY on a change that
 * also badges the panel, so a stale send always has a badge to reload from.
 */
describe('a pack view’s mount key and the badge have the same causes', () => {
  const CMD = {
    id: 'cmd.x',
    title: 'X',
    source: 's',
    timeoutMs: 1000,
    unknownOutcomeGuidance: 'g',
    params: [{ id: 'symbol', type: 'string', required: true }],
  };
  const model = (o: {
    columns?: { id: string; type: string }[];
    command?: unknown;
    bind?: Record<string, string>;
  }): AppModel =>
    parseAppModel(
      JSON.stringify({
        metadataVersion: '1.23',
        app: { id: 'a', version: '1.0.0', title: 'A' },
        tables: [
          {
            id: 't',
            type: 'source',
            key: ['symbol'],
            columns: o.columns ?? [
              { id: 'symbol', type: 'string' },
              { id: 'price', type: 'decimal' },
            ],
          },
        ],
        commands: [o.command ?? CMD],
        panels: [
          {
            id: 'p',
            title: 'P',
            view: {
              id: 'v',
              type: 'probe.ladder',
              table: 't',
              bind: o.bind ?? { symbol: 'symbol', price: 'price' },
              commands: { buy: { command: 'cmd.x', bind: { symbol: 'intent.symbol' } } },
            },
          },
        ],
      })
    );
  const leaf = (m: AppModel) => {
    const v = panel(m)?.layout;
    if (v?.kind !== 'view') throw new Error('no leaf');
    return v.view;
  };
  const badged = (a: AppModel, b: AppModel): boolean => {
    const change = classifyPanelChange(panel(a), panel(b), a, b);
    // A pack view answers every readopt with needs-reload, so any changed view is a badge.
    return (
      change === 'breaking' ||
      (change === 'additive' && changedViewIds(mustPanel(a), mustPanel(b), a, b).size > 0)
    );
  };
  const base = model({});

  it.each<[string, AppModel]>([
    ['a mapped command’s definition', model({ command: { ...CMD, timeoutMs: 2000 } })],
    ['the view’s bind', model({ bind: { symbol: 'symbol', price: 'symbol' } })],
  ])('%s: the key changes AND the panel is badged', (_what, next) => {
    expect(mountKeyOf(leaf(next), next)).not.toBe(mountKeyOf(leaf(base), base));
    expect(badged(base, next)).toBe(true);
  });

  it('an added column: neither the key nor the badge', () => {
    const wider = model({
      columns: [
        { id: 'symbol', type: 'string' },
        { id: 'price', type: 'decimal' },
        { id: 'extra', type: 'string' },
      ],
    });
    expect(mountKeyOf(leaf(wider), wider)).toBe(mountKeyOf(leaf(base), base));
    expect(badged(base, wider)).toBe(false);
  });

  it('a column retype: the key holds, and the badge (the pending set) fences it', () => {
    const retyped = model({
      columns: [
        { id: 'symbol', type: 'string' },
        { id: 'price', type: 'float64' },
      ],
    });
    expect(mountKeyOf(leaf(retyped), retyped)).toBe(mountKeyOf(leaf(base), base));
    expect(classifyPanelChange(panel(base), panel(retyped), base, retyped)).toBe('breaking');
  });
});
