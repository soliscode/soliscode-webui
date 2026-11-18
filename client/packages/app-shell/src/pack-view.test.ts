/**
 * The pack mount (ADR-0045 D4/D5/D8, #273): a pack view type mounted from metadata alone, reading by slot,
 * and every way it can fail shown IN the panel.
 */
import { createFrameScheduler } from '@soliscode/connection';
import type {
  ConnectionClient,
  DecodedDelta,
  SubscribedInfo,
  SubscribeSpec,
  SubscriptionChannel,
} from '@soliscode/connection';
import {
  definePack,
  resolveOptions,
  type CommandOutcome,
  type MountPanel,
  type MountPanel2,
  type PackModule,
  type PanelContext,
  type PanelContext2,
} from '@soliscode/panel-sdk';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { withCorePanels } from './core-view-types.js';
import type { ViewModel } from './interpreter.js';
import type { PackCommandServices } from './pack-commands.js';
import { mountPackView } from './pack-view.js';
import { createPackRegistry, type PackRegistry } from './packs.js';

/** A test pack: its raw declaration and its module, served as an installed pack would be. */
interface PackEntry {
  readonly declaration: unknown;
  readonly load: () => Promise<PackModule>;
}
import type { PanelHost } from './panel-host.js';
import { createPanelLinkOverlay } from './panel-link-overlay.js';
import { createPanelSelection } from './panel-selection.js';
import type { MountPortal } from './portal-mount.js';

const DECLARATION = {
  id: 'probe',
  version: '1.0.0',
  contract: 1,
  viewTypes: [
    {
      name: 'list',
      title: 'List',
      data: { mode: 'rows', window: 50, sort: { slot: 'label', dir: 'desc' } },
      slots: {
        label: { types: ['string'], required: true },
        size: { types: ['int64', 'float64'] },
      },
      options: [
        { id: 'limit', type: 'integer', default: 10, minimum: 1, maximum: 100 },
        { id: 'compact', type: 'boolean', default: false },
      ],
    },
    {
      name: 'lines',
      title: 'Lines',
      data: { mode: 'series', x: 'time', seriesKey: 'sym' },
      slots: {
        time: { types: ['timestamp', 'int64'], required: true },
        value: { types: ['float64'], required: true },
        sym: { types: ['string'], required: true },
      },
    },
    {
      name: 'bars',
      title: 'Bars',
      data: { mode: 'series', x: 'time', upsert: 'byX' },
      slots: {
        time: { types: ['timestamp'], required: true },
        open: { types: ['float64'], required: true },
        close: { types: ['float64'], required: true },
      },
      options: [{ id: 'historyDepth', type: 'integer', default: 5 }],
    },
  ],
};

/** wire ColumnType codes */
const STRING = 1;
const INT64 = 2;
const FLOAT64 = 3;
const TIMESTAMP = 6;

interface Harness {
  connection: ConnectionClient;
  specs: SubscribeSpec[];
  updateFilter: ReturnType<typeof vi.fn>;
  unsubscribe: ReturnType<typeof vi.fn>;
  subscribed(schema: { id: string; type: number }[]): void;
  delta(d: Partial<DecodedDelta>): void;
  reject(r: { terminal: boolean; message: string }): void;
}

function harness(): Harness {
  const specs: SubscribeSpec[] = [];
  const updateFilter = vi.fn();
  const unsubscribe = vi.fn();
  let onSubscribed: ((info: SubscribedInfo) => void) | undefined;
  let onDelta: ((d: DecodedDelta) => void) | undefined;
  let onReject:
    | ((r: { code: number; message: string; terminal: boolean; stale: boolean }) => void)
    | undefined;
  const connection = {
    subscribe: (spec: SubscribeSpec) => {
      specs.push(spec);
      return {
        onSubscribed: (cb: (info: SubscribedInfo) => void) => {
          onSubscribed = cb;
          return () => undefined;
        },
        onDelta: (cb: (d: DecodedDelta) => void) => {
          onDelta = cb;
          return () => undefined;
        },
        onResnapshot: () => () => undefined,
        onReject: (cb: typeof onReject) => {
          onReject = cb;
          return () => undefined;
        },
        updateFilter,
        unsubscribe,
      } as unknown as SubscriptionChannel;
    },
  } as unknown as ConnectionClient;
  return {
    connection,
    specs,
    updateFilter,
    unsubscribe,
    subscribed: (schema) => {
      onSubscribed?.({ schema, totalRows: 0 });
    },
    reject: (r) => {
      onReject?.({ code: 1, stale: false, ...r });
    },
    delta: (d) => {
      onDelta?.({
        upserts: [],
        patches: [],
        deletes: [],
        moves: [],
        totalRows: 0,
        ...d,
      });
    },
  };
}

const frames = createFrameScheduler({
  raf: (cb: () => void) => {
    cb();
    return 0;
  },
});

function host(): PanelHost {
  const settings = {
    get: () => undefined,
    watch: () => () => undefined,
  } as unknown as PanelHost['settings'];
  return {
    initialViewState: undefined,
    setViewState: () => undefined,
    selection: createPanelSelection(),
    link: createPanelLinkOverlay(),
    requestReload: vi.fn(),
    settings,
  };
}

interface PortalSpy {
  readonly mount: MountPortal;
  readonly rendered: unknown[];
  disposed(): number;
}

function portal(): PortalSpy {
  const rendered: unknown[] = [];
  let disposed = 0;
  return {
    mount: () => ({
      render: (node: unknown) => {
        rendered.push(node);
      },
      dispose: () => {
        disposed += 1;
      },
    }),
    rendered,
    disposed: () => disposed,
  };
}

function registry(
  views: Record<string, MountPanel>,
  overrides: Partial<Record<keyof PackModule, unknown>> = {}
): PackEntry[] {
  return [
    {
      declaration: DECLARATION,
      load: () =>
        Promise.resolve({
          ...definePack({ id: 'probe', version: '1.0.0', contract: 1, views }),
          ...overrides,
        } as PackModule),
    },
  ];
}

const view = (over: Partial<ViewModel>): ViewModel => ({
  id: 'v',
  type: 'probe.list',
  table: 't',
  columns: [],
  defaultSort: [],
  bind: { label: 'name', size: 'qty' },
  options: { limit: 20, compact: 'yes' },
  ...over,
});

let container: HTMLElement;
beforeEach(() => {
  container = document.createElement('div');
  document.body.append(container);
});
afterEach(() => {
  container.remove();
});

const problem = (): string | undefined =>
  container.querySelector('.sc-panel-problem__title')?.textContent ?? undefined;
const settle = (): Promise<void> => new Promise((resolve) => setTimeout(resolve, 0));

const bundleOf = (e: PackEntry): string =>
  `/packs/${String((e.declaration as { id?: unknown }).id)}/bundle.js`;

/**
 * A registry with these packs INSTALLED, the way production registers every pack (ADR-0046 D6): its index
 * settled listing them, and `importBundle` serving each one's module as its bundle's default export.
 */
function settledRegistry(entries: PackEntry[]): PackRegistry {
  const byBundle = new Map(entries.map((e) => [bundleOf(e), e]));
  const registry = createPackRegistry({
    importBundle: (url) => {
      const entry = byBundle.get(url);
      return entry === undefined
        ? Promise.reject(new Error(`no bundle at ${url}`))
        : entry.load().then((module) => ({ default: module }));
    },
  });
  registry.applyIndex({
    ok: true,
    index: {
      operator: entries.map((e) => ({
        declaration: e.declaration,
        bundle: bundleOf(e),
        problem: null,
      })),
    },
  });
  return registry;
}

function mount(
  entries: PackEntry[] | PackRegistry,
  v: ViewModel,
  h = harness(),
  p = portal(),
  ho = host()
): { h: Harness; dispose: () => void; p: typeof p; ho: typeof ho } {
  const mounted = mountPackView(container, v, {
    registry: Array.isArray(entries) ? settledRegistry(entries) : entries,
    connection: h.connection,
    frames,
    theme: { tokens: () => ({ 'color.up': '#0a0' }), onChange: () => () => undefined },
    host: ho,
    mountPortal: p.mount,
    viewKey: 'p/v',
  });
  return {
    h,
    dispose: () => {
      mounted.dispose();
    },
    p,
    ho,
  };
}

describe('pack view: declaration-side problems are shown before subscribing', () => {
  it('an unknown pack view type', () => {
    const { h } = mount([], view({ type: 'nope.list' }));
    expect(problem()).toContain("'nope.list'");
    expect(h.specs).toEqual([]);
  });

  it('a required slot left unbound', () => {
    const { h } = mount(registry({}), view({ bind: { size: 'qty' } }));
    expect(problem()).toContain("'label' slot");
    expect(h.specs).toEqual([]);
  });

  it('a bind key that is not a slot', () => {
    mount(registry({}), view({ bind: { label: 'name', colour: 'c' } }));
    expect(problem()).toContain("'colour' is not a slot");
  });
});

describe('pack view: rows', () => {
  it('subscribes the declared window, sorted by the bound column of the sort slot', () => {
    const { h } = mount(registry({}), view({}));
    expect(h.specs[0]).toMatchObject({
      tableRef: 't',
      first: 0,
      last: 49,
      sort: [{ column: 'name', dir: 'desc' }],
    });
  });

  it('mounts after SUBSCRIBED and reads by slot, with options defaulted and an invalid one replaced', async () => {
    let ctx: PanelContext | undefined;
    const { h } = mount(
      registry({
        list: (_el, c) => {
          ctx = c;
          return { dispose: () => undefined };
        },
      }),
      view({})
    );
    h.subscribed([
      { id: 'name', type: STRING },
      { id: 'qty', type: INT64 },
    ]);
    await settle();
    h.delta({ upserts: [{ key: 'a', index: 0, fields: { name: 'AAPL', qty: 3 } }], totalRows: 1 });
    expect(ctx?.options).toEqual({ limit: 20, compact: false });
    const rows = ctx?.data.mode === 'rows' ? ctx.data.rows() : [];
    expect(rows.map((r) => [r.get('label'), r.num('size')])).toEqual([['AAPL', 3]]);
    expect(rows[0]?.get('name')).toBeUndefined(); // never by column name
    expect(ctx?.theme.token('color.up')).toBe('#0a0');
  });

  it('a column the live table lacks is a problem, and the pack is never mounted', async () => {
    const mountFn = vi.fn(() => ({ dispose: () => undefined }));
    const { h } = mount(registry({ list: mountFn }), view({}));
    h.subscribed([{ id: 'name', type: STRING }]);
    await settle();
    expect(problem()).toContain("bound to 'qty', which the table does not have");
    expect(mountFn).not.toHaveBeenCalled();
  });

  it('a live column of a type the slot does not accept is a problem', async () => {
    const { h } = mount(registry({ list: () => ({ dispose: () => undefined }) }), view({}));
    h.subscribed([
      { id: 'name', type: STRING },
      { id: 'qty', type: STRING },
    ]);
    await settle();
    expect(problem()).toContain("'size' slot needs int64 or float64, but 'qty' is string");
  });

  it('every SUBSCRIBED re-checks: a schema that moved disposes the mounted pack and shows the problem', async () => {
    const dispose = vi.fn();
    const { h } = mount(registry({ list: () => ({ dispose }) }), view({}));
    h.subscribed([
      { id: 'name', type: STRING },
      { id: 'qty', type: INT64 },
    ]);
    await settle();
    h.subscribed([{ id: 'name', type: STRING }]);
    expect(dispose).toHaveBeenCalledOnce();
    expect(problem()).toContain('which the table does not have');
  });
});

describe('pack view: failures of the pack itself are problems, not a broken panel', () => {
  const ready = async (entries: PackEntry[]): Promise<void> => {
    const { h } = mount(entries, view({}));
    h.subscribed([
      { id: 'name', type: STRING },
      { id: 'qty', type: INT64 },
    ]);
    await settle();
  };

  it('a mount that throws', async () => {
    await ready(
      registry({
        list: () => {
          throw new Error('boom');
        },
      })
    );
    expect(problem()).toBe('List failed to start.');
    expect(container.textContent).toContain('boom');
  });

  it('a module that is not the version its declaration says', async () => {
    await ready(registry({ list: () => ({ dispose: () => undefined }) }, { version: '2.0.0' }));
    expect(problem()).toContain('does not match its declaration');
  });

  it('a module built for a contract this shell does not implement', async () => {
    await ready(registry({ list: () => ({ dispose: () => undefined }) }, { contract: 99 }));
    expect(problem()).toContain('built for contract 99');
  });

  it('a contract-1 module for a contract-2 declaration (the reverse mismatch, round 6)', async () => {
    const decl2 = { ...DECLARATION, contract: 2 };
    await ready([
      {
        declaration: decl2,
        load: () =>
          Promise.resolve(
            definePack({
              id: 'probe',
              version: '1.0.0',
              contract: 1,
              views: { list: () => ({ dispose: () => undefined }) },
            })
          ),
      },
    ]);
    expect(problem()).toContain('does not match its declaration');
    expect(container.textContent).toContain('Declared contract 2, loaded contract 1.');
  });

  it('a module whose contract is not its declaration’s (ADR-0048 D3)', async () => {
    await ready(registry({ list: () => ({ dispose: () => undefined }) }, { contract: 2 }));
    expect(problem()).toContain('does not match its declaration');
    expect(container.textContent).toContain('Declared contract 1, loaded contract 2.');
  });

  it('a module with no mount for the type', async () => {
    await ready(registry({}));
    expect(problem()).toContain("has no mount for 'list'");
  });

  it('a module that fails to load', async () => {
    await ready([{ declaration: DECLARATION, load: () => Promise.reject(new Error('404 chunk')) }]);
    expect(problem()).toContain("'probe' did not load");
    expect(container.textContent).toContain('404 chunk');
  });

  it('the pack reporting its own problem', async () => {
    await ready(
      registry({
        list: (_el, c) => {
          c.reportProblem({ title: 'No rows to chart.' });
          return { dispose: () => undefined };
        },
      })
    );
    expect(problem()).toBe('No rows to chart.');
  });
});

describe('pack view: the shell owns rendering, linking and teardown', () => {
  it("ctx.render goes through the shell's portal, and dispose tears everything down", async () => {
    const instanceDispose = vi.fn();
    const p = portal();
    const { h, dispose } = mount(
      registry({
        list: (_el, c) => {
          c.render('hello');
          return { dispose: instanceDispose };
        },
      }),
      view({}),
      harness(),
      p
    );
    h.subscribed([
      { id: 'name', type: STRING },
      { id: 'qty', type: INT64 },
    ]);
    await settle();
    expect(p.rendered).toEqual(['hello']);
    dispose();
    expect(instanceDispose).toHaveBeenCalledOnce();
    expect(p.disposed()).toBe(1);
    expect(h.unsubscribe).toHaveBeenCalledOnce();
  });

  it('a link filter re-points the subscription', () => {
    const ho = host();
    const { h } = mount(registry({}), view({}), harness(), portal(), ho);
    ho.link.applyFilter([{ column: 'name', op: 'eq', values: ['AAPL'] }]);
    expect(h.updateFilter).toHaveBeenCalledOnce();
  });

  it('a reported selection reaches the panel selection hub by row key', async () => {
    const ho = host();
    const reported: unknown[] = [];
    ho.selection.onReport((sel) => reported.push(sel));
    const { h } = mount(
      registry({
        list: (_el, c) => {
          const first = c.data.mode === 'rows' ? c.data.rows()[0] : undefined;
          c.selection.report(first ?? null);
          return { dispose: () => undefined };
        },
      }),
      view({}),
      harness(),
      portal(),
      ho
    );
    h.delta({ upserts: [{ key: 'a', index: 0, fields: { name: 'AAPL', qty: 3 } }], totalRows: 1 });
    h.subscribed([
      { id: 'name', type: STRING },
      { id: 'qty', type: INT64 },
    ]);
    await settle();
    // The full row, not just its key: the link coordinator's emit reads its fields (#273 review).
    expect(reported).toEqual([
      { rowKey: 'a', row: { key: 'a', index: 0, fields: { name: 'AAPL', qty: 3 } } },
    ]);
  });
});

describe('pack view: series', () => {
  it('a byX series updates a point in place and zips every slot by x (micros → millis)', async () => {
    let ctx: PanelContext | undefined;
    const { h } = mount(
      registry({
        bars: (_el, c) => {
          ctx = c;
          return { dispose: () => undefined };
        },
      }),
      view({ type: 'probe.bars', bind: { time: 't', open: 'o', close: 'c' }, options: {} })
    );
    expect(h.specs[0]).toMatchObject({ first: 0, last: 0 });
    h.subscribed([
      { id: 't', type: TIMESTAMP },
      { id: 'o', type: FLOAT64 },
      { id: 'c', type: FLOAT64 },
    ]);
    await settle();
    h.delta({
      upserts: [{ key: 'k', index: 0, fields: { t: 1_000_000, o: 1, c: 2 } }],
      totalRows: 1,
    });
    h.delta({ patches: [{ key: 'k', index: 0, fields: { c: 3 } }], totalRows: 1 });
    const points = ctx?.data.mode === 'series' ? ctx.data.series().get('') : undefined;
    expect(points?.map((p) => [p.x, p.get('open'), p.get('close')])).toEqual([[1000, 1, 3]]);
  });
});

describe('resolveOptions', () => {
  it('keeps a valid value, replaces an invalid one with its default, and ignores unknown keys', () => {
    const vt = settledRegistry([
      { declaration: DECLARATION, load: () => Promise.reject(new Error()) },
    ]).viewType('probe.list');
    if (vt === undefined) {
      throw new Error('no view type');
    }
    expect(resolveOptions(vt, { limit: 500, compact: true, other: 1 })).toEqual({
      limit: 10,
      compact: true,
    });
  });
});

describe('pack view: review round 1 (#273)', () => {
  const OK_SCHEMA = [
    { id: 'name', type: STRING },
    { id: 'qty', type: INT64 },
  ];

  it('a SUBSCRIBED that fails the check while the module loads wins: the pack is never mounted', async () => {
    let release: (m: PackModule) => void = () => undefined;
    const mountFn = vi.fn(() => ({ dispose: () => undefined }));
    const { h } = mount(
      [
        {
          declaration: DECLARATION,
          load: () =>
            new Promise<PackModule>((resolve) => {
              release = resolve;
            }),
        },
      ],
      view({})
    );
    h.subscribed(OK_SCHEMA);
    h.subscribed([{ id: 'name', type: STRING }]); // the column went away before the load resolved
    release(definePack({ id: 'probe', version: '1.0.0', contract: 1, views: { list: mountFn } }));
    await settle();
    expect(mountFn).not.toHaveBeenCalled();
    expect(problem()).toContain('which the table does not have');
  });

  it('a later good SUBSCRIBED recovers a panel that showed a schema problem', async () => {
    const mountFn = vi.fn(() => ({ dispose: () => undefined }));
    const { h } = mount(registry({ list: mountFn }), view({}));
    h.subscribed(OK_SCHEMA);
    await settle();
    h.subscribed([{ id: 'name', type: STRING }]);
    expect(problem()).toBeDefined();
    h.subscribed(OK_SCHEMA);
    await settle();
    expect(mountFn).toHaveBeenCalledTimes(2);
    expect(problem()).toBeUndefined();
  });

  it("a pack's ctx.render after it was torn down never resurrects its portal entry", async () => {
    const p = portal();
    let ctx: PanelContext | undefined;
    const { h, dispose } = mount(
      registry({
        list: (_el, c) => {
          ctx = c;
          return {
            dispose: () => {
              c.render(null);
            },
          };
        },
      }),
      view({}),
      harness(),
      p
    );
    h.subscribed(OK_SCHEMA);
    await settle();
    dispose();
    const before = p.rendered.length;
    ctx?.render('late');
    expect(p.rendered.length).toBe(before);
    expect(p.disposed()).toBe(1);
  });

  it("a pack whose dispose throws does not abort the panel's teardown", async () => {
    const { h, dispose } = mount(
      registry({
        list: () => ({
          dispose: () => {
            throw new Error('dispose failed');
          },
        }),
      }),
      view({})
    );
    h.subscribed(OK_SCHEMA);
    await settle();
    dispose();
    expect(h.unsubscribe).toHaveBeenCalledOnce();
  });

  it('a keyed series is current on EVERY change, one series per row, and a departed row is evicted', async () => {
    let ctx: PanelContext | undefined;
    const seen: string[] = [];
    const { h } = mount(
      registry({
        lines: (_el, c) => {
          ctx = c;
          c.data.onChange(() => {
            if (c.data.mode === 'series') {
              const s = c.data.series();
              seen.push(JSON.stringify([...s].map(([k, pts]) => [k, pts.map((p) => p.x)])));
            }
          });
          return { dispose: () => undefined };
        },
      }),
      view({ type: 'probe.lines', bind: { time: 't', value: 'v', sym: 's' }, options: {} })
    );
    expect(h.specs[0]).toMatchObject({ first: 0, last: 63 });
    h.subscribed([
      { id: 't', type: TIMESTAMP },
      { id: 'v', type: FLOAT64 },
      { id: 's', type: STRING },
    ]);
    await settle();
    for (const t of [1, 2, 3]) {
      h.delta({
        upserts: [{ key: 'r1', index: 0, fields: { t: t * 1_000_000, v: t, s: 'AAPL' } }],
        totalRows: 1,
      });
      await settle();
    }
    expect(seen.at(-1)).toBe(JSON.stringify([['AAPL', [1000, 2000, 3000]]]));
    h.delta({
      upserts: [{ key: 'r2', index: 1, fields: { t: 4_000_000, v: 4, s: 'AAPL' } }],
      totalRows: 2,
    });
    await settle();
    const two = ctx?.data.mode === 'series' ? [...ctx.data.series().keys()] : [];
    expect(two).toEqual(['AAPL', 'AAPL [r2]']); // two rows, one seriesKey value: still two series
    h.delta({ deletes: [{ index: 0, key: 'r1' }], totalRows: 1 });
    await settle();
    const after = ctx?.data.mode === 'series' ? [...ctx.data.series().keys()] : [];
    expect(after).toEqual(['AAPL']);
  });

  it('x units follow the LIVE column: an int64 x is plotted raw, a timestamp x as millis', async () => {
    let ctx: PanelContext | undefined;
    const { h } = mount(
      registry({
        lines: (_el, c) => {
          ctx = c;
          return { dispose: () => undefined };
        },
      }),
      view({ type: 'probe.lines', bind: { time: 't', value: 'v', sym: 's' }, options: {} })
    );
    h.subscribed([
      { id: 't', type: INT64 },
      { id: 'v', type: FLOAT64 },
      { id: 's', type: STRING },
    ]);
    await settle();
    h.delta({ upserts: [{ key: 'r1', index: 0, fields: { t: 5, v: 1, s: 'X' } }], totalRows: 1 });
    await settle();
    const pts = ctx?.data.mode === 'series' ? ctx.data.series().get('X') : undefined;
    expect(pts?.map((p) => p.x)).toEqual([5]);
  });

  it('a change queued before teardown never reaches the disposed pack', async () => {
    const calls: string[] = [];
    const { h, dispose } = mount(
      registry({
        lines: (_el, c) => {
          c.data.onChange(() => calls.push('change'));
          return {
            dispose: () => {
              calls.push('dispose');
            },
          };
        },
      }),
      view({ type: 'probe.lines', bind: { time: 't', value: 'v', sym: 's' }, options: {} })
    );
    h.subscribed([
      { id: 't', type: TIMESTAMP },
      { id: 'v', type: FLOAT64 },
      { id: 's', type: STRING },
    ]);
    await settle();
    h.delta({
      upserts: [{ key: 'r1', index: 0, fields: { t: 1_000_000, v: 1, s: 'A' } }],
      totalRows: 1,
    });
    dispose(); // same task as the flush: its notification is still queued
    await settle();
    expect(calls).toEqual(['dispose']);
  });

  it('a SUBSCRIBED that changes the x column type remounts the series pack', async () => {
    const mountFn = vi.fn(() => ({ dispose: () => undefined }));
    const { h } = mount(
      registry({ lines: mountFn }),
      view({ type: 'probe.lines', bind: { time: 't', value: 'v', sym: 's' }, options: {} })
    );
    const schema = (xType: number) => [
      { id: 't', type: xType },
      { id: 'v', type: FLOAT64 },
      { id: 's', type: STRING },
    ];
    h.subscribed(schema(TIMESTAMP));
    await settle();
    h.subscribed(schema(TIMESTAMP));
    await settle();
    expect(mountFn).toHaveBeenCalledOnce(); // same columns: no remount
    h.subscribed(schema(INT64));
    await settle();
    expect(mountFn).toHaveBeenCalledTimes(2);
  });
});

describe("pack view: the window's pack index (#275)", () => {
  const COLUMNS = [
    { id: 'name', type: STRING },
    { id: 'qty', type: INT64 },
  ];
  const REMOTE = { ...DECLARATION, id: 'remote' };
  const remoteView = (): ViewModel => view({ type: 'remote.list' });
  const loading = (): string | undefined =>
    container.querySelector('.sc-panel-loading')?.textContent ?? undefined;
  const mountsInto = (calls: string[]): Record<string, MountPanel> => ({
    list: (element) => {
      calls.push('mounted');
      element.textContent = 'remote list';
      return { dispose: () => calls.push('disposed') };
    },
  });

  it('an operator type waits, saying so, then mounts from the bundle the index names', async () => {
    const calls: string[] = [];
    const registry = createPackRegistry({
      sharedModules: () => {
        calls.push('shared');
        return Promise.resolve();
      },
      importBundle: (url) => {
        calls.push(`import ${url}`);
        return Promise.resolve({
          default: definePack({
            id: 'remote',
            version: '1.0.0',
            contract: 1,
            views: mountsInto(calls),
          }),
        });
      },
    });
    const { h } = mount(registry, remoteView());
    expect(loading()).toBe('Loading panel pack…');
    expect(h.specs).toEqual([]); // nothing subscribes before the type is known
    registry.applyIndex({
      ok: true,
      index: {
        operator: [{ declaration: REMOTE, bundle: '/packs/remote/r-1.js', problem: null }],
      },
    });
    await settle();
    expect(h.specs).toHaveLength(1);
    expect(loading()).toBe('Loading panel pack…'); // known now, still nothing to show before SUBSCRIBED
    h.subscribed(COLUMNS);
    await settle();
    // The shared modules are installed BEFORE the bundle is imported (its shims read them on evaluation).
    expect(calls).toEqual(['shared', 'import /packs/remote/r-1.js', 'mounted']);
    expect(container.textContent).toContain('remote list');
  });

  it('a panel closed while waiting for the index never subscribes or mounts when it settles', async () => {
    const calls: string[] = [];
    const registry = createPackRegistry({
      importBundle: () =>
        Promise.resolve({
          default: definePack({
            id: 'remote',
            version: '1.0.0',
            contract: 1,
            views: mountsInto(calls),
          }),
        }),
    });
    const { h, dispose } = mount(registry, remoteView());
    dispose();
    registry.applyIndex({
      ok: true,
      index: {
        operator: [{ declaration: REMOTE, bundle: '/packs/remote/r-1.js', problem: null }],
      },
    });
    await settle();
    expect(h.specs).toEqual([]);
    expect(calls).toEqual([]);
  });

  it('with the index unavailable, an operator type says the /packs route is the problem', async () => {
    const registry = createPackRegistry();
    mount(registry, remoteView());
    registry.applyIndex({ ok: false, reason: 'the server answered 404' });
    await settle();
    expect(problem()).toBe('The panel pack index is unavailable (check the /packs route).');
    expect(container.textContent).toContain('the server answered 404');
  });

  it('a pack the server cannot serve shows the reason the server gave', () => {
    const registry = createPackRegistry();
    registry.applyIndex({
      ok: true,
      index: {
        operator: [
          { declaration: REMOTE, bundle: null, problem: 'the bundle was built from 0.9.0' },
        ],
      },
    });
    mount(registry, remoteView());
    expect(problem()).toBe("The panel pack 'remote' cannot be loaded.");
    expect(container.textContent).toContain('the bundle was built from 0.9.0');
  });
});

describe('pack view: callbacks handed to objects the shell does not own (#276)', () => {
  /** A source like ThemeEngine's emit: no try/catch of its own. */
  function source(): {
    on: (cb: (...args: never[]) => void) => () => void;
    emit: () => void;
    count: () => number;
  } {
    const cbs = new Set<(...args: never[]) => void>();
    return {
      on: (cb) => {
        cbs.add(cb);
        return () => cbs.delete(cb);
      },
      emit: () => {
        for (const cb of [...cbs]) {
          (cb as (v: unknown) => void)(true);
        }
      },
      count: () => cbs.size,
    };
  }

  type Kind = 'theme' | 'visibility' | 'regionLabel' | 'settings.watch';
  const subscribe: Record<Kind, (ctx: PanelContext, cb: () => void) => () => void> = {
    theme: (ctx, cb) => ctx.theme.onChange(cb),
    visibility: (ctx, cb) => ctx.visibility.onChange(cb),
    regionLabel: (ctx, cb) => ctx.regionLabel.onChange(cb),
    'settings.watch': (ctx, cb) => ctx.settings.watch('probe.tint', cb),
  };

  async function mountWith(
    kind: Kind,
    src: ReturnType<typeof source>,
    mountFn: MountPanel
  ): Promise<() => void> {
    const h = harness();
    const ho = host();
    const settings = { ...ho.settings, watch: (_id: string, cb: () => void) => src.on(cb) };
    const mounted = mountPackView(container, view({}), {
      registry: settledRegistry(registry({ list: mountFn })),
      connection: h.connection,
      frames,
      theme: {
        tokens: () => ({}),
        onChange: kind === 'theme' ? src.on : () => () => undefined,
      },
      ...(kind === 'visibility' ? { visibility: { visible: true, onChange: src.on } } : {}),
      ...(kind === 'regionLabel' ? { regionLabel: { get: () => 'r', onChange: src.on } } : {}),
      host:
        kind === 'settings.watch'
          ? { ...ho, settings: settings as unknown as PanelHost['settings'] }
          : ho,
      mountPortal: portal().mount,
      viewKey: 'p/v',
    });
    h.subscribed([
      { id: 'name', type: STRING },
      { id: 'qty', type: INT64 },
    ]);
    await settle();
    return () => {
      mounted.dispose();
    };
  }

  for (const kind of Object.keys(subscribe) as Kind[]) {
    it(`a ${kind} callback that throws is THIS panel's problem, never the source's`, async () => {
      const src = source();
      await mountWith(kind, src, (_el, ctx) => {
        subscribe[kind](ctx, () => {
          throw new Error('broken');
        });
        return { dispose: () => undefined };
      });
      expect(() => {
        src.emit();
      }).not.toThrow();
      expect(problem()).toBe('List failed while updating.');
    });

    it(`a ${kind} callback the pack LEAKED is dropped with the pack`, async () => {
      const src = source();
      const late = vi.fn();
      const dispose = await mountWith(kind, src, (_el, ctx) => {
        subscribe[kind](ctx, late); // never unsubscribed
        return { dispose: () => undefined };
      });
      // The shell may hold its own subscription to the same source (visibility does), so: at least the
      // pack's while mounted, none after.
      expect(src.count()).toBeGreaterThan(0);
      dispose();
      expect(src.count()).toBe(0);
      src.emit();
      expect(late).not.toHaveBeenCalled();
    });
  }
});

describe('pack view: contract 2 commands (ADR-0048, #299)', () => {
  const LIST = DECLARATION.viewTypes[0];
  const DECL2 = {
    ...DECLARATION,
    contract: 2,
    viewTypes: [
      {
        ...LIST,
        commands: [{ id: 'buy', title: 'Buy', params: [{ id: 'symbol', type: 'string' }] }],
      },
    ],
  };
  const ORDER = { id: 'cmd.order', params: [], timeoutMs: 1_000 };
  const mapped = view({
    commands: { buy: { command: 'cmd.order', bind: {} } },
  });
  const services = (): {
    services: PackCommandServices;
    submit: ReturnType<typeof vi.fn>;
  } => {
    const submit = vi.fn().mockReturnValue({
      correlation: 1,
      state: () => ({ phase: 'sent' }),
      onChange: () => () => undefined,
      settled: Promise.resolve({ phase: 'result', payload: {} }),
    });
    return {
      submit,
      services: {
        getCommand: (id) => (id === ORDER.id ? ORDER : undefined),
        getTracker: () => ({ submit }),
        raiseNotification: () => undefined,
        liveMountKey: () => 'K',
        pendingReload: () => false,
      },
    };
  };
  const mount2 = async (
    entries: PackEntry[],
    s: PackCommandServices | undefined
  ): Promise<{ dispose: () => void }> => {
    const h = harness();
    const mounted = mountPackView(container, mapped, {
      registry: settledRegistry(entries),
      connection: h.connection,
      frames,
      theme: { tokens: () => ({}), onChange: () => () => undefined },
      host: host(),
      mountPortal: portal().mount,
      viewKey: 'p/v',
      ...(s !== undefined ? { commands: { services: s, mountKey: 'K' } } : {}),
    });
    h.subscribed([
      { id: 'name', type: STRING },
      { id: 'qty', type: INT64 },
    ]);
    await settle();
    return mounted;
  };
  const entry2 = (list: MountPanel2): PackEntry[] => [
    {
      declaration: DECL2,
      load: () =>
        Promise.resolve(
          definePack({ id: 'probe', version: '1.0.0', contract: 2, views: { list } })
        ),
    },
  ];

  it('a contract-2 mount receives commands; a contract-1 mount has no commands key at all', async () => {
    let seen2: PanelContext2 | undefined;
    await mount2(
      entry2((_el, ctx) => {
        seen2 = ctx;
        return { dispose: () => undefined };
      }),
      services().services
    );
    expect(seen2?.commands.available('buy')).toBe(true);

    container.replaceChildren();
    let has1: boolean | undefined;
    await mount2(
      registry({
        list: (_el, ctx) => {
          has1 = 'commands' in ctx;
          return { dispose: () => undefined };
        },
      }),
      services().services
    );
    expect(has1).toBe(false);
  });

  it('the latch closes BEFORE the pack disposes: a send from dispose sends nothing', async () => {
    const s = services();
    let fromDispose: CommandOutcome | undefined;
    const mounted = await mount2(
      entry2((_el, ctx) => ({
        dispose: () => {
          void ctx.commands.send('buy', { symbol: 'S' }).then((o) => {
            fromDispose = o;
          });
        },
      })),
      s.services
    );
    mounted.dispose();
    await settle();
    expect(fromDispose).toEqual({ status: 'not-sent', message: 'This panel is closed.' });
    expect(s.submit).not.toHaveBeenCalled();
  });

  it('a context kept after unmount stays closed; a remount gets a working one', async () => {
    const s = services();
    const contexts: PanelContext2[] = [];
    const list: MountPanel2 = (_el, ctx) => {
      contexts.push(ctx);
      return { dispose: () => undefined };
    };
    const first = await mount2(entry2(list), s.services);
    first.dispose();
    container.replaceChildren();
    await mount2(entry2(list), s.services);
    expect(contexts).toHaveLength(2);
    expect((await contexts[0]?.commands.send('buy', { symbol: 'S' }))?.status).toBe('not-sent');
    expect(await contexts[1]?.commands.send('buy', { symbol: 'S' })).toEqual({ status: 'done' });
    expect(s.submit).toHaveBeenCalledTimes(1);
  });

  it('a mount that throws is torn down with its commands closed', async () => {
    const s = services();
    let kept: PanelContext2 | undefined;
    await mount2(
      entry2((_el, ctx) => {
        kept = ctx;
        throw new Error('boom');
      }),
      s.services
    );
    expect(problem()).toBe('List failed to start.');
    expect((await kept?.commands.send('buy', { symbol: 'S' }))?.status).toBe('not-sent');
    expect(s.submit).not.toHaveBeenCalled();
  });

  it('with no command services, nothing is available and nothing sends', async () => {
    let seen: PanelContext2 | undefined;
    await mount2(
      entry2((_el, ctx) => {
        seen = ctx;
        return { dispose: () => undefined };
      }),
      undefined
    );
    expect(seen?.commands.available('buy')).toBe(false);
    expect((await seen?.commands.send('buy', { symbol: 'S' }))?.status).toBe('not-sent');
  });
});

describe('pack view: a declared core type (ADR-0052, #278)', () => {
  // A PENDING pack index: a declared core type's declaration is the framework's, so it never waits.
  const core = (): PackRegistry => withCorePanels(createPackRegistry());
  const kpi = (bind: Record<string, string>): ViewModel =>
    view({ type: 'kpi', bind, options: { suffix: '%' }, coreDeclared: true });

  it('subscribes at once, with no sort when the sort slot (time) is unbound', () => {
    const { h } = mount(core(), kpi({ value: 'v' }));
    expect(h.specs).toHaveLength(1);
    expect(h.specs[0]).toMatchObject({ tableRef: 't', first: 0, last: 239 });
    expect(h.specs[0]?.sort).toBeUndefined();
  });

  it('sorts newest first by the bound time column', () => {
    const { h } = mount(core(), kpi({ value: 'v', time: 'at' }));
    expect(h.specs[0]?.sort).toEqual([{ column: 'at', dir: 'desc' }]);
  });

  it('mounts the tile on the public contract, which reads the window by slot', async () => {
    const { h } = mount(core(), kpi({ value: 'v', time: 'at' }));
    h.subscribed([
      { id: 'v', type: FLOAT64 },
      { id: 'at', type: TIMESTAMP },
    ]);
    await settle();
    h.delta({
      upserts: [
        { key: 'b', index: 0, fields: { v: 12.5, at: 2_000_000 } },
        { key: 'a', index: 1, fields: { v: 10, at: 1_000_000 } },
      ],
      totalRows: 2,
    });
    await vi.waitFor(() => {
      expect(container.querySelector('.sc-kpi-value')?.textContent).toBe('12.5%');
    });
    expect(container.querySelector('.sc-kpi-trend polyline')?.getAttribute('points')).toBe(
      '0.00,100.00 100.00,0.00'
    );
  });

  it('shows the shell problem for a mistyped column, as any declared type does (D8)', async () => {
    const { h } = mount(core(), kpi({ value: 'v' }));
    h.subscribed([{ id: 'v', type: STRING }]);
    await settle();
    expect(problem()).toContain("'value'");
  });

  it('loads with a neutral placeholder, not the pack one (ADR-0054 D3)', () => {
    mount(core(), kpi({ value: 'v' }));
    expect(container.querySelector('.sc-panel-loading')?.textContent).toBe('Loading…');
  });

  it('mounts the markdown panel through its lazy loader, over a string column (#279)', async () => {
    const { h } = mount(
      core(),
      view({ type: 'markdown', bind: { content: 'body' }, options: {}, coreDeclared: true })
    );
    expect(h.specs[0]).toMatchObject({ tableRef: 't', first: 0, last: 0 });
    h.subscribed([{ id: 'body', type: STRING }]);
    await settle();
    h.delta({ upserts: [{ key: 'a', index: 0, fields: { body: '# Hello' } }], totalRows: 1 });
    await vi.waitFor(() => {
      expect(container.querySelector('.sc-markdown h1')?.textContent).toBe('Hello');
    });
  });

  it('a terminal reject while the lazy mount loads wins: the problem stays and nothing mounts', async () => {
    let finish: (mount: MountPanel) => void = () => undefined;
    const mounted = vi.fn();
    const registry = withCorePanels(createPackRegistry(), {
      markdown: () =>
        new Promise<MountPanel>((resolve) => {
          finish = resolve;
        }),
    });
    const { h } = mount(
      registry,
      view({ type: 'markdown', bind: { content: 'body' }, options: {}, coreDeclared: true })
    );
    h.subscribed([{ id: 'body', type: STRING }]);
    h.reject({ terminal: true, message: 'UNAUTHORIZED' });
    finish(() => {
      mounted();
      return { dispose: () => undefined };
    });
    await settle();
    expect(mounted).not.toHaveBeenCalled();
    expect(container.textContent).toContain('UNAUTHORIZED');
  });

  it('a non-terminal reject (a refused filter) leaves the stream, so the pending mount still mounts', async () => {
    let finish: (mount: MountPanel) => void = () => undefined;
    const mounted = vi.fn();
    const registry = withCorePanels(createPackRegistry(), {
      markdown: () =>
        new Promise<MountPanel>((resolve) => {
          finish = resolve;
        }),
    });
    const { h } = mount(
      registry,
      view({ type: 'markdown', bind: { content: 'body' }, options: {}, coreDeclared: true })
    );
    h.subscribed([{ id: 'body', type: STRING }]);
    h.reject({ terminal: false, message: 'bad filter' });
    finish(() => {
      mounted();
      return { dispose: () => undefined };
    });
    await settle();
    expect(mounted).toHaveBeenCalledTimes(1);
  });

  it('a terminal reject after the view mounted unmounts it: dispose runs, and its ctx can no longer paint over the problem', async () => {
    const dispose = vi.fn();
    let seen: PanelContext | undefined;
    const registry = withCorePanels(createPackRegistry(), {
      markdown: () =>
        Promise.resolve((element: HTMLElement, ctx: PanelContext) => {
          seen = ctx;
          element.textContent = 'live markdown';
          return { dispose };
        }),
    });
    const { h } = mount(
      registry,
      view({ type: 'markdown', bind: { content: 'body' }, options: {}, coreDeclared: true })
    );
    h.subscribed([{ id: 'body', type: STRING }]);
    await vi.waitFor(() => {
      expect(container.textContent).toContain('live markdown');
    });
    h.reject({ terminal: true, message: 'UNAUTHORIZED' });
    expect(dispose).toHaveBeenCalledTimes(1);
    expect(container.textContent).toContain('UNAUTHORIZED');
    seen?.reportProblem({ title: 'late paint' });
    expect(container.textContent).toContain('UNAUTHORIZED');
    expect(container.textContent).not.toContain('late paint');
  });
});
