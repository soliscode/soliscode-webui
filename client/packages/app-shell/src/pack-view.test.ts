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
  type MountPanel,
  type PackModule,
  type PanelContext,
} from '@soliscode/panel-sdk';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { ViewModel } from './interpreter.js';
import { mountPackView, resolveOptions } from './pack-view.js';
import { createPackRegistry, type PackEntry } from './packs.js';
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
}

function harness(): Harness {
  const specs: SubscribeSpec[] = [];
  const updateFilter = vi.fn();
  const unsubscribe = vi.fn();
  let onSubscribed: ((info: SubscribedInfo) => void) | undefined;
  let onDelta: ((d: DecodedDelta) => void) | undefined;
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
        onReject: () => () => undefined,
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
  overrides: Partial<PackModule> = {}
): PackEntry[] {
  return [
    {
      declaration: DECLARATION,
      load: () =>
        Promise.resolve({
          ...definePack({ id: 'probe', version: '1.0.0', contract: 1, views }),
          ...overrides,
        }),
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

function mount(
  entries: PackEntry[],
  v: ViewModel,
  h = harness(),
  p = portal(),
  ho = host()
): { h: Harness; dispose: () => void; p: typeof p; ho: typeof ho } {
  const mounted = mountPackView(container, v, {
    registry: createPackRegistry(entries),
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

  it('a module built for another contract', async () => {
    await ready(registry({ list: () => ({ dispose: () => undefined }) }, { contract: 2 }));
    expect(problem()).toContain('built for contract 2');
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
    expect(reported).toEqual([{ rowKey: 'a' }]);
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
    const vt = createPackRegistry([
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
