import { describe, expect, it } from 'vitest';

import { interpret, viewCatalog } from './interpreter.js';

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
  views: [
    {
      id: 'view.watchlist',
      title: 'Watchlist',
      panelType: 'table',
      table: 'table.quotes',
      config: {
        columns: [
          { ref: 'symbol', pinned: 'left' },
          { ref: 'bid', format: 'price', flashOnChange: true },
        ],
        defaultSort: [{ column: 'symbol', dir: 'asc' }],
        unknownConfigField: 1,
      },
      requiredRoles: ['viewer'],
    },
    { id: 'view.all', title: 'All', panelType: 'table', table: 'table.quotes' },
    { id: 'view.order', title: 'Order', panelType: 'form', config: { command: 'cmd.submit' } },
  ],
  menus: [
    {
      id: 'menu.market',
      title: 'Market',
      items: [
        { type: 'open-view', view: 'view.watchlist' },
        { type: 'separator' },
        { type: 'builtin', action: 'settings' },
      ],
    },
  ],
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

  it('interprets a table view from its config columns + sort', () => {
    const view = model.views.get('view.watchlist');
    expect(view?.panelType).toBe('table');
    expect(view?.table).toBe('table.quotes');
    expect(view?.columns).toEqual([
      { ref: 'symbol', flashOnChange: false, pinned: 'left' },
      { ref: 'bid', format: 'price', flashOnChange: true },
    ]);
    expect(view?.defaultSort).toEqual([{ column: 'symbol', dir: 'asc' }]);
  });

  it('leaves columns empty when none are configured (the shell renders the runtime schema)', () => {
    // Empty columns ⇒ "render all columns from the SUBSCRIBED schema" — correct for source AND
    // virtual tables (the latter have no static `columns` to default from).
    const view = model.views.get('view.all');
    expect(view?.columns).toEqual([]);
    expect(view?.table).toBe('table.quotes');
  });

  it('reads a form view command from config', () => {
    expect(model.views.get('view.order')?.command).toBe('cmd.submit');
  });

  it('reads menus with their items', () => {
    const menu = model.menus[0];
    expect(menu?.title).toBe('Market');
    expect(menu?.items[0]).toEqual({
      type: 'open-view',
      view: 'view.watchlist',
      action: undefined,
    });
    expect(menu?.items[2]).toEqual({ type: 'builtin', view: undefined, action: 'settings' });
  });

  it('lists the view catalog in document order', () => {
    expect(viewCatalog(model).map((v) => v.id)).toEqual([
      'view.watchlist',
      'view.all',
      'view.order',
    ]);
  });

  it('is lenient — unknown fields are ignored, missing sections default empty', () => {
    const minimal = interpret(JSON.stringify({ app: { id: 'a' } }));
    expect(minimal.app.id).toBe('a');
    expect(minimal.app.title).toBe('a'); // falls back to id
    expect(minimal.tables.size).toBe(0);
    expect(minimal.views.size).toBe(0);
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
    expect(command?.params[0]).toMatchObject({ id: 'symbol', type: 'string', required: true, title: 'Symbol' });
    expect(command?.params[1]).toMatchObject({ id: 'qty', type: 'int64', minimum: 1 });
    expect(command?.params[2]?.values).toEqual(['BUY', 'SELL']);
  });
});

describe('interpret — table v2 config (grid v2 / M6.21)', () => {
  const model = interpret(
    JSON.stringify({
      app: { id: 'a' },
      views: [
        {
          id: 'view.blotter',
          title: 'Blotter',
          panelType: 'table',
          table: 'table.orders',
          config: {
            columns: [
              { ref: 'symbol', pinned: 'left', title: 'Ticker', searchable: true },
              { ref: 'qty', format: 'compactInt', align: 'right', width: 90, flashOnChange: true },
              { ref: 'note' },
            ],
            columnGroups: [{ title: 'Order', children: ['symbol', 'qty'] }],
            defaultSort: [{ column: 'symbol', dir: 'desc' }],
            hierarchy: { parentKey: 'parentOrderId' },
            editable: [
              { column: 'qty', command: 'cmd.amend', valueParam: 'newQty', params: { orderId: 'id' } },
              { column: '', command: 'cmd.x', valueParam: 'v' }, // dropped: no column
              { column: 'note', command: 'cmd.z' }, // dropped: no valueParam
            ],
            userFilter: true,
            search: true,
            updateCadenceMs: 100,
          },
        },
        { id: 'view.order', title: 'Order', panelType: 'form', config: { command: 'cmd.submit' } },
      ],
    })
  );

  const config = model.views.get('view.blotter')?.tableConfig;

  it('parses rich columns (header, format, align, width, pinned, flash)', () => {
    expect(config?.columns).toEqual([
      { ref: 'symbol', title: 'Ticker', format: undefined, width: undefined, align: undefined, flashOnChange: false, pinned: 'left', searchable: true },
      { ref: 'qty', title: undefined, format: 'compactInt', width: 90, align: 'right', flashOnChange: true, pinned: undefined, searchable: false },
      { ref: 'note', title: undefined, format: undefined, width: undefined, align: undefined, flashOnChange: false, pinned: undefined, searchable: false },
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

  it('defaults a bare table view and omits tableConfig for non-table panels', () => {
    const model2 = interpret(
      JSON.stringify({
        app: { id: 'a' },
        views: [{ id: 'v', title: 'V', panelType: 'table', table: 't' }],
      })
    );
    const bare = model2.views.get('v')?.tableConfig;
    expect(bare).toEqual({
      columns: [],
      columnGroups: [],
      hierarchy: undefined,
      editable: [],
      userFilter: false,
      search: false,
      updateCadenceMs: undefined,
      defaultSort: [],
    });
    expect(model.views.get('view.order')?.tableConfig).toBeUndefined();
  });
});
