import { describe, expect, it } from 'vitest';

import {
  interpret,
  panelCatalog,
  panelViews,
  type AppModel,
  type ConsumeRule,
  type ContextTypeDecl,
  type EmitRule,
  type LinkBinding,
} from './interpreter.js';

/** The (single) view of a single-view panel, for the common assertions. */
function firstView(model: AppModel, panelId: string) {
  const panel = model.panels.get(panelId);
  return panel ? panelViews(panel)[0] : undefined;
}

const DEFINITION = JSON.stringify({
  metadataVersion: '1.0',
  app: { id: 'market-app', version: '1.4.0', title: 'Market', requiredRoles: ['trader'] },
  futureTopLevelField: { ignored: true },
  dataSources: [{ id: 'src.md', plugin: 'p' }],
  tables: [
    {
      id: 'table.quotes',
      type: 'source',
      key: ['symbol'],
      columns: [
        { id: 'symbol', type: 'string' },
        { id: 'bid', type: 'decimal' },
        { id: 'ask', type: 'decimal' },
      ],
      requiredRoles: ['viewer'],
    },
  ],
  panels: [
    {
      id: 'panel.watchlist',
      title: 'Watchlist',
      requiredRoles: ['viewer'],
      view: {
        type: 'table',
        table: 'table.quotes',
        config: {
          columns: [
            { ref: 'symbol', pinned: 'left' },
            { ref: 'bid', format: 'price', flashOnChange: true },
          ],
          defaultSort: [{ column: 'symbol', dir: 'asc' }],
          unknownConfigField: 1,
        },
        linking: {
          emits: [
            { trigger: 'selection', type: 'fdc3.instrument', fields: { 'id.ticker': 'symbol' } },
          ],
          consumes: [
            { type: 'fdc3.instrument', reaction: 'resubscribe', fields: { symbol: 'id.ticker' } },
            { type: 'fdc3.timeRange', reaction: 'bogus', fields: { t: 'x' } },
          ],
        },
      },
    },
    { id: 'panel.all', title: 'All', view: { type: 'table', table: 'table.quotes' } },
    {
      id: 'panel.order',
      title: 'Order',
      view: { type: 'form', config: { command: 'cmd.submit' } },
    },
  ],
  menus: [
    {
      id: 'menu.market',
      title: 'Market',
      items: [
        { type: 'open-panel', panel: 'panel.watchlist' },
        { type: 'separator' },
        { type: 'builtin', action: 'settings' },
      ],
    },
  ],
  contextTypes: [{ type: 'org.soliscode.account', fields: { id: 'string' } }],
});

describe('interpret', () => {
  const model = interpret(DEFINITION);

  it('reads the app info', () => {
    expect(model.app).toEqual({
      id: 'market-app',
      version: '1.4.0',
      title: 'Market',
      requiredRoles: ['trader'],
    });
  });

  it('indexes tables by id with columns + key', () => {
    const table = model.tables.get('table.quotes');
    expect(table?.kind).toBe('source');
    expect(table?.key).toEqual(['symbol']);
    expect(table?.columns.map((c) => c.id)).toEqual(['symbol', 'bid', 'ask']);
    expect(table?.requiredRoles).toEqual(['viewer']);
  });

  it('interprets a single-view table panel from its config columns + sort', () => {
    const panel = model.panels.get('panel.watchlist');
    expect(panel?.layout.kind).toBe('view');
    const view = firstView(model, 'panel.watchlist');
    expect(view?.type).toBe('table');
    expect(view?.table).toBe('table.quotes');
    expect(view?.columns).toEqual([
      { ref: 'symbol', flashOnChange: false, pinned: 'left' },
      { ref: 'bid', format: 'price', flashOnChange: true },
    ]);
    expect(view?.defaultSort).toEqual([{ column: 'symbol', dir: 'asc' }]);
  });

  it('leaves columns empty when none are configured (the shell renders the runtime schema)', () => {
    const view = firstView(model, 'panel.all');
    expect(view?.columns).toEqual([]);
    expect(view?.table).toBe('table.quotes');
  });

  it('reads a form view command from config', () => {
    expect(firstView(model, 'panel.order')?.command).toBe('cmd.submit');
  });

  it('parses a view linking block into emit/consume rules (dropping a bad reaction)', () => {
    const linking: LinkBinding | undefined = firstView(model, 'panel.watchlist')?.linking;
    const expectedEmits: EmitRule[] = [
      { trigger: 'selection', type: 'fdc3.instrument', fields: { 'id.ticker': 'symbol' } },
    ];
    // The fdc3.timeRange consume has reaction 'bogus' → dropped; only the valid resubscribe survives.
    const expectedConsumes: ConsumeRule[] = [
      { type: 'fdc3.instrument', reaction: 'resubscribe', fields: { symbol: 'id.ticker' } },
    ];
    expect(linking?.emits).toEqual(expectedEmits);
    expect(linking?.consumes).toEqual(expectedConsumes);
  });

  it('leaves linking undefined when a view declares none', () => {
    expect(firstView(model, 'panel.all')?.linking).toBeUndefined();
  });

  it('parses top-level contextTypes[]', () => {
    const expected: ContextTypeDecl[] = [
      { type: 'org.soliscode.account', fields: { id: 'string' } },
    ];
    expect(model.contextTypes).toEqual(expected);
  });

  it('reads menus with their items', () => {
    const menu = model.menus[0];
    expect(menu?.title).toBe('Market');
    expect(menu?.items[0]).toEqual({
      type: 'open-panel',
      panel: 'panel.watchlist',
      action: undefined,
    });
    expect(menu?.items[2]).toEqual({ type: 'builtin', panel: undefined, action: 'settings' });
  });

  it('lists the panel catalog in document order', () => {
    expect(panelCatalog(model).map((p) => p.id)).toEqual([
      'panel.watchlist',
      'panel.all',
      'panel.order',
    ]);
  });

  it('parses a multi-view panel with a split layout (app-arranged views)', () => {
    const split = interpret(
      JSON.stringify({
        app: { id: 'a' },
        panels: [
          {
            id: 'panel.trade',
            title: 'Trade',
            layout: {
              direction: 'column',
              children: [
                { size: 2, view: { id: 'grid', type: 'table', table: 't' } },
                { size: 1, view: { id: 'order', type: 'form', config: { command: 'c' } } },
              ],
            },
          },
        ],
      })
    );
    const panel = split.panels.get('panel.trade');
    expect(panel?.layout.kind).toBe('split');
    if (panel?.layout.kind === 'split') {
      expect(panel.layout.direction).toBe('column');
      expect(panel.layout.children.map((c) => c.size)).toEqual([2, 1]);
    }
    const views = panel ? panelViews(panel) : [];
    expect(views.map((v) => v.id)).toEqual(['grid', 'order']);
    expect(views.map((v) => v.type)).toEqual(['table', 'form']);
  });

  it('assigns unique, document-ordered default view ids across nested splits', () => {
    const model = interpret(
      JSON.stringify({
        app: { id: 'a' },
        panels: [
          {
            id: 'panel.multi',
            title: 'Multi',
            layout: {
              direction: 'column',
              children: [
                { size: 1, view: { type: 'table', table: 't' } },
                {
                  size: 1,
                  direction: 'row',
                  children: [
                    { size: 1, view: { type: 'table', table: 't' } },
                    { size: 1, view: { type: 'form', config: { command: 'c' } } },
                  ],
                },
              ],
            },
          },
        ],
      })
    );
    const panel = model.panels.get('panel.multi');
    const ids = panel ? panelViews(panel).map((v) => v.id) : [];
    // Depth-first document order; one counter across the whole panel, NOT split-local — so the
    // nested split's first leaf is `view1`, not a second `view0`. Per-view state keys never collide.
    expect(ids).toEqual(['view0', 'view1', 'view2']);
    expect(new Set(ids).size).toBe(3);
  });

  it('is lenient — unknown fields are ignored, missing sections default empty', () => {
    const minimal = interpret(JSON.stringify({ app: { id: 'a' } }));
    expect(minimal.app.id).toBe('a');
    expect(minimal.app.title).toBe('a'); // falls back to id
    expect(minimal.tables.size).toBe(0);
    expect(minimal.panels.size).toBe(0);
    expect(minimal.commands.size).toBe(0);
    expect(minimal.sounds).toEqual([]);
    expect(minimal.menus).toEqual([]);
  });

  it('parses sounds[] into declarations (event→eventClass, default→asset, userCustomizable)', () => {
    const model = interpret(
      JSON.stringify({
        app: { id: 'a' },
        sounds: [
          { event: 'notification.fill', default: 'sounds/fill.ogg', userCustomizable: true },
          { event: 'system.alert', default: 'sounds/alert.ogg', userCustomizable: false },
          { event: 'notification.reject', default: 'sounds/reject.ogg' }, // omitted → customizable
          { event: '', default: 'x.ogg' }, // dropped: no event
          { event: 'no.asset' }, // dropped: no default
        ],
      })
    );
    expect(model.sounds).toEqual([
      { eventClass: 'notification.fill', asset: 'sounds/fill.ogg', userCustomizable: true },
      { eventClass: 'system.alert', asset: 'sounds/alert.ogg', userCustomizable: false },
      { eventClass: 'notification.reject', asset: 'sounds/reject.ogg', userCustomizable: true },
    ]);
  });

  it('parses commands with typed params for the forms engine', () => {
    const model = interpret(
      JSON.stringify({
        metadataVersion: '1.0',
        app: { id: 'a', version: '1' },
        commands: [
          {
            id: 'cmd.order',
            title: 'Order',
            timeoutMs: 5000,
            unknownOutcomeGuidance: 'check the blotter',
            params: [
              { id: 'symbol', type: 'string', required: true, title: 'Symbol' },
              { id: 'qty', type: 'int64', required: true, minimum: 1 },
              { id: 'side', type: 'enum', values: ['BUY', 'SELL'] },
            ],
          },
        ],
      })
    );
    const command = model.commands.get('cmd.order');
    expect(command?.timeoutMs).toBe(5000);
    expect(command?.unknownOutcomeGuidance).toBe('check the blotter');
    expect(command?.params).toHaveLength(3);
    expect(command?.params[0]).toMatchObject({
      id: 'symbol',
      type: 'string',
      required: true,
      title: 'Symbol',
    });
    expect(command?.params[1]).toMatchObject({ id: 'qty', type: 'int64', minimum: 1 });
    expect(command?.params[2]?.values).toEqual(['BUY', 'SELL']);
  });
});

describe('interpret — table v2 config (grid v2 / M6.21)', () => {
  const model = interpret(
    JSON.stringify({
      app: { id: 'a' },
      panels: [
        {
          id: 'panel.blotter',
          title: 'Blotter',
          view: {
            type: 'table',
            table: 'table.orders',
            config: {
              columns: [
                { ref: 'symbol', pinned: 'left', title: 'Ticker', searchable: true },
                {
                  ref: 'qty',
                  format: 'compactInt',
                  align: 'right',
                  width: 90,
                  flashOnChange: true,
                },
                { ref: 'note' },
              ],
              columnGroups: [{ title: 'Order', children: ['symbol', 'qty'] }],
              defaultSort: [{ column: 'symbol', dir: 'desc' }],
              hierarchy: { parentKey: 'parentOrderId' },
              editable: [
                {
                  column: 'qty',
                  command: 'cmd.amend',
                  valueParam: 'newQty',
                  params: { orderId: 'id' },
                },
                { column: '', command: 'cmd.x', valueParam: 'v' }, // dropped: no column
                { column: 'note', command: 'cmd.z' }, // dropped: no valueParam
              ],
              userFilter: true,
              search: true,
              updateCadenceMs: 100,
            },
          },
        },
        {
          id: 'panel.order',
          title: 'Order',
          view: { type: 'form', config: { command: 'cmd.submit' } },
        },
      ],
    })
  );

  const config = firstView(model, 'panel.blotter')?.tableConfig;

  it('parses rich columns (header, format, align, width, pinned, flash)', () => {
    expect(config?.columns).toEqual([
      {
        ref: 'symbol',
        title: 'Ticker',
        format: undefined,
        width: undefined,
        align: undefined,
        flashOnChange: false,
        pinned: 'left',
        searchable: true,
      },
      {
        ref: 'qty',
        title: undefined,
        format: 'compactInt',
        width: 90,
        align: 'right',
        flashOnChange: true,
        pinned: undefined,
        searchable: false,
      },
      {
        ref: 'note',
        title: undefined,
        format: undefined,
        width: undefined,
        align: undefined,
        flashOnChange: false,
        pinned: undefined,
        searchable: false,
      },
    ]);
  });

  it('parses column groups, hierarchy, filter/search/cadence, and sort', () => {
    expect(config?.columnGroups).toEqual([{ title: 'Order', children: ['symbol', 'qty'] }]);
    expect(config?.hierarchy).toEqual({ parentKey: 'parentOrderId' });
    expect(config?.userFilter).toBe(true);
    expect(config?.search).toBe(true);
    expect(config?.updateCadenceMs).toBe(100);
    expect(config?.defaultSort).toEqual([{ column: 'symbol', dir: 'desc' }]);
  });

  it('parses editable bindings and drops malformed ones', () => {
    expect(config?.editable).toEqual([
      { column: 'qty', command: 'cmd.amend', valueParam: 'newQty', params: { orderId: 'id' } },
    ]);
  });

  it('defaults a bare table view and omits tableConfig for a form view', () => {
    const model2 = interpret(
      JSON.stringify({
        app: { id: 'a' },
        panels: [{ id: 'p', title: 'V', view: { type: 'table', table: 't' } }],
      })
    );
    expect(firstView(model2, 'p')?.tableConfig).toEqual({
      columns: [],
      columnGroups: [],
      hierarchy: undefined,
      editable: [],
      userFilter: false,
      search: false,
      updateCadenceMs: undefined,
      defaultSort: [],
    });
    expect(firstView(model, 'panel.order')?.tableConfig).toBeUndefined();
  });
});

describe('interpret — chart view config (M6.22)', () => {
  const model = interpret(
    JSON.stringify({
      app: { id: 'a' },
      panels: [
        {
          id: 'panel.price-chart',
          title: 'Price',
          view: {
            type: 'chart',
            table: 'table.quotes',
            config: {
              chartType: 'line',
              xAxis: { column: 'ts', type: 'time', format: 'time' },
              series: [
                { id: 's.bid', name: 'Bid', column: 'bid', format: 'price', color: '#26c281' },
                { id: 's.ask', column: 'ask' },
              ],
              seriesKey: 'symbol',
              seriesCap: 8,
              historyDepth: 5000,
              maxPoints: 800,
              updateCadenceMs: 200,
            },
          },
        },
        {
          id: 'panel.ohlc',
          title: 'OHLC',
          view: {
            type: 'chart',
            table: 'table.bars',
            config: {
              chartType: 'candlestick',
              xAxis: { column: 'bucket', type: 'time' },
              series: [
                {
                  id: 's.ohlc',
                  ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' },
                  volume: 'vol',
                },
              ],
            },
          },
        },
        { id: 'panel.bare', title: 'Bare', view: { type: 'chart', table: 't', config: {} } },
        { id: 'panel.grid', title: 'Grid', view: { type: 'table', table: 't' } },
      ],
    })
  );

  it('parses chart type, x-axis, and line/area/bar series bindings', () => {
    const cfg = firstView(model, 'panel.price-chart')?.chartConfig;
    expect(cfg?.chartType).toBe('line');
    expect(cfg?.xAxis).toEqual({ column: 'ts', type: 'time', format: 'time' });
    expect(cfg?.series).toEqual([
      {
        id: 's.bid',
        name: 'Bid',
        column: 'bid',
        ohlc: undefined,
        volume: undefined,
        format: 'price',
        color: '#26c281',
      },
      {
        id: 's.ask',
        name: undefined,
        column: 'ask',
        ohlc: undefined,
        volume: undefined,
        format: undefined,
        color: undefined,
      },
    ]);
    expect(cfg?.seriesKey).toBe('symbol');
    expect(cfg?.seriesCap).toBe(8);
    expect(cfg?.historyDepth).toBe(5000);
    expect(cfg?.maxPoints).toBe(800);
    expect(cfg?.updateCadenceMs).toBe(200);
  });

  it('parses candlestick OHLC + volume bindings', () => {
    const cfg = firstView(model, 'panel.ohlc')?.chartConfig;
    expect(cfg?.chartType).toBe('candlestick');
    expect(cfg?.series[0]).toEqual({
      id: 's.ohlc',
      name: undefined,
      column: undefined,
      ohlc: { open: 'o', high: 'h', low: 'l', close: 'c' },
      volume: 'vol',
      format: undefined,
      color: undefined,
    });
  });

  it('defaults a bare chart config (line, empty series, time x-axis, historyDepth 1000)', () => {
    const cfg = firstView(model, 'panel.bare')?.chartConfig;
    expect(cfg).toEqual({
      chartType: 'line',
      series: [],
      xAxis: { column: '', type: 'time', format: undefined },
      seriesKey: undefined,
      seriesCap: undefined,
      historyDepth: 1000,
      maxPoints: undefined,
      updateCadenceMs: undefined,
    });
  });

  it('omits chartConfig for non-chart views', () => {
    expect(firstView(model, 'panel.grid')?.chartConfig).toBeUndefined();
  });
});

describe('interpret — themes (M6.23)', () => {
  const model = interpret(
    JSON.stringify({
      app: { id: 'a' },
      themes: [
        {
          id: 'theme.midnight',
          kind: 'color',
          mode: 'dark',
          tokens: { semantic: { '--sc-color-bg': '#000' } },
        },
        { id: 'density.cozy', kind: 'density', tokens: { '--sc-row-height': '30px' } },
      ],
      defaultThemes: { light: 'theme.light', dark: 'theme.midnight', density: 'density.cozy' },
    })
  );

  it('parses app themes (color + density) with provenance app', () => {
    expect(model.themes.map((t) => t.id)).toEqual(['theme.midnight', 'density.cozy']);
    const color = model.themes.find((t) => t.id === 'theme.midnight');
    expect(color?.kind).toBe('color');
    if (color?.kind === 'color') {
      expect(color.mode).toBe('dark');
      expect(color.provenance).toBe('app');
      expect(color.tokens.semantic?.['--sc-color-bg']).toBe('#000');
    }
    const density = model.themes.find((t) => t.id === 'density.cozy');
    expect(density?.kind).toBe('density');
    if (density?.kind === 'density') {
      expect(density.tokens['--sc-row-height']).toBe('30px');
    }
  });

  it('parses defaultThemes per axis', () => {
    expect(model.defaultThemes).toEqual({
      light: 'theme.light',
      dark: 'theme.midnight',
      density: 'density.cozy',
    });
  });

  it('defaults to empty themes + undefined defaults when absent', () => {
    const minimal = interpret(JSON.stringify({ app: { id: 'a' } }));
    expect(minimal.themes).toEqual([]);
    expect(minimal.defaultThemes).toEqual({
      light: undefined,
      dark: undefined,
      density: undefined,
    });
  });
});

describe('interpret — settings[] (M6.23 #54)', () => {
  const model = interpret(
    JSON.stringify({
      app: { id: 'market-app' },
      settings: [
        {
          id: 'grid.flashDurationMs',
          title: 'Flash duration',
          type: 'integer',
          default: 250,
          minimum: 0,
          maximum: 2000,
          scopes: ['global', 'app'],
          ui: { group: 'Grid', help: 'ms' },
        },
        {
          id: 'ui.theme.mode',
          title: 'Mode',
          type: 'enum',
          values: ['light', 'dark'],
          default: 'light',
          scopes: ['global'],
        },
        {
          id: 'secret',
          title: 'Secret',
          type: 'string',
          default: '',
          sensitive: true,
          scopes: ['global'],
        },
        // Dropped: unknown type.
        { id: 'bad.type', title: 'Bad', type: 'matrix', default: 0, scopes: ['global'] },
        // Dropped: no valid scope.
        { id: 'no.scope', title: 'No scope', type: 'boolean', default: false, scopes: ['galaxy'] },
        // Dropped: blank id.
        { id: '', title: 'Blank', type: 'boolean', default: false, scopes: ['global'] },
        // Dropped: a NUL in the id would corrupt the value-key separator.
        {
          id: `x${String.fromCharCode(0)}y`,
          title: 'Nul',
          type: 'boolean',
          default: false,
          scopes: ['global'],
        },
      ],
    })
  );

  it('parses valid declarations and drops unrenderable ones', () => {
    // Ignore the framework-emitted chrome.* settings (asserted separately); this covers app settings[].
    expect(model.settings.filter((d) => !d.id.startsWith('chrome.')).map((d) => d.id)).toEqual([
      'grid.flashDurationMs',
      'ui.theme.mode',
      'secret',
    ]);
  });

  it('carries type, bounds, values, scopes, sensitive, and ui hints', () => {
    const flash = model.settings[0];
    expect(flash).toMatchObject({
      type: 'integer',
      default: 250,
      minimum: 0,
      maximum: 2000,
      scopes: ['global', 'app'],
      ui: { group: 'Grid', help: 'ms' },
    });
    expect(model.settings[1]?.values).toEqual(['light', 'dark']);
    expect(model.settings[2]?.sensitive).toBe(true);
  });

  it('filters scopes to the valid set and defaults to empty when absent', () => {
    const withMixedScopes = interpret(
      JSON.stringify({
        app: { id: 'a' },
        settings: [
          {
            id: 's',
            title: 'S',
            type: 'boolean',
            default: false,
            scopes: ['global', 'galaxy', 'panel'],
          },
        ],
      })
    );
    expect(withMixedScopes.settings[0]?.scopes).toEqual(['global', 'panel']);
    // No app settings[] → only the framework-emitted chrome.* settings remain.
    expect(
      interpret(JSON.stringify({ app: { id: 'a' } })).settings.filter(
        (d) => !d.id.startsWith('chrome.')
      )
    ).toEqual([]);
  });
});

describe('interpret — chrome label-style (M6.24 #65)', () => {
  it('emits a chrome.topbar.labelStyle enum setting defaulting from the chrome block', () => {
    const model = interpret(
      JSON.stringify({ app: { id: 'a' }, chrome: { topbar: { labelStyle: 'icon' } } })
    );
    const decl = model.settings.find((d) => d.id === 'chrome.topbar.labelStyle');
    expect(decl).toMatchObject({ type: 'enum', default: 'icon', scopes: ['global', 'app'] });
    expect(decl?.values).toEqual(['icon', 'text', 'both']);
  });

  it('falls back to the framework default (both) when chrome omits it or is invalid', () => {
    expect(
      interpret(JSON.stringify({ app: { id: 'a' } })).settings.find(
        (d) => d.id === 'chrome.topbar.labelStyle'
      )?.default
    ).toBe('both');
    expect(
      interpret(
        JSON.stringify({ app: { id: 'a' }, chrome: { topbar: { labelStyle: 'huge' } } })
      ).settings.find((d) => d.id === 'chrome.topbar.labelStyle')?.default
    ).toBe('both');
  });

  it('reserves chrome.* setting ids — an app settings[] entry using one is dropped', () => {
    const model = interpret(
      JSON.stringify({
        app: { id: 'a' },
        settings: [
          {
            id: 'chrome.topbar.labelStyle',
            title: 'hijack',
            type: 'enum',
            values: ['x'],
            default: 'x',
            scopes: ['global'],
          },
          { id: 'app.ok', title: 'OK', type: 'boolean', default: false, scopes: ['global'] },
        ],
      })
    );
    const chromeDecls = model.settings.filter((d) => d.id === 'chrome.topbar.labelStyle');
    expect(chromeDecls).toHaveLength(1); // only the framework-emitted one
    expect(chromeDecls[0]?.default).toBe('both'); // not the app's 'x'
    expect(model.settings.some((d) => d.id === 'app.ok')).toBe(true);
  });
});
