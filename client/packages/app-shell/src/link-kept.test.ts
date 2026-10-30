import { describe, expect, it, vi } from 'vitest';

import {
  createKeptPort,
  LINK_KEPT_LIMITS,
  parseLinkKept,
  writeLinkKept,
  type DeclaredKeep,
  type KeptEntry,
  type LinkKept,
} from './link-kept.js';

const entry = (ticker: string, type = 'fdc3.instrument'): KeptEntry => ({
  type,
  values: { 'id.ticker': ticker },
});
const declare = (...views: Array<[string, string, string[]]>): Map<string, DeclaredKeep> => {
  const out = new Map<string, Map<string, Set<string>>>();
  for (const [view, type, paths] of views) {
    const forView = out.get(view) ?? new Map<string, Set<string>>();
    forView.set(type, new Set(paths));
    out.set(view, forView);
  }
  return out;
};
const ladder = declare(['view0', 'fdc3.instrument', ['id.ticker']]);

describe('parseLinkKept — the reader (ADR-0050 D3): all of it, or none', () => {
  it('keeps a well-formed value', () => {
    expect(parseLinkKept({ view0: [entry('SIM7')] })).toEqual({ view0: [entry('SIM7')] });
  });

  it.each<[string, unknown]>([
    ['not an object', [1]],
    ['an empty map', {}],
    ['an empty view id', { '': [entry('A')] }],
    ['a view that is not an array', { view0: { type: 'x' } }],
    ['an empty view', { view0: [] }],
    ['a repeated type', { view0: [entry('A'), entry('B')] }],
    ['an empty value', { view0: [{ type: 't', values: { p: '' } }] }],
    ['a non-string value', { view0: [{ type: 't', values: { p: 1 } }] }],
    ['no values', { view0: [{ type: 't', values: {} }] }],
    ['a value over 128 bytes', { view0: [{ type: 't', values: { p: 'x'.repeat(129) } }] }],
    // 43 three-byte characters are 129 UTF-8 bytes but only 43 UTF-16 units.
    ['a value over 128 UTF-8 bytes', { view0: [{ type: 't', values: { p: '€'.repeat(43) } }] }],
    [
      'too many views',
      Object.fromEntries(
        Array.from({ length: LINK_KEPT_LIMITS.views + 1 }, (_, i) => [
          `v${String(i)}`,
          [entry('A')],
        ])
      ),
    ],
    ['too many types', { view0: ['a', 'b', 'c', 'd', 'e'].map((t) => entry('A', t)) }],
    [
      'too many values',
      {
        view0: [
          {
            type: 't',
            values: Object.fromEntries(Array.from({ length: 9 }, (_, i) => [`p${String(i)}`, 'v'])),
          },
        ],
      },
    ],
    [
      'over 4 KiB in all, inside every per-field bound',
      Object.fromEntries(
        Array.from({ length: 16 }, (_, i) => [
          `v${String(i)}`,
          [{ type: 't', values: { p: 'x'.repeat(128), q: 'y'.repeat(128) } }],
        ])
      ),
    ],
  ])('drops %s', (_name, value) => {
    expect(parseLinkKept(value)).toBeUndefined();
  });

  it('a stored __proto__ key is just a key: it neither pollutes nor is lost', () => {
    const parsed = parseLinkKept(
      JSON.parse('{"view0":[{"type":"t","values":{"__proto__":"x","id.ticker":"A"}}]}')
    );
    expect(({} as Record<string, unknown>)['x']).toBeUndefined();
    const values = parsed?.['view0']?.[0]?.values ?? {};
    expect(Object.hasOwn(values, '__proto__')).toBe(true);
    expect(Object.getPrototypeOf(values)).toBe(Object.prototype);
  });
});

describe('writeLinkKept — the writer (ADR-0050 D3/D4)', () => {
  it('writes a view, pruned to what it declares', () => {
    const next = writeLinkKept(
      undefined,
      'view0',
      [{ type: 'fdc3.instrument', values: { 'id.ticker': 'A', 'id.other': 'B' } }, entry('C', 'x')],
      ladder
    );
    expect(next).toEqual({ view0: [entry('A')] });
  });

  it('drops a view the panel no longer declares, whoever writes', () => {
    const current: LinkKept = { gone: [entry('OLD')], view0: [entry('A')] };
    expect(writeLinkKept(current, 'view0', [entry('B')], ladder)).toEqual({ view0: [entry('B')] });
  });

  it('a write over a bound DELETES the view rather than leave an older value', () => {
    // Mutation: return `current` unchanged on a bound failure → the old instrument survives a reload.
    const current: LinkKept = { view0: [entry('OLD')] };
    expect(writeLinkKept(current, 'view0', [entry('x'.repeat(129))], ladder)).toBeUndefined();
  });

  it('a write that would take the panel over 4 KiB DELETES the writing view, and only it', () => {
    // Thirteen 2×128-byte views fill the panel to 3,917 bytes; the writing view already holds a small
    // value, so the test sees a DELETE, not merely a value that was never added.
    const views = Array.from({ length: 13 }, (_, i) => `v${String(i)}`);
    const declared = declare(
      ...views.map((v): [string, string, string[]] => [v, 't', ['p', 'q']]),
      ['last', 't', ['p', 'q']]
    );
    const big = (): KeptEntry[] => [
      { type: 't', values: { p: 'x'.repeat(128), q: 'y'.repeat(128) } },
    ];
    let current = writeLinkKept(
      undefined,
      'last',
      [{ type: 't', values: { p: 'small' } }],
      declared
    );
    for (const v of views) {
      current = writeLinkKept(current, v, big(), declared);
    }
    expect(Object.keys(current ?? {})).toHaveLength(14); // all thirteen, and the small `last`

    const after = writeLinkKept(current, 'last', big(), declared);

    expect(Object.keys(after ?? {}).sort()).toEqual([...views].sort());
  });

  it('undefined clears the view, and an empty panel is undefined', () => {
    expect(writeLinkKept({ view0: [entry('A')] }, 'view0', undefined, ladder)).toBeUndefined();
  });
});

describe('createKeptPort', () => {
  it('reads the stored value at creation, and writes into the existing entry', () => {
    const framework = new Map([['p', { instanceId: 'i', linkKept: { view0: [entry('A')] } }]]);
    const onWrite = vi.fn();
    const port = createKeptPort(framework, 'p', 'view0', () => ladder, onWrite);
    expect(port.stored).toEqual([entry('A')]);

    port.write([entry('B')]);

    expect(framework.get('p')).toEqual({ instanceId: 'i', linkKept: { view0: [entry('B')] } });
    expect(onWrite).toHaveBeenCalledTimes(1);
  });

  it('never CREATES an entry: a write after the panel was reconciled away is dropped', () => {
    // Mutation: create the entry when absent → a reopened panel inherits the closed one's state.
    const framework = new Map<string, { linkKept?: LinkKept }>();
    const onWrite = vi.fn();
    createKeptPort(framework, 'p', 'view0', () => ladder, onWrite).write([entry('B')]);
    expect(framework.has('p')).toBe(false);
    expect(onWrite).not.toHaveBeenCalled();
  });

  it('removes the field when nothing is kept', () => {
    const framework = new Map([['p', { instanceId: 'i', linkKept: { view0: [entry('A')] } }]]);
    createKeptPort(
      framework,
      'p',
      'view0',
      () => ladder,
      () => undefined
    ).write(undefined);
    expect(framework.get('p')).toEqual({ instanceId: 'i' });
  });
});

describe('a view id that names an Object.prototype member', () => {
  it('reads nothing stored for `toString`, rather than an inherited function', () => {
    // Publish accepts `toString` as a view id. Mutation: read `linkKept?.[viewId]` → `stored` is
    // Object.prototype.toString, and wiring the view throws "not iterable".
    const framework = new Map([['p', { linkKept: { other: [entry('A')] } }]]);
    const port = createKeptPort(
      framework,
      'p',
      'toString',
      () => ladder,
      () => undefined
    );
    expect(port.stored).toBeUndefined();
  });
});
