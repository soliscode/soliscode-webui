import { SettingsService } from '@soliscode/settings';
import type { ChartViewConfig } from '@soliscode/components';
import { SolisChart, serializeFilter } from '@soliscode/components';
import { PanelStore, createFrameScheduler } from '@soliscode/connection';
import type {
  ConnectionClient,
  Context,
  DecodedDelta,
  SubscribedInfo,
  SubscribeRejection,
  SubscribeSpec,
  SubscriptionChannel,
} from '@soliscode/connection';
import type { ReactElement } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { buildChartSubscribeSpec, mountChartView } from './chart-view.js';
import { wireViewLinking, type LinkCoordinator } from './link-coordinator.js';
import type { ViewModel } from './interpreter.js';
import type { PanelHost } from './panel-host.js';
import { createPanelLinkOverlay } from './panel-link-overlay.js';
import { createPanelSelection } from './panel-selection.js';

// ECharts can't paint under jsdom (no canvas context), so stub the React root: SolisChart is never
// committed, its mount effect never runs echarts.init, and we assert the wiring around it instead.
vi.mock('react-dom/client', () => ({ createRoot: vi.fn() }));

interface RootStub {
  render: ReturnType<typeof vi.fn>;
  unmount: ReturnType<typeof vi.fn>;
}

interface Harness {
  connection: ConnectionClient;
  subscribeSpecs: SubscribeSpec[];
  unsubscribe: ReturnType<typeof vi.fn>;
  updateFilter: ReturnType<typeof vi.fn>;
  emitDelta: (delta: DecodedDelta) => void;
  emitReject: (rejection: SubscribeRejection) => void;
  emitSubscribed: (info: SubscribedInfo) => void;
  emitResnapshot: () => void;
  root: RootStub;
}

function makeHarness(): Harness {
  let deltaCb: ((delta: DecodedDelta) => void) | undefined;
  let rejectCb: ((rejection: SubscribeRejection) => void) | undefined;
  let subscribedCb: ((info: SubscribedInfo) => void) | undefined;
  let resnapshotCb: (() => void) | undefined;
  const subscribeSpecs: SubscribeSpec[] = [];
  const unsubscribe = vi.fn();
  const updateFilter = vi.fn();
  const channel: SubscriptionChannel = {
    subId: 1,
    onSubscribed: (cb) => {
      subscribedCb = cb;
      return () => undefined;
    },
    onDelta: (cb) => {
      deltaCb = cb;
      return () => undefined;
    },
    onReject: (cb) => {
      rejectCb = cb;
      return () => undefined;
    },
    refresh: vi.fn(() => Promise.resolve('applied' as const)),
    onState: () => () => undefined,
    onResnapshot: (cb) => {
      resnapshotCb = cb;
      return () => undefined;
    },
    setViewport: vi.fn(),
    updateSort: vi.fn(),
    updateExpanded: vi.fn(),
    updateFilter,
    locate: vi.fn(() => Promise.resolve({ found: false, index: 0, key: '' })),
    range: vi.fn(() =>
      Promise.resolve({ resolved: false, keys: [], truncated: false, spanCount: 0 })
    ),
    unsubscribe,
  };
  const connection = {
    subscribe: (spec: SubscribeSpec): SubscriptionChannel => {
      subscribeSpecs.push(spec);
      // Only the FIRST subscribe is the live channel whose callbacks the emit* helpers drive. A
      // chart may open a second, transient subscription (the #136 history harvest); handing it the
      // same channel object would let its registrations clobber the live ones, so it gets its own.
      if (subscribeSpecs.length > 1) {
        return {
          ...channel,
          // Every registration must be independent: sharing even one of these lets the transient
          // subscription's callbacks displace the live channel's, so `emitDelta` would drive the
          // harvest instead of the store — a harness lie that hides exactly the bugs this covers.
          onSubscribed: () => () => undefined,
          onDelta: () => () => undefined,
          onReject: () => () => undefined,
          onResnapshot: () => () => undefined,
          refresh: vi.fn(() => Promise.resolve('applied' as const)),
          onState: () => () => undefined,
        };
      }
      return channel;
    },
  } as unknown as ConnectionClient;
  const root: RootStub = { render: vi.fn(), unmount: vi.fn() };
  vi.mocked(createRoot).mockReturnValue(root as unknown as ReturnType<typeof createRoot>);
  return {
    connection,
    subscribeSpecs,
    unsubscribe,
    updateFilter,
    emitDelta: (delta) => deltaCb?.(delta),
    emitReject: (rejection) => rejectCb?.(rejection),
    emitSubscribed: (info) => subscribedCb?.(info),
    emitResnapshot: () => resnapshotCb?.(),
    root,
  };
}

function chartConfig(overrides: Partial<ChartViewConfig> = {}): ChartViewConfig {
  return {
    chartType: 'line',
    series: [{ id: 'px', column: 'price' }],
    xAxis: { column: 'lastUpdate', type: 'time' },
    historyDepth: 500,
    ...overrides,
  };
}

function chartView(overrides: Partial<ViewModel> = {}): ViewModel {
  return {
    id: 'chart0',
    title: 'Price',
    type: 'chart',
    table: 'prices',
    columns: [],
    defaultSort: [],
    chartConfig: chartConfig(),
    ...overrides,
  };
}

const theme = { tokens: () => ({}), onChange: () => () => undefined };
function panelHost(overrides: Partial<PanelHost> = {}): PanelHost {
  return {
    initialViewState: undefined,
    setViewState: vi.fn(),
    selection: createPanelSelection(),
    link: createPanelLinkOverlay(),
    requestReload: vi.fn(),
    // A REAL service with nothing registered, which is the shape a view meets in an app that declares
    // none of these settings: every `get` resolves `undefined` and the view must keep its built-in
    // default. A stub accessor would have made that path untestable here.
    settings: new SettingsService().accessor({
      appId: 'app',
      panelId: 'panel.p',
      viewId: 'chart0',
    }),
    ...overrides,
  };
}
const host = panelHost();
const visibility = { visible: true, onChange: () => () => undefined };

function delta(partial: Partial<DecodedDelta>): DecodedDelta {
  return { upserts: [], patches: [], deletes: [], moves: [], totalRows: 0, ...partial };
}

/** The SolisChart element passed to the (last) root.render call. */
function renderedElement(root: RootStub, call = 0): ReactElement {
  return root.render.mock.calls[call]?.[0] as ReactElement;
}

describe('buildChartSubscribeSpec', () => {
  it('windows a single source row (no seriesKey) with the default cadence', () => {
    expect(buildChartSubscribeSpec('prices', chartConfig())).toEqual({
      tableRef: 'prices',
      first: 0,
      last: 0,
      cadenceMs: 100,
    });
  });

  it('honours the configured cadence', () => {
    expect(buildChartSubscribeSpec('prices', chartConfig({ updateCadenceMs: 250 })).cadenceMs).toBe(
      250
    );
  });

  it('sizes the viewport from seriesCap when the view splits by key', () => {
    expect(
      buildChartSubscribeSpec('prices', chartConfig({ seriesKey: 'symbol', seriesCap: 8 })).last
    ).toBe(7);
  });

  it('falls back to the default window when seriesKey is set without a cap', () => {
    expect(buildChartSubscribeSpec('prices', chartConfig({ seriesKey: 'symbol' })).last).toBe(63);
  });

  it('windows a scatter to its row limit, unsorted and unfiltered (#280 T30)', () => {
    expect(
      buildChartSubscribeSpec(
        'prices',
        chartConfig({ chartType: 'scatter', scatter: { limit: 250 } })
      )
    ).toEqual({ tableRef: 'prices', first: 0, last: 249, cadenceMs: 100 });
  });

  it('windows a histogram to its row limit, and to the default without a binding', () => {
    expect(
      buildChartSubscribeSpec(
        'prices',
        chartConfig({
          chartType: 'histogram',
          histogram: { column: 'price', bins: 5, limit: 40 },
        })
      )
    ).toEqual({ tableRef: 'prices', first: 0, last: 39, cadenceMs: 100 });
    expect(buildChartSubscribeSpec('prices', chartConfig({ chartType: 'histogram' })).last).toBe(
      999
    );
  });
});

/** The child-index path from `node` to the SolisChart element, or undefined when it is absent. */
function pathToChart(node: unknown, path: number[] = []): number[] | undefined {
  if (typeof node !== 'object' || node === null) {
    return undefined;
  }
  const element = node as { type?: unknown; props?: { children?: unknown } };
  if (element.type === SolisChart) {
    return path;
  }
  const children = element.props?.children;
  const list = Array.isArray(children) ? children : [children];
  for (let i = 0; i < list.length; i += 1) {
    const found = pathToChart(list[i], [...path, i]);
    if (found !== undefined) {
      return found;
    }
  }
  return undefined;
}

describe('mountChartView: the T30 note band (#280)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it('adds and removes the note below the chart without moving the chart in the tree', async () => {
    const h = makeHarness();
    const container = document.createElement('div');
    mountChartView(
      container,
      chartView({ chartConfig: chartConfig({ chartType: 'scatter', scatter: { limit: 10 } }) }),
      h.connection,
      theme,
      createFrameScheduler(),
      host,
      visibility
    );
    const first = renderedElement(h.root, 0);
    const chartPath = pathToChart(first);
    expect(chartPath).toBeDefined();
    const chart = (() => {
      let node: unknown = first;
      for (const i of chartPath ?? []) {
        const children = (node as { props: { children: unknown } }).props.children;
        node = Array.isArray(children) ? children[i] : children;
      }
      return node as ReactElement<{ onRowNote?: (note: unknown) => void }>;
    })();
    const onRowNote = chart.props.onRowNote;
    expect(onRowNote).toBeDefined();

    onRowNote?.({ kind: 'points', shown: 10, total: 30, notDrawn: 0 });
    await Promise.resolve();
    const withNote = h.root.render.mock.calls.at(-1)?.[0] as ReactElement;
    // A moved SolisChart remounts, and its unmount disposes the store this mount owns.
    expect(pathToChart(withNote)).toEqual(chartPath);
    expect(JSON.stringify(withNote.props)).toContain('"shown":10');

    onRowNote?.(undefined);
    await Promise.resolve();
    const cleared = h.root.render.mock.calls.at(-1)?.[0] as ReactElement;
    expect(pathToChart(cleared)).toEqual(chartPath);
    expect(JSON.stringify(cleared.props)).not.toContain('"shown"');
  });
});

describe('mountChartView', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });
  afterEach(() => {
    vi.clearAllMocks();
  });

  it('renders SolisChart over a store fed by the subscription', () => {
    const h = makeHarness();
    const container = document.createElement('div');
    const config = chartConfig();

    mountChartView(
      container,
      chartView({ chartConfig: config }),
      h.connection,
      theme,
      createFrameScheduler(),
      host,
      visibility
    );

    expect(h.subscribeSpecs).toEqual([buildChartSubscribeSpec('prices', config)]);
    expect(createRoot).toHaveBeenCalledWith(container);
    const element = renderedElement(h.root);
    expect(element.type).toBe(SolisChart);
    const props = element.props as {
      store: PanelStore;
      config: ChartViewConfig;
      theme: unknown;
      host: unknown;
      visibility: unknown;
    };
    expect(props.config).toBe(config);
    expect(props.theme).toBe(theme);
    expect(props.host).toBe(host);
    expect(props.visibility).toBe(visibility); // panel visibility threaded through to the chart

    // Deltas flow into the rendered chart's store.
    h.emitDelta(
      delta({
        upserts: [{ index: 0, key: 'AAA', fields: { price: 1, lastUpdate: 1 } }],
        totalRows: 1,
      })
    );
    props.store.flush();
    expect(props.store.size()).toBe(1);
  });

  it('resubscribe consume: a link filter overlay re-scopes the subscription, cleared on unlink', () => {
    const h = makeHarness();
    const container = document.createElement('div');
    // An isolated host so the overlay listener doesn't leak across tests.
    const localHost = panelHost();
    const { dispose } = mountChartView(
      container,
      chartView(),
      h.connection,
      theme,
      createFrameScheduler(),
      localHost,
      visibility
    );

    // A link instrument context → the chart re-subscribes filtered to that symbol.
    localHost.link.applyFilter([{ column: 'symbol', op: 'eq', values: ['AAPL'] }]);
    expect(h.updateFilter).toHaveBeenLastCalledWith(
      serializeFilter({ clauses: [{ column: 'symbol', op: 'eq', values: ['AAPL'] }] })
    );

    // Unlink → the overlay clears → the chart restores its unscoped subscription (empty filter).
    localHost.link.applyFilter(null);
    expect(h.updateFilter).toHaveBeenLastCalledWith('');

    dispose();
  });

  it('single-series resubscribe clears-on-repoint; seriesKey leaves eviction to reconcile (#58 item 4)', () => {
    const mount = (
      config: ChartViewConfig
    ): { repoint: ReturnType<typeof vi.spyOn>; dispose: () => void } => {
      const h = makeHarness();
      const localHost = panelHost();
      const { dispose } = mountChartView(
        document.createElement('div'),
        chartView({ chartConfig: config }),
        h.connection,
        theme,
        createFrameScheduler(),
        localHost,
        visibility
      );
      const store = (renderedElement(h.root).props as { store: PanelStore }).store;
      const repoint = vi.spyOn(store, 'repoint');
      return {
        repoint,
        dispose: () => {
          localHost.link.applyFilter([{ column: 'symbol', op: 'eq', values: ['AAPL'] }]); // repoint
          localHost.link.applyFilter(null); // unlink — also a re-scope
          dispose();
        },
      };
    };

    // A single-series chart drops the prior instrument's accumulated points on each re-scope (link + unlink).
    const single = mount(chartConfig());
    single.dispose();
    expect(single.repoint).toHaveBeenCalledTimes(2);

    // A seriesKey chart evicts departed keys on reconcile — repointing would drop a surviving key's history.
    const keyed = mount(chartConfig({ seriesKey: 'symbol' }));
    keyed.dispose();
    expect(keyed.repoint).not.toHaveBeenCalled();
  });

  it('wires gap re-snapshot: arms on resnapshot, swaps the store epoch on the SUBSCRIBED echo', () => {
    const h = makeHarness();
    const container = document.createElement('div');
    mountChartView(container, chartView(), h.connection, theme, createFrameScheduler(), host);
    const store = (renderedElement(h.root).props as { store: PanelStore }).store;

    h.emitDelta(
      delta({ upserts: [{ index: 0, key: 'OLD', fields: { price: 1, lastUpdate: 1 } }] })
    );
    store.flush();
    expect(store.size()).toBe(1);

    h.emitResnapshot(); // worker re-SUBSCRIBES after a gap → store armed, old row kept
    expect(store.status()).toBe('gap_recovering');
    expect(store.size()).toBe(1);

    h.emitSubscribed({ schema: [], totalRows: 1 }); // echo commits the swap
    h.emitDelta(
      delta({ upserts: [{ index: 0, key: 'NEW', fields: { price: 2, lastUpdate: 2 } }] })
    );
    store.flush();
    expect(store.rows().map((r) => r.key)).toEqual(['NEW']); // old epoch dropped
    expect(store.status()).toBe('live');
  });

  it('replaces the chart with an error on a terminal reject (via the React root, not textContent)', () => {
    const h = makeHarness();
    const container = document.createElement('div');
    mountChartView(container, chartView(), h.connection, theme, createFrameScheduler(), host);

    h.emitReject({ terminal: true, code: 7, message: 'no such table', stale: false });

    expect(h.root.render).toHaveBeenCalledTimes(2);
    const error = renderedElement(h.root, 1);
    const props = error.props as { className: string; children: string };
    expect(props.className).toBe('sc-chart-error');
    expect(props.children).toContain('no such table');
    expect(props.children).toContain('7');
  });

  it('ignores a non-terminal reject', () => {
    const h = makeHarness();
    mountChartView(
      document.createElement('div'),
      chartView(),
      h.connection,
      theme,
      createFrameScheduler(),
      host
    );
    h.emitReject({ terminal: false, code: 3, message: 'transient', stale: false });
    expect(h.root.render).toHaveBeenCalledTimes(1); // only the initial SolisChart render
  });

  it('reloads the panel (does not render an error) on a STALE reject — the vtable schema changed (#45)', async () => {
    const h = makeHarness();
    const requestReload = vi.fn();
    const localHost = panelHost({ requestReload });
    mountChartView(
      document.createElement('div'),
      chartView(),
      h.connection,
      theme,
      createFrameScheduler(),
      localHost
    );

    h.emitReject({ terminal: true, code: 6, message: 'schema changed; re-subscribe', stale: true });

    // The reload is deferred to a microtask so the reject dispatch unwinds before the panel remounts.
    expect(requestReload).not.toHaveBeenCalled();
    await Promise.resolve();
    expect(requestReload).toHaveBeenCalledTimes(1);
    // A STALE reject reloads rather than replacing the chart with rejection text (only the initial render).
    expect(h.root.render).toHaveBeenCalledTimes(1);
  });

  it('renders a placeholder and opens no subscription when the chart config is missing', () => {
    const h = makeHarness();
    const container = document.createElement('div');
    const { dispose } = mountChartView(
      container,
      chartView({ chartConfig: undefined }),
      h.connection,
      theme,
      createFrameScheduler(),
      host
    );

    expect(container.textContent).toContain('missing its chart configuration');
    expect(h.subscribeSpecs).toEqual([]);
    expect(createRoot).not.toHaveBeenCalled();
    expect(() => {
      dispose();
    }).not.toThrow();
  });

  it('renders a placeholder when the bound table is missing', () => {
    const h = makeHarness();
    const container = document.createElement('div');
    mountChartView(
      container,
      chartView({ table: undefined }),
      h.connection,
      theme,
      createFrameScheduler(),
      host
    );
    expect(container.textContent).toContain('missing its chart configuration or a bound table');
    expect(h.subscribeSpecs).toEqual([]);
  });

  it('re-adopts an additive config change by re-rendering the chart (O8); reloads on a window change', () => {
    const h = makeHarness();
    const container = document.createElement('div');
    const config = chartConfig();
    const mounted = mountChartView(
      container,
      chartView({ chartConfig: config }),
      h.connection,
      theme,
      createFrameScheduler(),
      host,
      visibility
    );
    expect(h.root.render).toHaveBeenCalledTimes(1);

    // An additive change (a second series) with the same subscription window → re-render in place.
    const grown = chartConfig({
      series: [
        { id: 'px', column: 'price' },
        { id: 'vol', column: 'volume' },
      ],
    });
    expect(mounted.readopt?.(chartView({ chartConfig: grown }))).toBe('adopted');
    expect(h.root.render).toHaveBeenCalledTimes(2);
    expect((renderedElement(h.root, 1).props as { config: ChartViewConfig }).config).toBe(grown);

    // A change that alters the subscription window (seriesKey fan-out) can't adopt against the live
    // channel → the shell reloads the panel.
    const rewindowed = chartConfig({ seriesKey: 'symbol', seriesCap: 8 });
    expect(mounted.readopt?.(chartView({ chartConfig: rewindowed }))).toBe('needs-reload');
    expect(h.root.render).toHaveBeenCalledTimes(2); // no extra render on a needs-reload
  });

  it('unsubscribes and unmounts the root on dispose', async () => {
    const h = makeHarness();
    const { dispose } = mountChartView(
      document.createElement('div'),
      chartView(),
      h.connection,
      theme,
      createFrameScheduler(),
      host
    );

    dispose();
    expect(h.unsubscribe).toHaveBeenCalledTimes(1);
    expect(h.root.unmount).not.toHaveBeenCalled(); // deferred to a microtask
    await Promise.resolve();
    expect(h.root.unmount).toHaveBeenCalledTimes(1);
  });
});

describe('gauge views (#123)', () => {
  const GAUGE = {
    keyColumn: 'core',
    keyValue: 'total',
    column: 'percent',
    min: 0,
    max: 100,
  };

  function gaugeView(binding = GAUGE): ReturnType<typeof chartView> {
    return chartView({
      chartConfig: chartConfig({
        chartType: 'gauge',
        series: [],
        gauge: binding,
      }),
    });
  }

  it('subscribes a SERVER-FILTERED one-row window (the design-review blocker pin)', () => {
    const h = makeHarness();
    mountChartView(
      document.createElement('div'),
      gaugeView(),
      h.connection,
      theme,
      createFrameScheduler(),
      host,
      visibility
    );
    const spec = h.subscribeSpecs[0];
    expect(spec?.first).toBe(0);
    expect(spec?.last).toBe(0);
    // The eq clause on the SINGLE declared key column — an unfiltered [0,0] window would be the
    // first row in record-key order (cpu0, never total).
    expect(spec?.filter).toBe('{"v":1,"all":[{"col":"core","op":"eq","values":["total"]}]}');
  });

  it('a re-pointed binding changes the filter → needs-reload (filter is subscription identity)', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      document.createElement('div'),
      gaugeView(),
      h.connection,
      theme,
      createFrameScheduler(),
      host,
      visibility
    );
    expect(mounted.readopt?.(gaugeView({ ...GAUGE, keyValue: 'cpu0' }))).toBe('needs-reload');
    expect(mounted.readopt?.(gaugeView())).toBe('adopted');
  });

  it('never registers the link filter overlay (both overlay reactions would clobber the binding)', () => {
    const h = makeHarness();
    const isolatedHost = panelHost();
    mountChartView(
      document.createElement('div'),
      gaugeView(),
      h.connection,
      theme,
      createFrameScheduler(),
      isolatedHost,
      visibility
    );
    isolatedHost.link.applyFilter([{ column: 'core', op: 'eq', values: ['cpu3'] }]);
    expect(h.updateFilter).not.toHaveBeenCalled();
  });

  it('an unsupported chartType renders the naming placeholder and never subscribes', () => {
    const h = makeHarness();
    const container = document.createElement('div');
    mountChartView(
      container,
      chartView({ chartConfig: chartConfig({ unsupportedChartType: 'not-a-chart' }) }),
      h.connection,
      theme,
      createFrameScheduler(),
      host,
      visibility
    );
    expect(h.subscribeSpecs).toHaveLength(0);
    const placeholder = container.querySelector('.sc-chart-unsupported');
    expect(placeholder?.textContent).toContain('not-a-chart');
  });

  it('chartType candlestick points at the finance pack instead (ADR-0045 D9)', () => {
    const h = makeHarness();
    const container = document.createElement('div');
    mountChartView(
      container,
      chartView({ chartConfig: chartConfig({ unsupportedChartType: 'candlestick' }) }),
      h.connection,
      theme,
      createFrameScheduler(),
      host,
      visibility
    );
    expect(h.subscribeSpecs).toHaveLength(0);
    expect(container.querySelector('.sc-chart-unsupported')?.textContent).toBe(
      'Candlestick moved to the finance pack: use the view type finance.candlestick.'
    );
  });
});

describe('pie views (#124)', () => {
  const PIE = { category: 'name', value: 'rssTotal', limit: 10 };

  function pieView(binding = PIE): ReturnType<typeof chartView> {
    return chartView({
      chartConfig: chartConfig({
        chartType: 'pie',
        series: [],
        pie: binding,
      }),
    });
  }

  it('subscribes a server-SORTED top-N window — membership IS the ranking (T18)', () => {
    const h = makeHarness();
    mountChartView(
      document.createElement('div'),
      pieView(),
      h.connection,
      theme,
      createFrameScheduler(),
      host,
      visibility
    );
    const spec = h.subscribeSpecs[0];
    expect(spec?.first).toBe(0);
    expect(spec?.last).toBe(9);
    expect(spec?.sort).toEqual([{ column: 'rssTotal', dir: 'desc' }]);
    expect(spec?.filter).toBeUndefined();
  });

  it('a re-pointed value column or limit changes the sort/window → needs-reload', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      document.createElement('div'),
      pieView(),
      h.connection,
      theme,
      createFrameScheduler(),
      host,
      visibility
    );
    // Sort identity compares BY VALUE: a fresh-but-equal spec must adopt, not reload.
    expect(mounted.readopt?.(pieView())).toBe('adopted');
    expect(mounted.readopt?.(pieView({ ...PIE, value: 'cpuTotal' }))).toBe('needs-reload');
    expect(mounted.readopt?.(pieView({ ...PIE, limit: 5 }))).toBe('needs-reload');
  });

  it('registers the link filter overlay (unlike gauge — a pie link filter scopes the population)', () => {
    const h = makeHarness();
    const isolatedHost = panelHost();
    mountChartView(
      document.createElement('div'),
      pieView(),
      h.connection,
      theme,
      createFrameScheduler(),
      isolatedHost,
      visibility
    );
    isolatedHost.link.applyFilter([{ column: 'name', op: 'eq', values: ['chrome'] }]);
    expect(h.updateFilter).toHaveBeenCalledWith(
      serializeFilter({ clauses: [{ column: 'name', op: 'eq', values: ['chrome'] }] })
    );
  });
});

describe('mountChartView — history backfill (#136)', () => {
  const HISTORY = {
    table: 'prices-history',
    orderColumn: 'ts',
    xColumn: 'ts',
    seriesKeyColumn: 'symbol',
    columnFor: { price: 'price' },
  };
  const historyView = (overrides: Partial<ViewModel> = {}): ViewModel =>
    chartView({
      chartConfig: chartConfig({ seriesKey: 'symbol', seriesCap: 8 }),
      chartHistory: HISTORY,
      ...overrides,
    });

  let container: HTMLDivElement;
  beforeEach(() => {
    container = document.createElement('div');
  });

  it('reads history on SUBSCRIBED, and again on each re-SUBSCRIBED (a gap re-reads the epoch)', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      container,
      historyView(),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );
    expect(h.subscribeSpecs).toHaveLength(1); // only the live channel until SUBSCRIBED

    h.emitSubscribed({ schema: [], totalRows: 1 });
    expect(h.subscribeSpecs[1]?.tableRef).toBe('prices-history');
    expect(h.subscribeSpecs[1]?.sort).toEqual([{ column: 'ts', dir: 'desc' }]);

    h.emitResnapshot();
    h.emitSubscribed({ schema: [], totalRows: 1 });
    expect(h.subscribeSpecs[2]?.tableRef).toBe('prices-history');
    mounted.dispose();
  });

  it('keeps the history source across a readopt', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      container,
      historyView(),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );
    const first = (renderedElement(h.root, 0).props as { history?: unknown }).history;
    expect(first).toBeDefined();

    const grown = chartConfig({ seriesKey: 'symbol', seriesCap: 8, historyDepth: 200 });
    expect(mounted.readopt?.(historyView({ chartConfig: grown }))).toBe('adopted');

    // Dropping the prop here would silently disable backfill for the rest of the panel's life.
    expect((renderedElement(h.root, 1).props as { history?: unknown }).history).toBe(first);
    mounted.dispose();
  });

  it('re-harvests rather than reloading when a readopt reshapes the harvested rows', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      container,
      historyView(),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );

    h.emitSubscribed({ schema: [], totalRows: 1 });
    expect(h.subscribeSpecs).toHaveLength(2);

    // The harvest projected its rows through the OLD series column, so they are shaped for the old
    // config. Re-aim and re-harvest rather than forcing a panel reload — this is the O8 additive
    // readopt case, and `start` drops the stale rows before the new ones land.
    const recolumned = chartConfig({
      seriesKey: 'symbol',
      seriesCap: 8,
      series: [{ id: 'px', column: 'volume' }],
    });
    expect(mounted.readopt?.(historyView({ chartConfig: recolumned }))).toBe('adopted');
    expect(h.subscribeSpecs).toHaveLength(3); // re-harvested for the new shape

    // A binding that VANISHES has nothing to re-aim at, so that one does reload.
    expect(mounted.readopt?.(historyView({ chartHistory: undefined }))).toBe('needs-reload');
    mounted.dispose();
  });

  it('does not read history at all for a view with no resolved binding', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      container,
      chartView({ chartConfig: chartConfig({ seriesKey: 'symbol', seriesCap: 8 }) }),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );
    h.emitSubscribed({ schema: [], totalRows: 1 });

    expect(h.subscribeSpecs).toHaveLength(1);
    mounted.dispose();
  });
});

describe('mountChartView — the range control (T24, #137)', () => {
  let container: HTMLDivElement;
  beforeEach(() => {
    container = document.createElement('div');
  });

  const ranged = (overrides: Partial<ChartViewConfig> = {}): ViewModel =>
    chartView({
      chartConfig: chartConfig({
        seriesKey: 'symbol',
        seriesCap: 8,
        xAxis: { column: 'lastUpdate', type: 'time', rangeSpans: [60_000, 300_000] },
        ...overrides,
      }),
    });

  /** The props of the LAST render — the chart is wrapped once a control is present. */
  const renderedChartProps = (call: number): Record<string, unknown> => {
    const element = renderedElement(h.root, call);
    const props = element.props as { children?: unknown };
    // With a control the tree is <div><ChartRangeControl/><div>{chart}</div></div>.
    const kids = props.children;
    if (Array.isArray(kids)) {
      const wrapper = kids[1] as { props?: { children?: { props?: Record<string, unknown> } } };
      return wrapper.props?.children?.props ?? {};
    }
    return element.props as Record<string, unknown>;
  };

  let h: ReturnType<typeof makeHarness>;
  beforeEach(() => {
    h = makeHarness();
  });

  it('passes a range bridge and keeps it across a readopt', () => {
    const mounted = mountChartView(
      container,
      ranged(),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );
    const first = renderedChartProps(0)['rangeBridge'];
    expect(first).toBeDefined();

    // A bare re-render on readopt would drop the wrapper, the control AND the bridge — the fresh
    // chart would then have nothing to bind its setter into, so the control would go dead.
    expect(mounted.readopt?.(ranged({ historyDepth: 200 }))).toBe('adopted');
    expect(renderedChartProps(1)['rangeBridge']).toBe(first);
    mounted.dispose();
  });

  it('does not offer a range control on a gauge or a pie', () => {
    // A gauge/pie config replaces xAxis entirely, so the publish validator never reaches the axis
    // rules — such a document can legally carry `xAxis.ranges`, and a range control over a dial
    // would do nothing.
    for (const chartType of ['gauge', 'pie'] as const) {
      const local = makeHarness();
      const mounted = mountChartView(
        container,
        chartView({
          chartConfig: chartConfig({
            chartType,
            xAxis: { column: 'lastUpdate', type: 'time', rangeSpans: [60_000] },
            ...(chartType === 'gauge'
              ? { gauge: { keyColumn: 'symbol', keyValue: 'A', column: 'price', min: 0, max: 1 } }
              : { pie: { category: 'symbol', value: 'price', limit: 5 } }),
          }),
        }),
        local.connection,
        theme,
        createFrameScheduler(),
        panelHost(),
        undefined
      );
      // Assert on the rendered TYPE: with a control the root renders a wrapper div, and reading
      // `rangeBridge` off that wrapper would be undefined either way — a vacuous test.
      expect(renderedElement(local.root, 0).type).toBe(SolisChart);
      mounted.dispose();
    }
  });

  it('renders no control, and no bridge, when the metadata offers no ranges', () => {
    const mounted = mountChartView(
      container,
      chartView({ chartConfig: chartConfig({ seriesKey: 'symbol', seriesCap: 8 }) }),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );
    expect(renderedElement(h.root, 0).type).toBe(SolisChart);
    expect(
      (renderedElement(h.root, 0).props as { rangeBridge?: unknown }).rangeBridge
    ).toBeUndefined();
    mounted.dispose();
  });
});

describe('mountChartView — the window rides the subscription (T25, #137)', () => {
  let container: HTMLDivElement;
  beforeEach(() => {
    container = document.createElement('div');
  });

  const HISTORY = {
    table: 'prices-history',
    orderColumn: 'ts',
    xColumn: 'ts',
    seriesKeyColumn: 'symbol',
    columnFor: { price: 'price' },
  };
  const windowed = (overrides: Partial<ViewModel> = {}): ViewModel =>
    chartView({
      chartConfig: chartConfig({
        seriesKey: 'symbol',
        seriesCap: 8,
        xAxis: { column: 'ts', type: 'time', microsToMillis: true, rangeSpan: 60_000 },
      }),
      chartHistory: HISTORY,
      ...overrides,
    });

  const priceRow = (ts: number) => ({ index: 0, key: 'k', fields: { symbol: 'A', ts, price: 1 } });

  it('DEFERS the first read until a live row anchors the window', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      container,
      windowed(),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );

    // SUBSCRIBED arrives before the first delta, so there is no anchor yet. Reading here would
    // silently fall back to an unwindowed request and then need a second round-trip.
    h.emitSubscribed({ schema: [], totalRows: 1 });
    expect(h.subscribeSpecs).toHaveLength(1);

    h.emitDelta({
      upserts: [priceRow(9_000_000)],
      patches: [],
      deletes: [],
      moves: [],
      totalRows: 1,
    });
    expect(h.subscribeSpecs).toHaveLength(2);
    // 60s of a millis axis is 60_000_000 micros back from the server's own newest sample.
    expect(JSON.parse(h.subscribeSpecs[1]?.filter ?? '{}')).toEqual({
      v: 1,
      all: [
        { col: 'ts', op: 'gte', values: ['-51000000'] },
        { col: 'ts', op: 'lte', values: ['9000000'] },
      ],
    });
    mounted.dispose();
  });

  it('reads UNWINDOWED when the aggregate orders by a column the chart does not plot', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      container,
      windowed({ chartHistory: { ...HISTORY, orderColumn: 'seq' } }),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );
    h.emitSubscribed({ schema: [], totalRows: 1 });

    // Filtering `seq` while the chart draws `ts` would window by something the user cannot see — so
    // it reads unwindowed, IMMEDIATELY (deferring forever would mean no history at all). Asserting
    // only that the filter is absent would pass just as well if no read had happened, so the read's
    // existence is asserted first.
    expect(h.subscribeSpecs).toHaveLength(2);
    expect(h.subscribeSpecs[1]?.tableRef).toBe('prices-history');
    expect(h.subscribeSpecs[1]?.filter).toBeUndefined();
    mounted.dispose();
  });

  it('re-reads UNWINDOWED when the user widens from a finite range to All', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      container,
      windowed(),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );
    h.emitSubscribed({ schema: [], totalRows: 1 });
    h.emitDelta({
      upserts: [priceRow(9_000_000)],
      patches: [],
      deletes: [],
      moves: [],
      totalRows: 1,
    });
    expect(h.subscribeSpecs).toHaveLength(2);

    // All is the WIDEST ask, so it must re-read — treating "no window" as "nothing to compare"
    // would leave the server window stuck on the previous finite range.
    const bridge = (
      renderedElement(h.root, 0).props as { rangeBridge?: { report: (a: number | null) => void } }
    ).rangeBridge;
    bridge?.report(null);

    expect(h.subscribeSpecs).toHaveLength(3);
    expect(h.subscribeSpecs[2]?.filter).toBeUndefined();
    mounted.dispose();
  });

  it('carries an invalidation across the deferral, so a new epoch does not keep old history', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      container,
      windowed(),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );
    h.emitSubscribed({ schema: [], totalRows: 1 });
    h.emitDelta({
      upserts: [priceRow(9_000_000)],
      patches: [],
      deletes: [],
      moves: [],
      totalRows: 1,
    });

    // A gap re-snapshot drops the anchor with the epoch, so the fresh SUBSCRIBED defers — and the
    // invalidation has to wait WITH it, or the deferred read goes out as an ordinary widen and the
    // previous epoch's rows survive it.
    h.emitResnapshot();
    h.emitSubscribed({ schema: [], totalRows: 1 });
    expect(h.subscribeSpecs).toHaveLength(2); // deferred: no anchor for the new epoch yet

    h.emitDelta({
      upserts: [priceRow(9_500_000)],
      patches: [],
      deletes: [],
      moves: [],
      totalRows: 1,
    });
    expect(h.subscribeSpecs).toHaveLength(3);
    // Windowed against the NEW epoch's anchor, not the one the old epoch left behind.
    expect(JSON.parse(h.subscribeSpecs[2]?.filter ?? '{}')).toEqual({
      v: 1,
      all: [
        { col: 'ts', op: 'gte', values: ['-50500000'] },
        { col: 'ts', op: 'lte', values: ['9500000'] },
      ],
    });
    mounted.dispose();
  });

  it('re-harvests a READOPTED binding with the NEW binding’s window rule, not the old one', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      container,
      windowed(),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );
    h.emitSubscribed({ schema: [], totalRows: 1 });
    h.emitDelta({
      upserts: [priceRow(9_000_000)],
      patches: [],
      deletes: [],
      moves: [],
      totalRows: 1,
    });
    expect(JSON.parse(h.subscribeSpecs[1]?.filter ?? '{}')).toHaveProperty('all');

    // The readopted binding orders by a column the chart does not plot, so the new read must be
    // UNWINDOWED. Harvesting before adopting the new state would aim the old binding's window at
    // the new binding's column — a window over something the user cannot see.
    expect(mounted.readopt?.(windowed({ chartHistory: { ...HISTORY, orderColumn: 'seq' } }))).toBe(
      'adopted'
    );

    expect(h.subscribeSpecs).toHaveLength(3);
    expect(h.subscribeSpecs[2]?.filter).toBeUndefined();
    mounted.dispose();
  });

  it('drops the anchor on a reharvest, so the new shape is not windowed on the old column', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      container,
      windowed(),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );
    h.emitSubscribed({ schema: [], totalRows: 1 });
    h.emitDelta({
      upserts: [priceRow(9_000_000)],
      patches: [],
      deletes: [],
      moves: [],
      totalRows: 1,
    });
    expect(h.subscribeSpecs).toHaveLength(2);

    // A readopt onto a different x column: the anchor was collected under the OLD one, so the read
    // must DEFER for a delta on the new column rather than window around a stale instant.
    const next = windowed({
      chartConfig: chartConfig({
        seriesKey: 'symbol',
        seriesCap: 8,
        xAxis: { column: 'ts2', type: 'time', microsToMillis: true, rangeSpan: 60_000 },
      }),
      chartHistory: { ...HISTORY, xColumn: 'ts2', orderColumn: 'ts2' },
    });
    expect(mounted.readopt?.(next)).toBe('adopted');
    expect(h.subscribeSpecs).toHaveLength(2);

    h.emitDelta({
      upserts: [{ index: 0, key: 'k', fields: { symbol: 'A', ts2: 5_000_000, price: 1 } }],
      patches: [],
      deletes: [],
      moves: [],
      totalRows: 1,
    });
    expect(JSON.parse(h.subscribeSpecs[2]?.filter ?? '{}')).toEqual({
      v: 1,
      all: [
        { col: 'ts2', op: 'gte', values: ['-55000000'] },
        { col: 'ts2', op: 'lte', values: ['5000000'] },
      ],
    });
    mounted.dispose();
  });

  it('mounts cleanly into a channel that ALREADY has a link filter (the overlay replays)', () => {
    // `createPanelLinkOverlay` replays a retained overlay synchronously to a late subscriber (#77),
    // so the handler runs DURING registration — anything it reads must already be initialized.
    const h = makeHarness();
    const overlay = createPanelLinkOverlay();
    overlay.applyFilter([{ column: 'symbol', op: 'eq', values: ['A'] }]);
    const mounted = mountChartView(
      container,
      windowed(),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost({ link: overlay }),
      undefined
    );
    expect(h.updateFilter).toHaveBeenCalled();
    mounted.dispose();
  });

  it('KEEPS the anchor across a projection-only readopt', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      container,
      windowed(),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );
    h.emitSubscribed({ schema: [], totalRows: 1 });
    h.emitDelta({
      upserts: [priceRow(9_000_000)],
      patches: [],
      deletes: [],
      moves: [],
      totalRows: 1,
    });

    // Same x, same binding columns, different SERIES columns: the anchor still names the same
    // instant, so the reharvest must go out NOW rather than defer for a delta that may never come.
    const next = windowed({
      chartConfig: chartConfig({
        seriesKey: 'symbol',
        seriesCap: 8,
        series: [{ id: 'px', column: 'volume' }],
        xAxis: { column: 'ts', type: 'time', microsToMillis: true, rangeSpan: 60_000 },
      }),
      chartHistory: { ...HISTORY, columnFor: { volume: 'volume' } },
    });
    expect(mounted.readopt?.(next)).toBe('adopted');

    expect(h.subscribeSpecs).toHaveLength(3);
    expect(JSON.parse(h.subscribeSpecs[2]?.filter ?? '{}')).toEqual({
      v: 1,
      all: [
        { col: 'ts', op: 'gte', values: ['-51000000'] },
        { col: 'ts', op: 'lte', values: ['9000000'] },
      ],
    });
    mounted.dispose();
  });

  it('reads once, not on every delta, while the window is unchanged', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      container,
      windowed(),
      h.connection,
      theme,
      createFrameScheduler(),
      panelHost(),
      undefined
    );
    h.emitSubscribed({ schema: [], totalRows: 1 });
    const delta = { patches: [], deletes: [], moves: [], totalRows: 1 };
    h.emitDelta({ ...delta, upserts: [priceRow(9_000_000)] });
    h.emitDelta({ ...delta, upserts: [priceRow(9_100_000)] });
    h.emitDelta({ ...delta, upserts: [priceRow(9_200_000)] });

    // Only the deferred first read: a live stream must not re-read history on every tick.
    expect(h.subscribeSpecs).toHaveLength(2);
    mounted.dispose();
  });
});

describe('mountChartView — a kept link scope (ADR-0050)', () => {
  it('cutting the last source of a keep rule neither re-points nor re-subscribes a single-series chart', () => {
    // With real wiring: an identical overlay re-pushed at the cut would re-point the store, and the
    // server sends no diff for an unchanged filter, so the chart would blank. Mutation: apply the
    // overlay on every recompute in link-coordinator.ts → both counts below grow at the cut.
    const h = makeHarness();
    const host = panelHost();
    const view = chartView({
      chartConfig: chartConfig(),
      linking: {
        emits: [],
        consumes: [
          {
            type: 'fdc3.instrument',
            reaction: 'resubscribe',
            fields: { symbol: 'id.ticker' },
            onUnlink: 'keep',
          },
        ],
      },
    });
    const mounted = mountChartView(
      document.createElement('div'),
      view,
      h.connection,
      theme,
      createFrameScheduler(),
      host,
      visibility
    );
    const store = (renderedElement(h.root).props as { store: PanelStore }).store;
    const repoint = vi.spyOn(store, 'repoint');
    let consumer:
      | {
          onContext(c: Context, source: string): void;
          onSourcesChanged(s: ReadonlySet<string>): void;
        }
      | undefined;
    const coordinator: LinkCoordinator = {
      panelId: 'p',
      emit: () => undefined,
      event: () => undefined,
      registerConsumer: (c) => {
        consumer = c;
        return () => undefined;
      },
      dispose: () => undefined,
    };
    const unwire = wireViewLinking(
      view.linking,
      host.selection,
      host.link,
      coordinator,
      undefined,
      undefined,
      { stored: undefined, write: () => undefined }
    );
    consumer?.onContext({ type: 'fdc3.instrument', id: { ticker: 'SIM7' } }, 'i-a');
    const repoints = repoint.mock.calls.length;
    const updates = h.updateFilter.mock.calls.length;

    consumer?.onSourcesChanged(new Set());

    expect(repoint.mock.calls.length).toBe(repoints);
    expect(h.updateFilter.mock.calls.length).toBe(updates);
    unwire();
    mounted.dispose();
  });
});

describe('the heatmap (heatmap.md T31, #126)', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  const HEATMAP = { x: 'sampleTime', y: 'core', value: 'percent', limit: 1000 };
  const heatmapConfig = (binding: Partial<typeof HEATMAP> = {}): ChartViewConfig =>
    chartConfig({
      chartType: 'heatmap',
      series: [],
      xAxis: { column: '', type: 'time' },
      heatmap: { ...HEATMAP, ...binding },
    });

  /** The SolisChart element inside the latest render (wrapped in the note band's column). */
  const latestChart = (
    root: RootStub
  ): ReactElement<{
    config: ChartViewConfig;
    onRowNote?: (note: unknown) => void;
  }> => {
    let node: unknown = root.render.mock.calls.at(-1)?.[0];
    for (const i of pathToChart(node) ?? []) {
      const children = (node as { props: { children: unknown } }).props.children;
      node = Array.isArray(children) ? children[i] : children;
    }
    return node as ReactElement<{ config: ChartViewConfig; onRowNote?: (note: unknown) => void }>;
  };

  it('windows the rows SORTED by x descending, and unsorted without a binding', () => {
    expect(buildChartSubscribeSpec('cpu-history', heatmapConfig({ limit: 300 }))).toEqual({
      tableRef: 'cpu-history',
      first: 0,
      last: 299,
      sort: [{ column: 'sampleTime', dir: 'desc' }],
      cadenceMs: 100,
    });
    expect(
      buildChartSubscribeSpec('cpu-history', chartConfig({ chartType: 'heatmap', series: [] }))
    ).toEqual({ tableRef: 'cpu-history', first: 0, last: 999, cadenceMs: 100 });
  });

  it('renders the T30 note band for a heatmap', async () => {
    const h = makeHarness();
    mountChartView(
      document.createElement('div'),
      chartView({ chartConfig: heatmapConfig() }),
      h.connection,
      theme,
      createFrameScheduler(),
      host,
      visibility
    );
    const onRowNote = latestChart(h.root).props.onRowNote;
    expect(onRowNote).toBeDefined();
    onRowNote?.({ kind: 'rows', shown: 1000, total: 6600, notDrawn: 0 });
    await Promise.resolve();
    const withNote = h.root.render.mock.calls.at(-1)?.[0] as ReactElement;
    expect(JSON.stringify(withNote.props)).toContain('"total":6600');
  });

  it('derives the category kinds from SUBSCRIBED, both ways, and again on a readopt', () => {
    const h = makeHarness();
    const mounted = mountChartView(
      document.createElement('div'),
      chartView({ chartConfig: heatmapConfig() }),
      h.connection,
      theme,
      createFrameScheduler(),
      host,
      visibility
    );
    expect(latestChart(h.root).props.config.heatmap?.xKind).toBeUndefined();
    const renders = h.root.render.mock.calls.length;
    h.emitSubscribed({
      schema: [
        { id: 'sampleTime', type: 6 },
        { id: 'core', type: 1 },
        { id: 'level', type: 4 },
        { id: 'pid', type: 2 },
        { id: 'percent', type: 3 },
      ],
      totalRows: 0,
    });
    expect(h.root.render.mock.calls.length).toBeGreaterThan(renders);
    const amended = latestChart(h.root).props.config.heatmap;
    expect(amended?.xKind).toBe('timestamp');
    expect(amended?.yKind).toBeUndefined();

    // A readopt re-points y at a decimal column: the retained schema re-derives both kinds.
    expect(mounted.readopt?.(chartView({ chartConfig: heatmapConfig({ y: 'level' }) }))).toBe(
      'adopted'
    );
    const readopted = latestChart(h.root).props.config.heatmap;
    expect(readopted?.xKind).toBe('timestamp');
    expect(readopted?.yKind).toBe('decimal');
    expect(mounted.readopt?.(chartView({ chartConfig: heatmapConfig({ y: 'pid' }) }))).toBe(
      'adopted'
    );
    expect(latestChart(h.root).props.config.heatmap?.yKind).toBe('int64');
    mounted.dispose();
  });
});
