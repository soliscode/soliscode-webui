import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it, vi } from 'vitest';

import type { ColumnFormat } from '@soliscode/components';

import { toolbarSlot } from './action-placement.js';
import { buildMenu, describeMenu } from './menu-model.js';
import {
  FRAMEWORK_ACTION_IDS,
  parseAppModel,
  KNOWN_DIALOGS,
  panelCatalog,
  panelViews,
  type AppModel,
  type ConsumeRule,
  type ContextTypeDecl,
  type EmitRule,
  type LinkBinding,
  viewEmitsPanelEvents,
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

/**
 * The global ids the DOCUMENT declares. The framework registers actions of its own at global scope
 * (`chrome.move-to-window`, #119) — deliberately, so one declaration serves every panel header — and
 * a test about what a document produces should not have to restate that in every assertion. The
 * emission itself is pinned by its own test below, so filtering here hides nothing.
 */
function declaredIds(actions: readonly { id: string }[]): string[] {
  return actions.map((a) => a.id).filter((id) => !FRAMEWORK_ACTION_IDS.includes(id));
}

function declaredGlobalIds(model: AppModel): string[] {
  return model.actions
    .atScope({ kind: 'global' })
    .map((a) => a.id)
    .filter((id) => !FRAMEWORK_ACTION_IDS.includes(id));
}

describe('interpret', () => {
  const model = parseAppModel(DEFINITION);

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
    // No `format` on `bid`, although the document declares one: this fixture is metadataVersion
    // 1.0 and the ICU-pattern grammar is 1.13 (ADR-0034). The declared value is `"price"` — an old
    // NAMED format this project does not adopt — which is exactly the case the gate exists for: the
    // field predates the grammar, so an un-gated reader interprets a pre-1.13 value as a pattern.
    expect(view?.columns).toEqual([
      { ref: 'symbol', flashOnChange: false, pinned: 'left' },
      { ref: 'bid', flashOnChange: true },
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

  it('reads menus: open-panel items DROP (ADR-0022), separators + builtins survive the lowering', () => {
    const menu = model.menus[0];
    expect(menu?.title).toBe('Market');
    // The open-panel item (index 0 in the document) is dropped whole — removed at metadataVersion
    // 1.1 and dropped in ANY document so stored 1.0 definitions degrade to thinner menus. Its
    // lowered id keeps the DOCUMENT index (2), so ids stay stable against later item edits.
    expect(model.actions.get('legacy-menu:menu.market:0')).toBeUndefined();
    expect(menu?.items).toHaveLength(2);
    // The separator survives as a layout entry with no action (menu order survives the lowering).
    expect(menu?.items[0]).toEqual({ type: 'separator' });
    // The builtin lowers with the framework builtin label + icon, keyed by its document index.
    expect(menu?.items[1]).toEqual({ type: 'builtin', actionId: 'legacy-menu:menu.market:2' });
    const builtin = model.actions.get('legacy-menu:menu.market:2');
    expect(builtin?.target).toEqual({ kind: 'builtin', action: 'settings' });
    expect(builtin?.label).toBe('Settings');
    expect(builtin?.icon).toBe('settings');
  });

  it('supports the add-panel builtin with its framework defaults (ADR-0022 slice 3)', () => {
    const model2 = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        menus: [{ id: 'menu.m', items: [{ type: 'builtin', action: 'add-panel' }] }],
      })
    );
    const lowered = model2.actions.get('legacy-menu:menu.m:0');
    expect(lowered?.target).toEqual({ kind: 'builtin', action: 'add-panel' });
    expect(lowered?.label).toBe('Add Panel');
    expect(lowered?.icon).toBe('plus');
    expect(lowered?.description).toBe('Add a panel to the layout');
  });

  it('lists the panel catalog in document order', () => {
    expect(panelCatalog(model).map((p) => p.id)).toEqual([
      'panel.watchlist',
      'panel.all',
      'panel.order',
    ]);
  });

  describe('interpret — global actions[] (ADR-0019 Phase A, #65)', () => {
    const withActions = (actions: unknown[]): AppModel =>
      parseAppModel(JSON.stringify({ app: { id: 'a' }, actions }));

    it('parses openPanel + builtin targets with their presentation, in document order', () => {
      const model2 = withActions([
        {
          name: 'open-blotter',
          label: 'Blotter',
          icon: 'table',
          description: 'Open the order blotter',
          target: { openPanel: 'panel.blotter' },
        },
        { name: 'app-settings', label: 'Settings', target: { builtin: 'settings' } },
      ]);
      expect(declaredGlobalIds(model2)).toEqual(['open-blotter', 'app-settings']);
      const blotter = model2.actions.get('open-blotter');
      expect(blotter).toEqual({
        id: 'open-blotter',
        label: 'Blotter',
        icon: 'table',
        description: 'Open the order blotter',
        target: { kind: 'openPanel', panel: 'panel.blotter' },
        // A global action now carries the §7 scope-qualified wire id too (ADR-0029 §6): it had never
        // been minted on this registration path, so a global action could not be named on the wire —
        // and a pin entry names one.
        scopedId: 'global:#open-blotter',
      });
      expect(model2.actions.get('app-settings')?.target).toEqual({
        kind: 'builtin',
        action: 'settings',
      });
    });

    it('accepts an { asset } icon ref', () => {
      const model2 = withActions([
        { name: 'a1', target: { openPanel: 'p' }, icon: { asset: 'icons/x.svg' } },
      ]);
      expect(model2.actions.get('a1')?.icon).toEqual({ asset: 'icons/x.svg' });
    });

    it('keeps a command target (B5a) and an intent target (#69)', () => {
      const model2 = withActions([
        { name: 'run-cmd', target: { command: 'cmd.order' } },
        { name: 'go', target: { intent: 'navigate' } },
        { name: 'keep', target: { openPanel: 'p' } },
      ]);
      expect(declaredGlobalIds(model2)).toEqual(['run-cmd', 'go', 'keep']);
      expect(model2.actions.get('run-cmd')?.target).toEqual({
        kind: 'command',
        mode: 'form',
        command: 'cmd.order',
      });
      expect(model2.actions.get('go')?.target).toEqual({ kind: 'intent', intent: 'navigate' });
    });

    it('parses an intent target with an FDC3 context, dropping a context without a `type` (#69)', () => {
      const model2 = withActions([
        {
          name: 'chart',
          target: {
            intent: 'ViewChart',
            context: { type: 'fdc3.instrument', id: { ticker: 'AAPL' } },
          },
        },
        { name: 'no-type', target: { intent: 'ViewChart', context: { id: { ticker: 'AAPL' } } } },
        { name: 'ctx-array', target: { intent: 'ViewChart', context: ['not', 'an', 'object'] } },
      ]);
      expect(declaredGlobalIds(model2)).toEqual(['chart']);
      expect(model2.actions.get('chart')?.target).toEqual({
        kind: 'intent',
        intent: 'ViewChart',
        context: { type: 'fdc3.instrument', id: { ticker: 'AAPL' } },
      });
    });

    it('drops an intent with a whitespace-only name or context type (matches the server isBlank) (#69)', () => {
      const model2 = withActions([
        { name: 'blank-intent', target: { intent: '   ' } },
        { name: 'blank-type', target: { intent: 'ViewChart', context: { type: '  ' } } },
        { name: 'ok', target: { intent: 'ViewChart' } },
      ]);
      expect(declaredGlobalIds(model2)).toEqual(['ok']);
    });

    it('carries requiredRoles on an action as a hide hint, absent when undeclared (#68)', () => {
      const model2 = withActions([
        { name: 'gated', requiredRoles: ['trader'], target: { builtin: 'settings' } },
        { name: 'plain', target: { builtin: 'settings' } },
        { name: 'bad-roles', requiredRoles: 'trader', target: { builtin: 'settings' } },
      ]);
      expect(model2.actions.get('gated')?.requiredRoles).toEqual(['trader']);
      expect(model2.actions.get('plain')?.requiredRoles).toBeUndefined();
      // A non-array requiredRoles is ignored (no hint), the action still kept — matching the server's
      // reject/client-keep divergence pinned by the drift fixture.
      expect(model2.actions.get('bad-roles')?.requiredRoles).toBeUndefined();
    });

    it('compiles a command bind (each value an action-expression) and defaults mode to form', () => {
      const model2 = withActions([
        {
          name: 'amend',
          target: { command: 'cmd.order', bind: { qty: 'row.qty', side: "'BUY'" } },
        },
      ]);
      const target = model2.actions.get('amend')?.target;
      expect(target?.kind).toBe('command');
      if (target?.kind === 'command') {
        expect(target.command).toBe('cmd.order');
        expect(target.bind?.['qty']?.eval({ row: { qty: 5 } })).toBe(5);
        expect(target.bind?.['side']?.eval({})).toBe('BUY'); // a literal is a quoted expression
      }
    });

    it('parses bulk "per-row"/"array" onto a command target; drops unknown/submit-mode bulk (fail-closed)', () => {
      const model2 = withActions([
        {
          name: 'bulk-perrow',
          target: { command: 'cmd.x', bulk: 'per-row', bind: { qty: 'row.qty' } },
        },
        {
          name: 'bulk-array',
          target: { command: 'cmd.x', bulk: 'array', bind: { ids: 'selection.keys' } },
        },
        // A submit-mode array RUNS from ADR-0029 slice 4 — it was dropped only while the mode was
        // deferred, and this fixture said exactly that.
        { name: 'bulk-array-submit', target: { command: 'cmd.x', bulk: 'array', mode: 'submit' } },
        { name: 'bulk-bogus', target: { command: 'cmd.x', bulk: 'nope' } },
        { name: 'no-bulk', target: { command: 'cmd.x' } },
      ]);
      // An UNKNOWN bulk mode still drops; a submit-mode target no longer does.
      expect(declaredGlobalIds(model2)).toEqual([
        'bulk-perrow',
        'bulk-array',
        'bulk-array-submit',
        'no-bulk',
      ]);
      const target = model2.actions.get('bulk-perrow')?.target;
      expect(target?.kind).toBe('command');
      if (target?.kind === 'command') {
        expect(target.bulk).toBe('per-row');
        expect(target.bind?.['qty']?.eval({ row: { qty: 7 } })).toBe(7);
      }
      const array = model2.actions.get('bulk-array')?.target;
      if (array?.kind === 'command') {
        expect(array.bulk).toBe('array');
        expect(array.bind?.['ids']?.eval({ selection: { keys: ['A', 'B'] } })).toEqual(['A', 'B']);
      }
      const plain = model2.actions.get('no-bulk')?.target; // single-target: no bulk
      if (plain?.kind === 'command') {
        expect(plain.bulk).toBeUndefined();
      }
    });

    it('drops a command action whose bind wont parse, a non-string bind, or an UNKNOWN mode', () => {
      const model2 = withActions([
        { name: 'bad-bind', target: { command: 'cmd.x', bind: { qty: '1 +' } } },
        { name: 'non-string-bind', target: { command: 'cmd.x', bind: { qty: 42 } } },
        // An unrecognised mode still fails closed, exactly as an unknown bulk mode does.
        { name: 'bogus-mode', target: { command: 'cmd.x', mode: 'fire' } },
        // A `confirm` under form mode is dropped too: publish rejects it, and dropping here keeps the
        // two sides agreeing about what the document means rather than silently ignoring the confirm.
        { name: 'confirm-without-submit', target: { command: 'cmd.x', confirm: 'Sure?' } },
        { name: 'ok', target: { command: 'cmd.x' } },
      ]);
      expect(declaredGlobalIds(model2)).toEqual(['ok']);
    });

    it('normalises `mode` and keeps a submit target with its confirm (ADR-0029 §9b)', () => {
      const model2 = withActions([
        { name: 'implicit', target: { command: 'cmd.x' } },
        { name: 'explicit-form', target: { command: 'cmd.x', mode: 'form' } },
        {
          name: 'submits',
          target: { command: 'cmd.x', mode: 'submit', confirm: 'Cancel {row.key}?' },
        },
      ]);
      const modeOf = (id: string): unknown => {
        const t = model2.actions.get(id)?.target;
        return t?.kind === 'command' ? t.mode : undefined;
      };
      // Never absent: an omitted mode is `form`, which is what every published document has meant so
      // far — so no consumer has to re-derive the default.
      expect(modeOf('implicit')).toBe('form');
      expect(modeOf('explicit-form')).toBe('form');
      expect(modeOf('submits')).toBe('submit');
      const submit = model2.actions.get('submits')?.target;
      expect(submit?.kind === 'command' ? submit.confirm : undefined).toBe('Cancel {row.key}?');
    });

    it('keeps actions with guards/selection, compiling enabledWhen/visibleWhen (Phase B)', () => {
      const model2 = withActions([
        { name: 'guarded', target: { openPanel: 'p' }, enabledWhen: 'selection.count > 0' },
        { name: 'hidden', target: { openPanel: 'p' }, visibleWhen: 'false' },
        {
          name: 'bound',
          target: { openPanel: 'p' },
          selection: { mode: 'single', min: 1, max: 1 },
        },
        { name: 'plain', target: { openPanel: 'p' } },
      ]);
      expect(declaredGlobalIds(model2)).toEqual(['guarded', 'hidden', 'bound', 'plain']);
      // The guards compile to evaluators; `bound` carries its parsed selection spec.
      expect(model2.actions.get('guarded')?.enabledWhen?.bool({ selection: { count: 2 } })).toBe(
        true
      );
      expect(model2.actions.get('hidden')?.visibleWhen?.bool({})).toBe(false);
      expect(model2.actions.get('bound')?.selection).toEqual({ mode: 'single', min: 1, max: 1 });
    });

    it('drops an action whose guard will not parse (fail-closed, so it never renders always-enabled)', () => {
      const model2 = withActions([
        { name: 'broken', target: { openPanel: 'p' }, enabledWhen: '1 +' },
        { name: 'ok', target: { openPanel: 'p' }, visibleWhen: 'selection.count > 0' },
      ]);
      expect(declaredGlobalIds(model2)).toEqual(['ok']);
    });

    it('drops an action with a non-string guard (never renders unguarded)', () => {
      const model2 = withActions([
        { name: 'bad', target: { openPanel: 'p' }, enabledWhen: 42 },
        { name: 'obj', target: { openPanel: 'p' }, visibleWhen: {} },
        { name: 'ok', target: { openPanel: 'p' } },
      ]);
      expect(declaredGlobalIds(model2)).toEqual(['ok']);
    });

    it('drops a duplicate action name (first-wins; the client drop is defensive vs the server validator)', () => {
      const model2 = withActions([
        { name: 'dup', label: 'First', target: { openPanel: 'p1' } },
        { name: 'dup', label: 'Second', target: { openPanel: 'p2' } },
      ]);
      expect(declaredGlobalIds(model2)).toHaveLength(1);
      expect(model2.actions.get('dup')?.label).toBe('First');
    });

    it('fails closed on a multi-target action (a Phase-A key mixed with a Phase-B one)', () => {
      const model2 = withActions([
        { name: 'mixed', target: { openPanel: 'p', command: 'cmd.x' } },
        { name: 'plain', target: { openPanel: 'p' } },
      ]);
      // `mixed` declares openPanel AND command → ambiguous, dropped (never silently resolves openPanel).
      expect(declaredGlobalIds(model2)).toEqual(['plain']);
    });

    it('drops a builtin target the framework does not support (no dead no-op button)', () => {
      const model2 = withActions([
        { name: 'bad', target: { builtin: 'frobnicate' } },
        { name: 'good', target: { builtin: 'notifications' } },
      ]);
      expect(declaredGlobalIds(model2)).toEqual(['good']);
    });

    it('drops a metadata action that squats the reserved legacy-menu: namespace', () => {
      const model2 = parseAppModel(
        JSON.stringify({
          app: { id: 'a' },
          actions: [{ name: 'legacy-menu:menu.main:0', target: { openPanel: 'evil' } }],
          menus: [
            { id: 'menu.main', title: 'M', items: [{ type: 'builtin', action: 'notifications' }] },
          ],
        })
      );
      // The metadata squatter is dropped; the lowered menu action owns its reserved id.
      expect(model2.actions.get('legacy-menu:menu.main:0')?.target).toEqual({
        kind: 'builtin',
        action: 'notifications',
      });
    });

    it('leaves a menu item action-less when its lowered id collides (duplicate menu ids)', () => {
      const model2 = parseAppModel(
        JSON.stringify({
          app: { id: 'a' },
          menus: [
            { id: 'dup', title: 'A', items: [{ type: 'builtin', action: 'notifications' }] },
            { id: 'dup', title: 'B', items: [{ type: 'builtin', action: 'settings' }] },
          ],
        })
      );
      // Both generate `legacy-menu:dup:0`; the first wins the registry, the second item gets no
      // actionId — leaving menu 2 with no actionable item, so the whole menu is omitted (#108).
      expect(model2.actions.get('legacy-menu:dup:0')?.target).toEqual({
        kind: 'builtin',
        action: 'notifications',
      });
      expect(model2.menus).toHaveLength(1);
    });

    it('omits a menu left without any actionable item (inert-heading guard, #108)', () => {
      const model2 = parseAppModel(
        JSON.stringify({
          app: { id: 'a' },
          metadataVersion: '1.0',
          panels: [{ id: 'panel.a', title: 'A', view: { type: 'custom' } }],
          menus: [
            { id: 'm1', title: 'Panels', items: [{ type: 'open-panel', panel: 'panel.a' }] },
            { id: 'm2', title: 'Sep', items: [{ type: 'separator' }] },
            { id: 'm3', title: 'Live', items: [{ type: 'builtin', action: 'settings' }] },
          ],
        })
      );
      // m1's only item dropped (open-panel), m2 holds only a separator → both omitted; m3 renders.
      expect(model2.menus.map((m) => m.id)).toEqual(['m3']);
    });

    it('drops open-panel menu items whole, in documents of any version (ADR-0022)', () => {
      const errors = vi.spyOn(console, 'error').mockImplementation(() => undefined);
      try {
        const model2 = parseAppModel(
          JSON.stringify({
            app: { id: 'a' },
            metadataVersion: '1.0',
            panels: [{ id: 'panel.a', title: 'A', view: { type: 'custom' } }],
            menus: [
              {
                id: 'm',
                title: 'M',
                items: [
                  { type: 'open-panel', panel: 'panel.a' },
                  { type: 'builtin', action: 'notifications' },
                ],
              },
            ],
          })
        );
        // The whole item is gone (no action-less placeholder), the builtin survives with its
        // document-index id, and the drop is a console error naming the type.
        expect(model2.menus[0]?.items).toEqual([{ type: 'builtin', actionId: 'legacy-menu:m:1' }]);
        expect(model2.actions.get('legacy-menu:m:0')).toBeUndefined();
        expect(errors).toHaveBeenCalledWith(expect.stringContaining("'open-panel'"));
      } finally {
        errors.mockRestore();
      }
    });

    it('hard-errors on a metadataVersion MAJOR mismatch, tolerates an unknown minor', () => {
      expect(() =>
        parseAppModel(JSON.stringify({ app: { id: 'a' }, metadataVersion: '2.0' }))
      ).toThrow(/metadataVersion major 2/);
      // An unknown MINOR within major 1 interprets with the rules we know (additive tolerance).
      expect(
        parseAppModel(JSON.stringify({ app: { id: 'a' }, metadataVersion: '1.7' })).app.id
      ).toBe('a');
    });

    it('drops an unsupported builtin menu item (parity with the old resolveBuiltin skip, #50)', () => {
      const model2 = parseAppModel(
        JSON.stringify({
          app: { id: 'a' },
          menus: [
            {
              id: 'm',
              title: 'M',
              items: [
                { type: 'builtin', action: 'frobnicate' },
                { type: 'builtin', action: 'notifications' },
              ],
            },
          ],
        })
      );
      expect(model2.menus[0]?.items[0]).toEqual({ type: 'builtin' }); // unsupported → no action
      expect(model2.menus[0]?.items[1]?.actionId).toBe('legacy-menu:m:1'); // supported → lowered
    });
  });

  it('parses a multi-view panel with a split layout (app-arranged views)', () => {
    const split = parseAppModel(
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
    const model = parseAppModel(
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
    const minimal = parseAppModel(JSON.stringify({ app: { id: 'a' } }));
    expect(minimal.app.id).toBe('a');
    expect(minimal.app.title).toBe('a'); // falls back to id
    expect(minimal.tables.size).toBe(0);
    expect(minimal.panels.size).toBe(0);
    expect(minimal.commands.size).toBe(0);
    expect(minimal.sounds).toEqual([]);
    expect(minimal.menus).toEqual([]);
  });

  it('parses sounds[] into declarations (event→eventClass, default→asset, userCustomizable)', () => {
    const model = parseAppModel(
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
    const model = parseAppModel(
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
              { id: 'linkedIds', type: 'list', items: 'string' },
            ],
          },
        ],
      })
    );
    const command = model.commands.get('cmd.order');
    expect(command?.timeoutMs).toBe(5000);
    expect(command?.unknownOutcomeGuidance).toBe('check the blotter');
    expect(command?.params).toHaveLength(4);
    expect(command?.params[0]).toMatchObject({
      id: 'symbol',
      type: 'string',
      required: true,
      title: 'Symbol',
    });
    expect(command?.params[1]).toMatchObject({ id: 'qty', type: 'int64', minimum: 1 });
    expect(command?.params[2]?.values).toEqual(['BUY', 'SELL']);
    // #67: a `list` param's element type (`items`) must survive interpretation, else the field contract
    // can't compile the per-element rules and the ListField control is dead.
    expect(command?.params[3]).toMatchObject({ id: 'linkedIds', type: 'list', items: 'string' });
  });
});

describe('interpret — scoped actions (ADR-0019 Phase B/B2, #65)', () => {
  const model = parseAppModel(
    JSON.stringify({
      app: { id: 'a' },
      actions: [{ name: 'g', target: { openPanel: 'panel.x' } }],
      panels: [
        {
          id: 'panel.x',
          title: 'X',
          actions: [{ name: 'p', target: { builtin: 'settings' } }],
          layout: {
            direction: 'row',
            children: [
              {
                view: {
                  id: 'grid',
                  type: 'table',
                  table: 't',
                  actions: [{ name: 'v', target: { builtin: 'settings' } }],
                  config: {
                    rowActions: [
                      {
                        name: 'r',
                        target: { openPanel: 'panel.x' },
                        selection: { mode: 'multi', min: 1 },
                      },
                    ],
                  },
                },
              },
            ],
          },
        },
      ],
    })
  );

  it('registers panel/view/row actions at their scopes, keyed by panelId(/viewId)', () => {
    expect(declaredGlobalIds(model)).toEqual(['g']);
    expect(model.actions.atScope({ kind: 'panel', panelId: 'panel.x' }).map((a) => a.id)).toEqual([
      'p',
    ]);
    expect(
      model.actions.atScope({ kind: 'view', panelId: 'panel.x', viewId: 'grid' }).map((a) => a.id)
    ).toEqual(['v']);
    expect(
      model.actions.atScope({ kind: 'row', panelId: 'panel.x', viewId: 'grid' }).map((a) => a.id)
    ).toEqual(['r']);
  });

  it('resolveWithScope() tags each action with its declaring scope, nearest-first', () => {
    const tagged = model.actions
      .resolveWithScope({ kind: 'row', panelId: 'panel.x', viewId: 'grid' })
      .filter((m) => !FRAMEWORK_ACTION_IDS.includes(m.action.id))
      .map((e) => [e.action.id, e.scope]);
    expect(tagged).toEqual([
      ['r', 'row'],
      ['v', 'view'],
      ['p', 'panel'],
      ['g', 'global'],
    ]);
  });

  it('resolve() unions the inheritance chain nearest-first (row ▷ view ▷ panel ▷ global)', () => {
    const rowChain = model.actions
      .resolve({ kind: 'row', panelId: 'panel.x', viewId: 'grid' })
      .filter((a) => !FRAMEWORK_ACTION_IDS.includes(a.id))
      .map((a) => a.id);
    expect(rowChain).toEqual(['r', 'v', 'p', 'g']);
    // A panel surface sees only panel + global.
    expect(declaredIds(model.actions.resolve({ kind: 'panel', panelId: 'panel.x' }))).toEqual([
      'p',
      'g',
    ]);
    // The row action carries its parsed selection requirement.
    expect(model.actions.get('r')).toBeUndefined(); // scoped (non-global) actions aren't in get()
  });

  it('nearest-scope wins on a duplicate name across the chain', () => {
    const scoped = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        actions: [{ name: 'act', label: 'Global', target: { builtin: 'settings' } }],
        panels: [
          {
            id: 'panel.x',
            title: 'X',
            actions: [{ name: 'act', label: 'Panel', target: { builtin: 'settings' } }],
            view: { type: 'custom' },
          },
        ],
      })
    );
    const resolved = scoped.actions
      .resolve({ kind: 'panel', panelId: 'panel.x' })
      .filter((a) => !FRAMEWORK_ACTION_IDS.includes(a.id));
    expect(resolved.map((a) => a.label)).toEqual(['Panel']); // panel wins; the global `act` is shadowed
  });

  it('keeps menu-lowered actions out of every panel/view/row surface (menu-only)', () => {
    const withMenu = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        panels: [{ id: 'panel.x', title: 'X', view: { type: 'custom' } }],
        menus: [{ id: 'm', title: 'M', items: [{ type: 'builtin', action: 'notifications' }] }],
      })
    );
    // The lowered action resolves via get() (menu bar) but never appears in a panel surface.
    expect(withMenu.actions.get('legacy-menu:m:0')).toBeDefined();
    expect(declaredIds(withMenu.actions.resolve({ kind: 'panel', panelId: 'panel.x' }))).toEqual(
      []
    );
  });
});

describe('interpret — table v2 config (grid v2 / M6.21)', () => {
  const model = parseAppModel(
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
        hidden: false, // 1.0 document: `hidden` is 1.20, so it is never read here
      },
      {
        ref: 'qty',
        title: undefined,
        // Declared `"compactInt"` and dropped: a 1.0 document, and `format` is 1.13 (above).
        format: undefined,
        width: 90,
        align: 'right',
        flashOnChange: true,
        pinned: undefined,
        searchable: false,
        hidden: false,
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
        hidden: false,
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
    const model2 = parseAppModel(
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
  const model = parseAppModel(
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
        {
          id: 'panel.legend-top',
          title: 'LegendTop',
          view: { type: 'chart', table: 't', config: { chartType: 'line', legendPosition: 'top' } },
        },
        {
          id: 'panel.legend-bad',
          title: 'LegendBad',
          view: {
            type: 'chart',
            table: 't',
            config: { chartType: 'line', legendPosition: 'left' },
          },
        },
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
      legendPosition: 'bottom',
      // Materialized like legendPosition, and defaulted for every type (#132).
      titlePosition: 'bottom',
      historyDepth: 1000,
      maxPoints: undefined,
      updateCadenceMs: undefined,
    });
  });

  it("parses legendPosition 'top'; anything else normalizes to the bottom default (#117)", () => {
    expect(firstView(model, 'panel.legend-top')?.chartConfig?.legendPosition).toBe('top');
    // A non-enum value never survives the interpreter (the validator also rejects it at publish).
    expect(firstView(model, 'panel.legend-bad')?.chartConfig?.legendPosition).toBe('bottom');
    expect(firstView(model, 'panel.bare')?.chartConfig?.legendPosition).toBe('bottom');
  });

  it('omits chartConfig for non-chart views', () => {
    expect(firstView(model, 'panel.grid')?.chartConfig).toBeUndefined();
  });
});

describe('interpret — themes (M6.23)', () => {
  const model = parseAppModel(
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
    const minimal = parseAppModel(JSON.stringify({ app: { id: 'a' } }));
    expect(minimal.themes).toEqual([]);
    expect(minimal.defaultThemes).toEqual({
      light: undefined,
      dark: undefined,
      density: undefined,
    });
  });
});

describe('interpret — settings[] (M6.23 #54)', () => {
  const model = parseAppModel(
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
    // Ignore the framework-emitted chrome.*/theme.*/dialog.* settings (asserted separately); this covers
    // app settings[]. `ui.theme.mode` is an app setting (the reservations are prefixes, not substrings).
    expect(
      model.settings
        .filter(
          (d) =>
            !d.id.startsWith('chrome.') && !d.id.startsWith('theme.') && !d.id.startsWith('dialog.')
        )
        .map((d) => d.id)
    ).toEqual(['grid.flashDurationMs', 'ui.theme.mode', 'secret']);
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
    const withMixedScopes = parseAppModel(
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
    // No app settings[] → only the framework-emitted chrome.*/theme.*/dialog.* settings remain.
    expect(
      parseAppModel(JSON.stringify({ app: { id: 'a' } })).settings.filter(
        (d) =>
          !d.id.startsWith('chrome.') && !d.id.startsWith('theme.') && !d.id.startsWith('dialog.')
      )
    ).toEqual([]);
  });

  it('emits dialog.<id>.presentation settings from the fixed table, host-gated (ADR-0022)', () => {
    const model2 = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        dialogs: {
          'dialog.sc-panel-catalog': { presentations: ['drawer-right'], default: 'drawer-right' },
          'dialog.sc-unknown': { presentations: ['floating'] },
        },
      })
    );
    const ids = model2.settings.filter((d) => d.id.startsWith('dialog.')).map((d) => d.id);
    expect(ids).toEqual([
      'dialog.sc-panel-catalog.presentation',
      'dialog.sc-settings.presentation',
      'dialog.sc-themes.presentation',
      'dialog.sc-command-params.presentation',
    ]);
    // ADR-0029 §9's dialog, and the PER-DIALOG host gate: its ceiling carries `window` but this
    // client hosts no detached command window, so the enum does not offer one. `dialog.sc-settings`
    // below still does — a blanket gate would have taken it away from every dialog at once.
    const params = model2.settings.find((d) => d.id === 'dialog.sc-command-params.presentation');
    expect(params?.values).toEqual(['floating', 'drawer-right', 'drawer-left']);
    expect(params?.default).toBe('floating');
    // Host-gating (slice 2: floating + both drawers hosted; `window` still gated to slice 4):
    // the narrowing to drawer-right holds, and the unknown id is inert.
    const catalog = model2.settings.find((d) => d.id === 'dialog.sc-panel-catalog.presentation');
    expect(catalog?.values).toEqual(['drawer-right']);
    expect(catalog?.default).toBe('drawer-right');
    expect(catalog?.ui?.group).toBe('Dialogs');
    expect(catalog?.scopes).toEqual(['global', 'app']);
    // The HOSTED_DIALOGS gate: every known dialog is hosted from slice 3, so no declaration
    // emits hidden any more (the gate mechanism remains for future unhosted dialogs).
    expect(catalog?.ui?.hidden).toBeUndefined();
    const settingsDecl = model2.settings.find((d) => d.id === 'dialog.sc-settings.presentation');
    expect(settingsDecl?.ui?.hidden).toBeUndefined();
  });

  it('pins the KNOWN_DIALOGS ceilings + framework defaults literally (drift pin, ADR-0022)', () => {
    // Until host-gating widens (slices 2/4) the fixture corpus can only observe [floating] enums,
    // so THIS is the client-side drift pin for the table the server mirrors (MetadataValidator).
    expect(KNOWN_DIALOGS).toEqual({
      'dialog.sc-panel-catalog': {
        title: 'Panel catalog',
        ceiling: ['floating', 'drawer-right', 'drawer-left'],
        default: 'drawer-right',
      },
      'dialog.sc-settings': {
        title: 'Settings',
        ceiling: ['floating', 'drawer-right', 'drawer-left', 'window'],
        default: 'floating',
      },
      'dialog.sc-themes': {
        title: 'Themes',
        ceiling: ['floating', 'drawer-right', 'drawer-left', 'window'],
        default: 'floating',
      },
      'dialog.sc-command-params': {
        title: 'Command parameters',
        ceiling: ['floating', 'drawer-right', 'drawer-left', 'window'],
        default: 'floating',
        // The CEILING keeps `window` — a document may legally narrow to it and a stored choice must
        // survive — while `hosted` is what stops it being OFFERED until that host exists (ADR-0029
        // §9 defers the detached command window). Two different questions, two different fields.
        hosted: ['floating', 'drawer-right', 'drawer-left'],
      },
    });
  });

  it("gives every action its SCOPE-QUALIFIED wire id and its declaring view's table", () => {
    // Without these a `defaultsFromServer` request cannot be made at all: the server routes on the
    // scoped id, and proves a selection's table against the declaring view's — so an action carrying
    // neither would be refused on every open. `id` stays the bare declared name.
    const m = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        tables: [
          {
            id: 'prices',
            source: 's',
            key: ['symbol'],
            columns: [{ id: 'symbol', type: 'string' }],
          },
        ],
        commands: [
          {
            id: 'cmd.order',
            title: 'O',
            source: 's',
            timeoutMs: 1000,
            unknownOutcomeGuidance: 'g',
            params: [{ id: 'symbol', type: 'string' }],
          },
        ],
        panels: [
          {
            id: 'panel.prices',
            actions: [{ name: 'panel-act', label: 'P', target: { openPanel: 'panel.prices' } }],
            view: {
              id: 'view0',
              type: 'table',
              table: 'prices',
              actions: [{ name: 'view-act', label: 'V', target: { command: 'cmd.order' } }],
              config: {
                rowActions: [{ name: 'row-act', label: 'R', target: { command: 'cmd.order' } }],
              },
            },
          },
        ],
      })
    );
    const rowAct = m.actions.atScope({ kind: 'row', panelId: 'panel.prices', viewId: 'view0' })[0];
    expect(rowAct?.id).toBe('row-act');
    expect(rowAct?.scopedId).toBe('row:panel.prices/view0#row-act');
    expect(rowAct?.subjectTable).toBe('prices');
    const viewAct = m.actions.atScope({
      kind: 'view',
      panelId: 'panel.prices',
      viewId: 'view0',
    })[0];
    expect(viewAct?.scopedId).toBe('view:panel.prices/view0#view-act');
    expect(viewAct?.subjectTable).toBe('prices');
    // A PANEL action is declared against no view, so it carries no subject table — and the server's
    // rule agrees: only a view/row action's table is proven against the declaring view's.
    const panelAct = m.actions.atScope({ kind: 'panel', panelId: 'panel.prices' })[0];
    expect(panelAct?.scopedId).toBe('panel:panel.prices#panel-act');
    expect(panelAct?.subjectTable).toBeUndefined();
  });

  it('gives an action under an ID-LESS view no wire id, because the server would not know it', () => {
    // `view0` is THIS client's numbering. The server's action index deliberately does not reconstruct
    // a defaulted view id — a second implementation of the numbering would agree until a nested split
    // made it disagree — so an action under an id-less view is not addressable there. Inventing a wire
    // id here would send one that resolves to nothing and come back UNKNOWN_ACTION, which is the
    // publish-clean-then-fail-at-runtime shape this framework keeps paying for.
    const m = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        panels: [
          {
            id: 'panel.p',
            view: {
              type: 'table',
              table: 't',
              actions: [{ name: 'view-act', label: 'V', target: { builtin: 'settings' } }],
              config: {
                rowActions: [{ name: 'row-act', label: 'R', target: { builtin: 'settings' } }],
              },
            },
          },
        ],
      })
    );
    // The action is still REGISTERED and clickable — only its WIRE id is withheld, so the surfaces
    // and the guards are untouched and only the features that must name it are unavailable.
    const view = m.actions.atScope({ kind: 'view', panelId: 'panel.p', viewId: 'view0' })[0];
    expect(view?.id).toBe('view-act');
    expect(view?.scopedId).toBeUndefined();
    expect(view?.subjectTable).toBe('t');
    const row = m.actions.atScope({ kind: 'row', panelId: 'panel.p', viewId: 'view0' })[0];
    expect(row?.scopedId).toBeUndefined();
  });

  it('leaves an unspellable action without a wire id rather than guessing one', () => {
    // The transitional half of the identifier rule (ADR-0029 §7): until action names are identifiers
    // by schema, one carrying a delimiter would produce an id that parses back as something else.
    // The server index omits it for the same reason, so the two agree about what is addressable.
    const m = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        panels: [
          {
            id: 'panel.p',
            actions: [{ name: 'has#hash', label: 'X', target: { builtin: 'settings' } }],
          },
        ],
      })
    );
    expect(m.actions.atScope({ kind: 'panel', panelId: 'panel.p' })[0]?.scopedId).toBeUndefined();
  });

  it('carries defaultsFromServer off the COMMAND, and only when literally true', () => {
    const m = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        commands: [
          {
            id: 'c.yes',
            title: 'Y',
            source: 's',
            timeoutMs: 1,
            unknownOutcomeGuidance: 'g',
            defaultsFromServer: true,
          },
          { id: 'c.no', title: 'N', source: 's', timeoutMs: 1, unknownOutcomeGuidance: 'g' },
          {
            id: 'c.str',
            title: 'S',
            source: 's',
            timeoutMs: 1,
            unknownOutcomeGuidance: 'g',
            defaultsFromServer: 'true',
          },
        ],
      })
    );
    expect(m.commands.get('c.yes')?.defaultsFromServer).toBe(true);
    expect(m.commands.get('c.no')?.defaultsFromServer).toBeUndefined();
    // A string "true" is not an opt-in. Coercing it would make a typo cost a round trip per open.
    expect(m.commands.get('c.str')?.defaultsFromServer).toBeUndefined();
  });

  it('drops app settings[] squatting the reserved dialog.* namespace', () => {
    const model2 = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        settings: [
          { id: 'dialog.evil', title: 'E', type: 'boolean', default: false, scopes: ['global'] },
        ],
      })
    );
    expect(model2.settings.find((d) => d.id === 'dialog.evil')).toBeUndefined();
  });

  it('parses panels[].icon and description for the catalog dialog (ADR-0022)', () => {
    const model2 = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        panels: [
          {
            id: 'panel.a',
            title: 'A',
            icon: 'table',
            description: 'The A panel',
            view: { type: 'custom' },
          },
          { id: 'panel.b', title: 'B', view: { type: 'custom' } },
        ],
      })
    );
    expect(panelCatalog(model2)[0]).toMatchObject({
      icon: 'table',
      description: 'The A panel',
    });
    expect(panelCatalog(model2)[1]?.icon).toBeUndefined();
    expect(panelCatalog(model2)[1]?.description).toBeUndefined();
  });

  it('emits VISIBLE, global-scoped string theme.color/theme.density settings from defaultThemes (#89, ADR-0023)', () => {
    const model = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        defaultThemes: { light: 'theme.brand', density: 'density.compact' },
      })
    );
    const color = model.settings.find((d) => d.id === 'theme.color');
    const density = model.settings.find((d) => d.id === 'theme.density');
    // STRING (not enum — theme ids are dynamic; an enum would discard a persisted id absent from `values`
    // at load), GLOBAL only, defaulting to the app's designated ids. Visible from ADR-0023: they row in
    // the Appearance group through the shell-registered engine-driven widgets.
    expect(color).toMatchObject({
      type: 'string',
      scopes: ['global'],
      default: 'theme.brand',
      ui: { group: 'Appearance', widget: 'theme-color' },
    });
    expect(color?.ui?.hidden).toBeUndefined();
    expect(density).toMatchObject({
      type: 'string',
      scopes: ['global'],
      default: 'density.compact',
      ui: { group: 'Appearance', widget: 'theme-density' },
    });
  });

  it('reserves the theme.* id namespace from app settings[] (#89)', () => {
    const model = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        settings: [
          { id: 'theme.color', title: 'hijack', type: 'string', default: 'x', scopes: ['app'] },
        ],
      })
    );
    // The app-declared theme.color is dropped; the framework's global-scoped one stands.
    expect(model.settings.filter((d) => d.id === 'theme.color')).toHaveLength(1);
    expect(model.settings.find((d) => d.id === 'theme.color')?.scopes).toEqual(['global']);
  });
});

describe('interpret — chrome label-style (M6.24 #65)', () => {
  it('emits a chrome.topbar.labelStyle enum setting defaulting from the chrome block', () => {
    const model = parseAppModel(
      JSON.stringify({ app: { id: 'a' }, chrome: { topbar: { labelStyle: 'icon' } } })
    );
    const decl = model.settings.find((d) => d.id === 'chrome.topbar.labelStyle');
    expect(decl).toMatchObject({ type: 'enum', default: 'icon', scopes: ['global', 'app'] });
    expect(decl?.values).toEqual(['icon', 'text', 'both']);
  });

  it('emits a label-style setting for EVERY framework container (exhaustive — pins client/server parity)', () => {
    const model = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        chrome: {
          topbar: { labelStyle: 'icon' },
          menubar: { labelStyle: 'text' },
          'panel-header': { labelStyle: 'text' },
          'view-toolbar': { labelStyle: 'both' },
          row: { labelStyle: 'icon' },
        },
      })
    );
    // Exhaustive: the label-style container set must match MetadataValidator.CHROME_CONTAINERS
    // (Java) — a container added on one side only would otherwise pass silently here. The other
    // chrome.* emissions (the Themes action + the topbar pin list, ADR-0023) are excluded by the
    // .labelStyle filter.
    expect(model.settings.filter((d) => d.id.endsWith('.labelStyle')).map((d) => d.id)).toEqual([
      'chrome.topbar.labelStyle',
      'chrome.menubar.labelStyle',
      'chrome.panel-header.labelStyle',
      'chrome.view-toolbar.labelStyle',
      'chrome.row.labelStyle',
    ]);
    expect(model.settings.find((d) => d.id === 'chrome.menubar.labelStyle')).toMatchObject({
      type: 'enum',
      default: 'text',
      scopes: ['global', 'app'],
    });
    expect(model.settings.find((d) => d.id === 'chrome.panel-header.labelStyle')?.default).toBe(
      'text'
    );
    expect(model.settings.find((d) => d.id === 'chrome.view-toolbar.labelStyle')?.default).toBe(
      'both'
    );
    expect(model.settings.find((d) => d.id === 'chrome.row.labelStyle')?.default).toBe('icon');
  });

  it('falls back to the framework default (both) when chrome omits it or is invalid', () => {
    expect(
      parseAppModel(JSON.stringify({ app: { id: 'a' } })).settings.find(
        (d) => d.id === 'chrome.topbar.labelStyle'
      )?.default
    ).toBe('both');
    expect(
      parseAppModel(
        JSON.stringify({ app: { id: 'a' }, chrome: { topbar: { labelStyle: 'huge' } } })
      ).settings.find((d) => d.id === 'chrome.topbar.labelStyle')?.default
    ).toBe('both');
  });

  it('reserves chrome.* setting ids — an app settings[] entry using one is dropped', () => {
    const model = parseAppModel(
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

describe('interpret — chart time-axis units (#111)', () => {
  const doc = (tsType: string, axisType: string) =>
    JSON.stringify({
      app: { id: 'a' },
      tables: [
        {
          id: 't1',
          type: 'source',
          key: ['k'],
          columns: [
            { id: 'k', type: 'string' },
            { id: 'ts', type: tsType },
            { id: 'px', type: 'decimal' },
          ],
        },
      ],
      panels: [
        {
          id: 'panel.c',
          title: 'C',
          view: {
            type: 'chart',
            table: 't1',
            config: {
              chartType: 'line',
              xAxis: { column: 'ts', type: axisType },
              series: [{ id: 's', column: 'px' }],
              historyDepth: 10,
            },
          },
        },
      ],
    });
  const axisOf = (json: string) => {
    const model = parseAppModel(json);
    const layout = model.panels.get('panel.c')?.layout;
    return layout?.kind === 'view' ? layout.view.chartConfig?.xAxis : undefined;
  };

  it('flags a time axis over a wire timestamp column (epoch micros → millis at the pump)', () => {
    expect(axisOf(doc('timestamp', 'time'))?.microsToMillis).toBe(true);
  });

  it('leaves an int64 time axis alone (an app may already populate millis)', () => {
    expect(axisOf(doc('int64', 'time'))?.microsToMillis).toBeUndefined();
  });

  it('never flags a category axis', () => {
    expect(axisOf(doc('timestamp', 'category'))?.microsToMillis).toBeUndefined();
  });

  it('resolves a chart NESTED in a split layout (the demo ships split panels)', () => {
    const model = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        tables: [
          {
            id: 't1',
            type: 'source',
            key: ['k'],
            columns: [
              { id: 'k', type: 'string' },
              { id: 'ts', type: 'timestamp' },
              { id: 'px', type: 'decimal' },
            ],
          },
        ],
        panels: [
          {
            id: 'panel.s',
            title: 'S',
            layout: {
              direction: 'column',
              children: [
                { size: 1, view: { type: 'table', table: 't1', config: {} } },
                {
                  size: 1,
                  view: {
                    type: 'chart',
                    table: 't1',
                    config: {
                      chartType: 'line',
                      xAxis: { column: 'ts', type: 'time' },
                      series: [{ id: 's', column: 'px' }],
                      historyDepth: 10,
                    },
                  },
                },
              ],
            },
          },
        ],
      })
    );
    const layout = model.panels.get('panel.s')?.layout;
    expect(layout?.kind).toBe('split');
    const chartNode = layout?.kind === 'split' ? layout.children[1]?.node : undefined;
    expect(
      chartNode?.kind === 'view' ? chartNode.view.chartConfig?.xAxis.microsToMillis : undefined
    ).toBe(true);
  });

  it('leaves a table with NO declared columns unresolved (virtual tables — the runtime schema decides)', () => {
    const model = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        tables: [{ id: 'vt', type: 'virtual', key: ['k'], pipeline: [] }],
        panels: [
          {
            id: 'panel.c',
            title: 'C',
            view: {
              type: 'chart',
              table: 'vt',
              config: {
                chartType: 'line',
                xAxis: { column: 'ts', type: 'time' },
                series: [{ id: 's', column: 'px' }],
                historyDepth: 10,
              },
            },
          },
        ],
      })
    );
    const layout = model.panels.get('panel.c')?.layout;
    const axis = layout?.kind === 'view' ? layout.view.chartConfig?.xAxis : undefined;
    // Unresolved here — chart-view's SUBSCRIBED-schema fallback resolves it at runtime (#111).
    expect(axis?.microsToMillis).toBeUndefined();
  });
});

// ---- chart history backfill resolution (#136) ----

/**
 * A demo-system-shaped document: a history source table, a `last`-aggregate view over it, and a
 * seriesKey chart bound to that view. `overrides` mutate the aggregate stage or the chart config so
 * each test can break exactly one of the conditions that make the backfill provably the same series.
 */
function historyDoc(overrides?: {
  aggregate?: Record<string, unknown>;
  chart?: Record<string, unknown>;
  pipeline?: unknown[];
}): string {
  return JSON.stringify({
    metadataVersion: '1.6',
    app: { id: 'a', version: '1' },
    dataSources: [{ id: 's1', plugin: 'p', adapterGroup: 'g' }],
    tables: [
      {
        id: 'cpu-history',
        type: 'source',
        source: 's1',
        key: ['sampleId'],
        columns: [
          { id: 'sampleId', type: 'string' },
          { id: 'core', type: 'string' },
          { id: 'percent', type: 'float64' },
          { id: 'sampleTime', type: 'timestamp' },
        ],
      },
      {
        id: 'cpu',
        type: 'virtual',
        key: ['core'],
        pipeline: overrides?.pipeline ?? [
          {
            op: 'aggregate',
            input: 'cpu-history',
            groupBy: ['core'],
            aggregates: [
              { id: 'percent', fn: 'last', of: 'percent', by: 'sampleTime' },
              { id: 'sampleTime', fn: 'last', of: 'sampleTime', by: 'sampleTime' },
            ],
            ...overrides?.aggregate,
          },
        ],
      },
    ],
    panels: [
      {
        id: 'p.cpu',
        title: 'CPU',
        view: {
          type: 'chart',
          table: 'cpu',
          config: {
            chartType: 'line',
            xAxis: { column: 'sampleTime', type: 'time' },
            seriesKey: 'core',
            series: [{ id: 's.percent', column: 'percent' }],
            ...overrides?.chart,
          },
        },
      },
    ],
  });
}

describe('interpreter — chart history backfill (#136)', () => {
  it('resolves the backfill from the aggregate the document already declares', () => {
    // No `historySource` field anywhere: `cpu` IS `last()` of `cpu-history`, so the input's rows are
    // its past rows by construction.
    expect(firstView(parseAppModel(historyDoc()), 'p.cpu')?.chartHistory).toEqual({
      table: 'cpu-history',
      orderColumn: 'sampleTime',
      xColumn: 'sampleTime',
      seriesKeyColumn: 'core',
      columnFor: { percent: 'percent' },
    });
  });

  it('maps through the aggregate when an output is named differently from its input', () => {
    const doc = historyDoc({
      aggregate: {
        aggregates: [
          { id: 'load', fn: 'last', of: 'percent', by: 'sampleTime' },
          { id: 'sampleTime', fn: 'last', of: 'sampleTime', by: 'sampleTime' },
        ],
      },
      chart: { series: [{ id: 's.load', column: 'load' }] },
    });
    expect(firstView(parseAppModel(doc), 'p.cpu')?.chartHistory?.columnFor).toEqual({
      load: 'percent',
    });
  });

  it('declines when any aggregate is not `last` — the output is not carried from one row', () => {
    const doc = historyDoc({
      aggregate: {
        aggregates: [
          { id: 'percent', fn: 'sum', of: 'percent' },
          { id: 'sampleTime', fn: 'last', of: 'sampleTime', by: 'sampleTime' },
        ],
      },
    });
    expect(firstView(parseAppModel(doc), 'p.cpu')?.chartHistory).toBeUndefined();
  });

  it('declines an arrival-ordered `last` — unspecified across a reseed, so not a time series', () => {
    const doc = historyDoc({
      aggregate: {
        aggregates: [{ id: 'percent', fn: 'last', of: 'percent' }],
      },
    });
    expect(firstView(parseAppModel(doc), 'p.cpu')?.chartHistory).toBeUndefined();
  });

  it('declines two different `by` columns — the output row would mix instants', () => {
    const doc = historyDoc({
      aggregate: {
        aggregates: [
          { id: 'percent', fn: 'last', of: 'percent', by: 'sampleTime' },
          { id: 'sampleTime', fn: 'last', of: 'sampleTime', by: 'percent' },
        ],
      },
    });
    expect(firstView(parseAppModel(doc), 'p.cpu')?.chartHistory).toBeUndefined();
  });

  it('declines a multi-stage pipeline — a later stage breaks the row-to-row mapping', () => {
    const doc = historyDoc({
      pipeline: [
        {
          op: 'aggregate',
          input: 'cpu-history',
          groupBy: ['core'],
          aggregates: [
            { id: 'percent', fn: 'last', of: 'percent', by: 'sampleTime' },
            { id: 'sampleTime', fn: 'last', of: 'sampleTime', by: 'sampleTime' },
          ],
        },
        { op: 'filter', expr: 'percent > 0' },
      ],
    });
    expect(firstView(parseAppModel(doc), 'p.cpu')?.chartHistory).toBeUndefined();
  });

  it('declines when the seriesKey is not the group-by column', () => {
    expect(
      firstView(parseAppModel(historyDoc({ chart: { seriesKey: 'percent' } })), 'p.cpu')
        ?.chartHistory
    ).toBeUndefined();
  });

  it('declines when a SECOND series reads a column the aggregate does not carry', () => {
    // Backfilling one series and not the other would draw a chart that lies more convincingly
    // than an empty one.
    const doc = historyDoc({
      chart: {
        series: [
          { id: 's.percent', column: 'percent' },
          { id: 's.other', column: 'notAggregated' },
        ],
      },
    });
    expect(firstView(parseAppModel(doc), 'p.cpu')?.chartHistory).toBeUndefined();
  });

  it('declines a chart with no seriesKey, and a source table', () => {
    expect(
      firstView(parseAppModel(historyDoc({ chart: { seriesKey: undefined } })), 'p.cpu')
        ?.chartHistory
    ).toBeUndefined();
    // A plain source-table chart has no aggregate to derive anything from.
    expect(firstView(parseAppModel(DEFINITION), 'panel.watchlist')?.chartHistory).toBeUndefined();
  });
});

describe('interpreter — time-axis units through a `last` aggregate (#136)', () => {
  it('resolves microsToMillis statically from the SOURCE column a `last` carries', () => {
    // Without this the runtime SUBSCRIBED-schema fallback would have to do it — which amends the
    // config and re-inits the chart, after a first frame pumped 1000× off.
    const view = firstView(parseAppModel(historyDoc()), 'p.cpu');
    expect(view?.chartConfig?.xAxis.microsToMillis).toBe(true);
  });

  it('leaves it unresolved when the aggregate does not carry the x column', () => {
    const doc = historyDoc({
      aggregate: { aggregates: [{ id: 'percent', fn: 'last', of: 'percent', by: 'sampleTime' }] },
    });
    expect(
      firstView(parseAppModel(doc), 'p.cpu')?.chartConfig?.xAxis.microsToMillis
    ).toBeUndefined();
  });
});

describe('interpret — soundRef defaults are asset-checked (ADR-0026, #141)', () => {
  const withDefault = (dflt: string): unknown =>
    parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        settings: [
          { id: 'app.ping', title: 'Ping', type: 'soundRef', default: dflt, scopes: ['global'] },
        ],
      })
    ).settings.find((d) => d.id === 'app.ping')?.default;

  // This default is the ONE metadata asset that does not reach its sink through a guarded seam:
  // SettingsService returns it as the effective value and the settings widget plays it with
  // new Audio(), and @soliscode/settings cannot import the rule. So it is checked here instead.
  it.each([
    ['cross-origin', 'https://evil.example/a.mp3'],
    ['protocol-relative', '//evil.example/a.mp3'],
    ['javascript scheme', 'javascript:alert(1)'],
    ['data url', 'data:audio/mp3,AAAA'],
    ['tab-smuggled protocol-relative', '/\t/evil.example/a.mp3'],
  ])('drops an unsafe default: %s', (_why: string, dflt: string) => {
    expect(withDefault(dflt)).toBeUndefined();
  });

  it('keeps a safe relative default', () => {
    expect(withDefault('sounds/ping.mp3')).toBe('sounds/ping.mp3');
    expect(withDefault('/sounds/ping.mp3')).toBe('/sounds/ping.mp3');
  });

  it('leaves the setting itself renderable — only the default is dropped', () => {
    // Dropping the whole declaration would remove a control the user can still legitimately set.
    const model = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        settings: [
          {
            id: 'app.ping',
            title: 'Ping',
            type: 'soundRef',
            default: 'https://evil.example/a.mp3',
            scopes: ['global'],
          },
        ],
      })
    );
    const decl = model.settings.find((d) => d.id === 'app.ping');
    expect(decl).toBeDefined();
    expect(decl?.type).toBe('soundRef');
    expect(decl?.default).toBeUndefined();
  });

  it('does not touch defaults of other setting types', () => {
    // The check is scoped to soundRef; a string setting may hold anything.
    const model = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        settings: [
          {
            id: 'app.url',
            title: 'URL',
            type: 'string',
            default: 'https://example.com/docs',
            scopes: ['global'],
          },
        ],
      })
    );
    expect(model.settings.find((d) => d.id === 'app.url')?.default).toBe(
      'https://example.com/docs'
    );
  });
});

describe('interpret — framework-emitted sound overrides (ADR-0027, #145)', () => {
  const withSounds = (sounds: unknown[]): ReturnType<typeof parseAppModel> =>
    parseAppModel(JSON.stringify({ app: { id: 'a' }, sounds }));

  it('emits one sound.<eventClass> setting per customizable declaration', () => {
    const model = withSounds([
      { event: 'notification.fill', default: 'sounds/fill.mp3' },
      { event: 'client.update', default: 'sounds/update.mp3', userCustomizable: true },
    ]);
    const ids = model.settings.filter((d) => d.id.startsWith('sound.')).map((d) => d.id);
    expect(ids).toEqual(['sound.notification.fill', 'sound.client.update']);
  });

  it('emits NOTHING for a locked declaration', () => {
    // SoundMap ignores an override for a non-customizable class, so a control would be a switch
    // wired to nothing — worse than no switch.
    const model = withSounds([
      { event: 'notification.fill', default: 'sounds/fill.mp3', userCustomizable: false },
    ]);
    expect(model.settings.filter((d) => d.id.startsWith('sound.'))).toEqual([]);
  });

  it("defaults to the 'default' SENTINEL, not the declaration's asset", () => {
    // Defaulting to the asset would make "no override" indistinguishable from "an override that
    // happens to equal the declaration", so a fresh setting would render as Custom rather than
    // Default. SoundMap already reads 'default' as "fall back to the declaration".
    const model = withSounds([{ event: 'notification.fill', default: 'sounds/fill.mp3' }]);
    const decl = model.settings.find((d) => d.id === 'sound.notification.fill');
    expect(decl?.default).toBe('default');
    expect(decl?.type).toBe('soundRef');
    expect(decl?.scopes).toEqual(['global', 'app']);
    expect(decl?.ui?.widget).toBe('sound-override'); // the tri-state control, not the raw input
    // ...and the asset itself still reaches the sound map, which is what actually plays.
    expect(model.sounds[0]?.asset).toBe('sounds/fill.mp3');
  });

  it('drops an event class that could not be a setting id', () => {
    // It becomes `sound.<event>`, so a class with a space would emit an unusable control.
    const model = withSounds([
      { event: 'not a valid id', default: 'sounds/x.mp3' },
      { event: 'notification.ok', default: 'sounds/ok.mp3' },
    ]);
    expect(model.sounds.map((s) => s.eventClass)).toEqual(['notification.ok']);
    expect(model.settings.filter((d) => d.id.startsWith('sound.')).map((d) => d.id)).toEqual([
      'sound.notification.ok',
    ]);
  });

  it('drops a duplicate event class rather than letting last-wins decide', () => {
    // SoundMap is last-declaration-wins, so keeping both would let a locked declaration and a
    // customizable one disagree about whether the emitted control does anything.
    const model = withSounds([
      { event: 'notification.fill', default: 'sounds/a.mp3' },
      { event: 'notification.fill', default: 'sounds/b.mp3', userCustomizable: false },
    ]);
    expect(model.sounds).toHaveLength(1);
    expect(model.sounds[0]?.asset).toBe('sounds/a.mp3');
    expect(model.settings.filter((d) => d.id.startsWith('sound.'))).toHaveLength(1);
  });

  it('an app settings[] entry may not squat the sound. namespace', () => {
    const model = parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        sounds: [{ event: 'notification.fill', default: 'sounds/fill.mp3' }],
        settings: [
          { id: 'sound.notification.fill', title: 'Squat', type: 'string', scopes: ['global'] },
        ],
      })
    );
    const emitted = model.settings.filter((d) => d.id === 'sound.notification.fill');
    expect(emitted).toHaveLength(1);
    expect(emitted[0]?.type).toBe('soundRef'); // the framework's, not the app's
  });

  it('drops a declaration whose asset is unsafe, so it cannot become a setting default', () => {
    // The declaration now has a SECOND consumer — the emitted setting's `default` — and a default is
    // not a stored value, so nothing downstream would check it (#141 guards the map and stored
    // values only).
    const model = withSounds([
      { event: 'notification.bad', default: 'https://evil.example/a.mp3' },
      { event: 'notification.ok', default: 'sounds/ok.mp3' },
    ]);
    expect(model.sounds.map((s) => s.eventClass)).toEqual(['notification.ok']);
    // No declaration, so no emitted setting — the unsafe ref reaches neither the map nor settings.
    expect(model.settings.filter((d) => d.id.startsWith('sound.')).map((d) => d.id)).toEqual([
      'sound.notification.ok',
    ]);
  });

  it('emits nothing when the app declares no sounds', () => {
    expect(
      parseAppModel(JSON.stringify({ app: { id: 'a' } })).settings.filter((d) =>
        d.id.startsWith('sound.')
      )
    ).toEqual([]);
  });
});

describe('interpret — control types (ADR-0029 §1/§2/§4, #148 slice 1a)', () => {
  /** Interpret one action at a chosen scope and return it, or undefined when it was dropped. */
  function actionAt(
    scope: 'global' | 'panel' | 'view' | 'row',
    action: unknown,
    commands?: unknown[]
  ) {
    const doc: Record<string, unknown> = {
      app: { id: 'a' },
      // Declared so a BOUND toggle (`state.table`, slice 1b-2) has something to resolve against.
      // Without these every such toggle drops for a missing table — which is how the slice-1b-2
      // deferral test kept passing after the deferral was lifted, for a reason it never named.
      tables: [
        {
          id: 't',
          type: 'source',
          source: 's',
          key: ['c'],
          columns: [{ id: 'c', type: 'string' }],
        },
        {
          id: 'orders',
          type: 'source',
          source: 's',
          key: ['id'],
          columns: [
            { id: 'id', type: 'string' },
            { id: 'active', type: 'bool' },
            { id: 'status', type: 'string' },
          ],
        },
        {
          id: 'twoKeys',
          type: 'source',
          source: 's',
          key: ['a', 'b'],
          columns: [
            { id: 'a', type: 'string' },
            { id: 'b', type: 'string' },
            { id: 'active', type: 'bool' },
          ],
        },
      ],
      dataSources: [{ id: 's', plugin: 'p' }],
    };
    if (commands) {
      doc['commands'] = commands;
    }
    const rowActions = scope === 'row' ? [action] : [];
    const viewActions = scope === 'view' ? [action] : [];
    if (scope === 'global') {
      doc['actions'] = [action];
    }
    doc['panels'] = [
      {
        id: 'panel.x',
        title: 'X',
        ...(scope === 'panel' ? { actions: [action] } : {}),
        view: {
          id: 'grid',
          type: 'table',
          table: 't',
          actions: viewActions,
          config: { columns: [{ ref: 'c' }], rowActions },
        },
      },
    ];
    const model = parseAppModel(JSON.stringify(doc));
    const key =
      scope === 'global'
        ? { kind: 'global' as const }
        : scope === 'panel'
          ? { kind: 'panel' as const, panelId: 'panel.x' }
          : { kind: scope, panelId: 'panel.x', viewId: 'grid' };
    // The DECLARED action, not merely the first at that scope: the framework registers its own at
    // global scope (#119), so an `actionAt('global', …)` whose action is correctly DROPPED would
    // otherwise return `chrome.move-to-window` and read as "kept".
    return model.actions.atScope(key).filter((a) => !FRAMEWORK_ACTION_IDS.includes(a.id))[0];
  }

  describe('panel-event wiring on the view model (ADR-0032)', () => {
    const doc = (over: Record<string, unknown> = {}) =>
      JSON.stringify({
        app: { id: 'a' },
        dataSources: [{ id: 's1', plugin: 'p', adapterGroup: 'g' }],
        tables: [
          {
            id: 't',
            type: 'source',
            source: 's1',
            key: ['acct', 'sym'],
            columns: [
              { id: 'acct', type: 'string' },
              { id: 'sym', type: 'string' },
            ],
          },
        ],
        ...over,
      });

    it('resolves the bound table KEY COLUMNS onto a table view', () => {
      // The emitter cannot reach a `TableModel` — `mountPanel` and `mountViewContent` receive a
      // PanelModel and a ViewModel, never the app model — so this resolution is the only route by
      // which a panel event can name the key columns it reports. Without it `row.fields` ships
      // permanently empty, which no other test would notice.
      const model = parseAppModel(
        doc({
          panels: [
            { id: 'p', title: 'P', view: { id: 'v', type: 'table', table: 't', config: {} } },
          ],
        })
      );
      const view = model.panels.get('p')?.layout;
      expect(view?.kind === 'view' ? view.view.keyColumns : undefined).toEqual(['acct', 'sym']);
    });

    it('leaves it absent for a view whose table is unknown, rather than inventing one', () => {
      const model = parseAppModel(
        doc({
          panels: [
            { id: 'p', title: 'P', view: { id: 'v', type: 'table', table: 'nope', config: {} } },
          ],
        })
      );
      const view = model.panels.get('p')?.layout;
      expect(view?.kind === 'view' ? view.view.keyColumns : 'unset').toBeUndefined();
    });

    it('does not carry it on a CHART view, which emits no panel events', () => {
      // Gated on the view type like `tableConfig`/`chartConfig`: a chart carrying its table's key
      // would be noise in `viewContentJson`, which model-diff compares on every metadata update.
      const model = parseAppModel(
        doc({
          panels: [
            { id: 'p', title: 'P', view: { id: 'v', type: 'chart', table: 't', config: {} } },
          ],
        })
      );
      const view = model.panels.get('p')?.layout;
      expect(view?.kind === 'view' ? view.view.keyColumns : 'unset').toBeUndefined();
    });

    it('viewEmitsPanelEvents is true for a bound TABLE view and false for the rest', () => {
      // One home for "which views emit", because slice 3's capability intersection asks the same
      // question. Answering "every panel" there would make a chart-only panel an offered-but-silent
      // source — the defect the intersection exists to remove.
      const table = { id: 'v', type: 'table', table: 't', columns: [], defaultSort: [] };
      expect(viewEmitsPanelEvents(table)).toBe(true);
      expect(viewEmitsPanelEvents({ ...table, type: 'chart' })).toBe(false);
      expect(viewEmitsPanelEvents({ ...table, table: undefined })).toBe(false);
    });
  });

  describe("the framework's own actions (#119)", () => {
    const model = (over: Record<string, unknown> = {}) =>
      parseAppModel(JSON.stringify({ app: { id: 'a' }, panels: [], ...over }));

    it('emits Move to window at GLOBAL scope, so one declaration serves every panel header', () => {
      const action = model().actions.atScope({ kind: 'global' })[0];
      expect(action?.id).toBe('chrome.move-to-window');
      expect(action?.control).toBe('dropdown');
      // Its pin id: one app-scope entry covers every header, which is the whole reason for global
      // scope. `global:#name` is the wire grammar — a colon AND a hash.
      expect(action?.scopedId).toBe('global:#chrome.move-to-window');
      expect(action?.toolbars?.['panel-header']).toBe('available');
    });

    it('declares a menuLocation, without which 1.9 keeps it out of the overflow entirely', () => {
      // `buildMenu` omits a member with no menu path, and from 1.9 the panel header's overflow IS
      // that menu — so this field is what makes the control reachable rather than merely pinnable.
      const action = model().actions.atScope({ kind: 'global' })[0];
      expect(action?.menuLocation).toBeDefined();
      expect(
        describeMenu(buildMenu(model().actions.resolveWithScope({ kind: 'panel', panelId: 'p' })))
      ).toContain('chrome.move-to-window');
    });

    it('emits the by-name link list as an OVERFLOW dropdown beside the pick button (#173)', () => {
      // The control swap: `chrome.link-panel` is the pinned BUTTON that starts pick mode, and this
      // is its sibling — the same edge chosen from a list, `available` so it lands in the panel
      // header's overflow menu. Both halves are asserted, because getting either wrong reproduces
      // the shape #173 exists to fix: a list where the gesture should be, or a pick with no
      // keyboard route.
      const all = model().actions.atScope({ kind: 'global' });
      const pick = all.find((a) => a.id === 'chrome.link-panel');
      const list = all.find((a) => a.id === 'chrome.link-panel-from-list');

      expect(pick?.control).toBe('button');
      expect(pick?.toolbars?.['panel-header']).toBe('pinned');

      expect(list?.control).toBe('dropdown');
      expect(list?.toolbars?.['panel-header']).toBe('available');
      expect(list?.scopedId).toBe('global:#chrome.link-panel-from-list');
      // Distinct LABELS, because the overflow menu renders `action.label` and not the leaf
      // `menuLocation` segment — near-identical labels would read as two duplicate rows.
      expect(list?.label).not.toBe(pick?.label);
    });

    it('keeps the by-name list REACHABLE when unpinned, which is the keyboard route', () => {
      // ADR-0031 rejected a click-to-pick-only control because it is unreachable by keyboard. The
      // pick is now primary, so that argument rests entirely on this list being in the menu —
      // `buildMenu` omits a member with no `menuLocation`, which would leave it pinnable but
      // unreachable, i.e. the very regression the swap was supposed to avoid.
      const list = model()
        .actions.atScope({ kind: 'global' })
        .find((a) => a.id === 'chrome.link-panel-from-list');
      expect(list?.menuLocation).toBeDefined();
      expect(
        describeMenu(buildMenu(model().actions.resolveWithScope({ kind: 'panel', panelId: 'p' })))
      ).toContain('chrome.link-panel-from-list');
    });

    it('is HIDDEN where there is no panel to move', () => {
      // A global action is visible to every global surface, the menu bar among them, where "move this
      // panel" has no subject. The guard fails closed by construction: reading `panel.id` with no
      // `panel` in context is a runtime type error, which a guard resolves to false.
      const action = model().actions.atScope({ kind: 'global' })[0];
      expect(action).toBeDefined();
      expect(action?.visibleWhen?.bool({ app: { id: 'a' } })).toBe(false);
      expect(action?.visibleWhen?.bool({ app: { id: 'a' }, panel: { id: 'panel.x' } })).toBe(true);
    });

    it('takes the 1.9 pin model, without which it renders on no surface at all', () => {
      // `pinModel` is the load-bearing line: `toolbarSlot` hides any action that declares a
      // `menuLocation` and does not carry it, so dropping the gate would remove the control from
      // every panel header while every other assertion here still passed — the action would be
      // registered, guarded, menu-placed, and invisible.
      const at19 = parseAppModel(
        JSON.stringify({ metadataVersion: '1.9', app: { id: 'a' }, panels: [] })
      ).actions.atScope({ kind: 'global' })[0];
      if (at19 === undefined) {
        throw new Error('expected the framework action at 1.9');
      }
      expect(at19.pinModel).toBe(true);
      expect(toolbarSlot({ action: at19, scope: 'global' }, 'panel')).toBe('overflow');

      // Below 1.9 there is no pin model and no menu-bearing overflow: the action is registered and
      // surfaces nowhere, which is the documented shape of that version rather than a bug.
      const below = model().actions.atScope({ kind: 'global' })[0];
      if (below === undefined) {
        throw new Error('expected the framework action below 1.9');
      }
      expect(below.pinModel).toBeUndefined();
      expect(toolbarSlot({ action: below, scope: 'global' }, 'panel')).toBe('hidden');
    });

    it('cannot be shadowed by an app action of the same name', () => {
      // Nearest-scope-wins: a PANEL-scoped action with this bare name would replace the framework's
      // on that panel — keeping its place in the header and running the document's target instead.
      // The server rejects the prefix at publish; this is the mirroring drop.
      const shadowed = parseAppModel(
        JSON.stringify({
          app: { id: 'a' },
          panels: [
            {
              id: 'panel.x',
              title: 'X',
              actions: [
                {
                  name: 'chrome.move-to-window',
                  label: 'Nope',
                  target: { builtin: 'settings' },
                  menuLocation: 'Nope',
                },
              ],
              view: { type: 'table', table: 't' },
            },
          ],
        })
      );
      expect(shadowed.actions.atScope({ kind: 'panel', panelId: 'panel.x' })).toEqual([]);
    });
  });

  const settingToggle = (over: Record<string, unknown> = {}) => ({
    name: 't',
    label: 'Quick search',
    control: 'toggle',
    icons: { on: 'eye', off: 'eye-off' },
    state: { setting: 'grid.quickSearch' },
    ...over,
  });

  it('defaults to a button and carries no `control` field', () => {
    const action = actionAt('global', { name: 'b', target: { builtin: 'settings' } });
    expect(action?.control).toBeUndefined(); // absent, not the string 'button' — old documents unchanged
  });

  it('keeps a declared button and toggle', () => {
    expect(
      actionAt('global', { name: 'b', control: 'button', target: { builtin: 'settings' } })?.control
    ).toBe('button');
    expect(actionAt('panel', settingToggle())?.control).toBe('toggle');
  });

  describe('dropdown — one action, one inline enum param (§3, slice 1c)', () => {
    const CMD = [
      {
        id: 'cmd.setVenue',
        title: 'Set venue',
        timeoutMs: 1000,
        unknownOutcomeGuidance: 'g',
        params: [
          { id: 'orderId', type: 'string', required: true },
          { id: 'venue', type: 'enum', required: true, values: ['LSE', 'XETR'] },
        ],
      },
    ];
    const dropdown = (target: Record<string, unknown> = {}) => ({
      name: 'venue',
      label: 'Venue',
      control: 'dropdown',
      icon: 'globe',
      target: {
        command: 'cmd.setVenue',
        param: 'venue',
        bind: { orderId: 'row.key' },
        ...target,
      },
    });

    it('keeps a well-formed dropdown, carrying its chosen param', () => {
      const kept = actionAt('row', dropdown(), CMD);
      expect(kept?.control).toBe('dropdown');
      expect(kept?.target).toMatchObject({ kind: 'command', param: 'venue' });
    });

    it('drops a dropdown that names no param — there is nothing for the user to pick', () => {
      expect(actionAt('row', dropdown({ param: undefined }), CMD)).toBeUndefined();
    });

    it('drops a dropdown whose param is not a param of the command', () => {
      expect(actionAt('row', dropdown({ param: 'nope' }), CMD)).toBeUndefined();
    });

    it('drops a dropdown whose param is not ENUM-typed', () => {
      // The declared value set is what there is to show. `optionsFromServer` (§7) replaces the set
      // shown at open time, never the type — so this rule holds whether or not that ships.
      expect(actionAt('row', { ...dropdown({ param: 'orderId' }) }, CMD)).toBeUndefined();
    });

    it('drops a dropdown whose enum param declares no values', () => {
      const noValues = [
        { ...CMD[0], params: [{ id: 'venue', type: 'enum', required: true, values: [] }] },
      ];
      expect(actionAt('row', dropdown({ bind: undefined }), noValues)).toBeUndefined();
    });

    it('drops a dropdown that also BINDS its chosen param', () => {
      // A bound param is not the user's to choose; the control would show a picker whose value is
      // overwritten on submit.
      expect(
        actionAt('row', dropdown({ bind: { orderId: 'row.key', venue: "'LSE'" } }), CMD)
      ).toBeUndefined();
    });

    it('drops a dropdown that leaves a SECOND REQUIRED param unbound', () => {
      // Picking a value has to complete the command, or the control submits something incomplete the
      // moment it is used.
      expect(actionAt('row', dropdown({ bind: undefined }), CMD)).toBeUndefined();
    });

    it('drops a dropdown that leaves a second OPTIONAL param unbound', () => {
      // §1 says EXACTLY one unbound param, not "no unbound required ones" — and the two differ only
      // here. Without this case the stricter half of the rule is unreachable: every fixture that
      // leaves a second param unbound leaves a *required* one, which the earlier rule already drops.
      // The mutation that deleted `unbound.length === 1` survived a suite that tested only that.
      const withOptional = [
        {
          ...CMD[0],
          params: [...(CMD[0]?.params ?? []), { id: 'note', type: 'string' }],
        },
      ];
      expect(actionAt('row', dropdown(), withOptional)).toBeUndefined();
      // …and binding it brings the action back, so the rule is about the COUNT, not the param.
      expect(
        actionAt('row', dropdown({ bind: { orderId: 'row.key', note: "''" } }), withOptional)
          ?.control
      ).toBe('dropdown');
    });

    it('carries `optionsFromServer` onto the model — the field slice 5 reads', () => {
      // The vectors compare action IDS only, so a dropped propagation leaves every gate green and
      // the flag never arrives. Asserted here, on the model itself.
      expect(
        actionAt('row', { ...dropdown(), optionsFromServer: true }, CMD)?.optionsFromServer
      ).toBe(true);
      expect(actionAt('row', dropdown(), CMD)?.optionsFromServer).toBeUndefined();
    });

    it('drops `optionsFromServer` on a non-dropdown — nothing there has options to replace', () => {
      expect(
        actionAt('row', {
          name: 'b',
          label: 'B',
          optionsFromServer: true,
          target: { builtin: 'settings' },
        })
      ).toBeUndefined();
    });

    it('drops a dropdown declaring `bulk` — it submits ONE command, never a fan-out', () => {
      // The invoke path returns through the dropdown submitter before the bulk handling entirely, so
      // a declared `bulk` would be metadata that says one thing and does another.
      expect(actionAt('row', dropdown({ bulk: 'per-row' }), CMD)).toBeUndefined();
    });

    it('drops `param` on anything that is not a dropdown — it is dead metadata there', () => {
      expect(
        actionAt(
          'row',
          { name: 'b', label: 'B', target: { command: 'cmd.setVenue', param: 'venue' } },
          CMD
        )
      ).toBeUndefined();
    });
  });

  it('drops a TOGGLE whose command has an unbound REQUIRED param (§1)', () => {
    // A toggle submits; everything the command needs must already be bound. Unbound, it publishes,
    // renders, and then submits a command the server has to reject — a control that works right up
    // until it is used.
    const cmd = [
      {
        id: 'cmd.setActive',
        title: 'Set',
        timeoutMs: 1000,
        unknownOutcomeGuidance: 'g',
        params: [
          { id: 'orderId', type: 'string', required: true },
          { id: 'on', type: 'bool', required: true },
        ],
      },
    ];
    const toggle = (bind: Record<string, string>) => ({
      name: 'active',
      label: 'Active',
      control: 'toggle',
      icons: { on: 'play', off: 'pause' },
      state: { when: "row.status == 'ACTIVE'" },
      target: { command: 'cmd.setActive', bind },
    });
    expect(actionAt('row', toggle({ on: 'state.next' }), cmd)).toBeUndefined();
    expect(actionAt('row', toggle({ on: 'state.next', orderId: 'row.key' }), cmd)?.control).toBe(
      'toggle'
    );
  });

  it('drops an UNKNOWN control rather than rendering it as a button', () => {
    // Fail closed, like `placement`: guessing a surface for a metadata typo is how an affordance ends
    // up somewhere nobody declared.
    expect(
      actionAt('global', { name: 'b', control: 'slider', target: { builtin: 'settings' } })
    ).toBeUndefined();
  });

  describe('icons are exclusive by control type (§4)', () => {
    it('drops a toggle that declares a single `icon`', () => {
      // It would render the SAME glyph in both states — a control that cannot show what it is.
      expect(
        actionAt('panel', { ...settingToggle(), icons: undefined, icon: 'eye' })
      ).toBeUndefined();
    });

    it('drops a toggle declaring both `icon` and `icons`', () => {
      expect(actionAt('panel', { ...settingToggle(), icon: 'eye' })).toBeUndefined();
    });

    it('drops a toggle with a half-declared pair', () => {
      expect(actionAt('panel', { ...settingToggle(), icons: { on: 'eye' } })).toBeUndefined();
      expect(actionAt('panel', { ...settingToggle(), icons: { off: 'eye-off' } })).toBeUndefined();
    });

    it('drops a BUTTON that declares `icons`', () => {
      expect(
        actionAt('global', {
          name: 'b',
          icons: { on: 'eye', off: 'eye-off' },
          target: { builtin: 'settings' },
        })
      ).toBeUndefined();
    });

    it('keeps both glyphs on a valid toggle', () => {
      expect(actionAt('panel', settingToggle())?.icons).toEqual({ on: 'eye', off: 'eye-off' });
    });
  });

  describe('toggle state sources (§2)', () => {
    it('drops a toggle with NO state source', () => {
      expect(actionAt('panel', { ...settingToggle(), state: undefined })).toBeUndefined();
    });

    it('drops a toggle declaring SEVERAL state sources', () => {
      // Zero and several are the same defect: the control cannot say what it reflects.
      expect(
        actionAt('view', {
          ...settingToggle(),
          state: { setting: 'grid.quickSearch', when: 'row.x == 1' },
        })
      ).toBeUndefined();
    });

    it('drops a settings-backed toggle that ALSO declares a target', () => {
      // Flipping the setting IS the action; a target would be a second, unreachable effect.
      expect(
        actionAt('panel', { ...settingToggle(), target: { builtin: 'settings' } })
      ).toBeUndefined();
    });

    it('drops a data-backed toggle with NO target — the click would reach nothing', () => {
      expect(
        actionAt('view', { ...settingToggle(), state: { when: 'row.x == 1' } })
      ).toBeUndefined();
    });

    const whenToggle = {
      ...settingToggle(),
      state: { when: "row.status == 'ACTIVE'" },
      target: { command: 'cmd.x', bind: { on: 'state.next' } },
    };

    it('keeps a `state.when` toggle at ROW scope, carrying its compiled source', () => {
      const kept = actionAt('row', whenToggle);
      expect(kept?.state).toMatchObject({ kind: 'when' });
      expect(kept?.control).toBe('toggle');
    });

    it('drops a data-backed toggle whose target is not a COMMAND', () => {
      // It SETS a value, and no other target kind carries one. A builtin or an intent would publish
      // cleanly and then refuse every click — a control that is not the control that was declared.
      for (const target of [
        { builtin: 'settings' },
        { intent: 'view.order' },
        { openPanel: 'panel.x' },
      ]) {
        expect(actionAt('row', { ...whenToggle, target })).toBeUndefined();
      }
    });

    it('drops `state.when` at every other scope — only the grid row can observe', () => {
      // Deferred from 1a on purpose: there, the blanket data-backed drop already decided the outcome,
      // so a scope-specific expectation would have passed whether or not the rule existed. It is
      // observable now. A view toolbar reads a selection snapshot pushed on selection change, not on
      // a data rebind, so a toggle there would show stale state and pend forever (§2 amendment).
      for (const scope of ['global', 'panel', 'view'] as const) {
        expect(actionAt(scope, whenToggle)).toBeUndefined();
      }
    });

    describe('bound toggles — `state.table` (§2, slice 1b-2)', () => {
      const CMD = [
        {
          id: 'cmd.setActive',
          title: 'Set',
          source: 's',
          timeoutMs: 1000,
          unknownOutcomeGuidance: 'g',
          params: [{ id: 'on', type: 'bool' }],
        },
      ];
      const bound = (state: Record<string, unknown> = {}, over: Record<string, unknown> = {}) => ({
        ...settingToggle(),
        state: { table: 'orders', key: 'row.key', column: 'active', ...state },
        target: { command: 'cmd.setActive', bind: { on: 'state.next' } },
        ...over,
      });

      it('keeps a bound toggle at ROW scope, carrying its COMPILED key', () => {
        const kept = actionAt('row', bound(), CMD);
        expect(kept?.state).toMatchObject({
          kind: 'table',
          table: 'orders',
          column: 'active',
          // Resolved from the table's single declared key, not guessed at runtime: the membership
          // filter IS the binding, so the column it filters on cannot be a guess.
          keyColumn: 'id',
        });
        // Compiled, not the raw string: the key is an expression evaluated per surface.
        expect(kept?.state?.kind === 'table' && typeof kept.state.key.eval).toBe('function');
      });

      it('keeps a bound toggle at VIEW scope keyed on `selection.keys` — the reach it exists for', () => {
        // The whole point of the bound form: `state.when` is row-scope only because a toolbar has no
        // observer. This one brings its own.
        expect(actionAt('view', bound({ key: 'selection.keys' }), CMD)?.state?.kind).toBe('table');
      });

      it('drops a bound toggle keyed on `selection.rows` — a snapshot is not an identity', () => {
        // The ADR's one settled rule. `selection.rows` carries values frozen at the last
        // selection-SET change, so keying a live subscription off it rebuilds the staleness that
        // forced the §2 amendment, one layer down.
        for (const key of ['selection.rows[0].id', 'selection.rows']) {
          expect(actionAt('view', bound({ key }), CMD)).toBeUndefined();
        }
      });

      it('drops a bound toggle whose use of `selection` cannot be analysed — fail closed', () => {
        // `selection[x]` names a property only known at runtime, so it cannot be PROVEN not to read
        // `rows`. Not proven safe is not safe.
        expect(actionAt('view', bound({ key: 'selection[app.id]' }), CMD)).toBeUndefined();
      });

      it('drops a bound toggle reading `row.*` outside row scope', () => {
        for (const scope of ['global', 'panel', 'view'] as const) {
          expect(actionAt(scope, bound(), CMD)).toBeUndefined();
        }
      });

      it('drops a bound toggle over an undeclared table', () => {
        expect(actionAt('row', bound({ table: 'nope' }), CMD)).toBeUndefined();
      });

      it('drops a bound toggle over a table with more than one key column', () => {
        // A key expression resolves to ONE value; a compound key has no single identity for it to be.
        // The gauge already requires exactly one, after an unfiltered subscribe sat behind a dial.
        expect(actionAt('row', bound({ table: 'twoKeys' }), CMD)).toBeUndefined();
      });

      it('drops a bound toggle over an undeclared or NON-BOOL column', () => {
        // A toggle's state is boolean. `Boolean("false")` is `true`, so a string column would render
        // the opposite of what it says.
        expect(actionAt('row', bound({ column: 'nope' }), CMD)).toBeUndefined();
        expect(actionAt('row', bound({ column: 'status' }), CMD)).toBeUndefined();
      });

      it('drops a bound toggle whose key expression will not parse', () => {
        expect(actionAt('row', bound({ key: 'row.' }), CMD)).toBeUndefined();
      });

      it('drops a bound toggle with a non-command target', () => {
        expect(
          actionAt('row', bound({}, { target: { builtin: 'settings' } }), CMD)
        ).toBeUndefined();
      });
    });

    it('drops a `state.when` toggle whose expression will not parse', () => {
      expect(actionAt('row', { ...whenToggle, state: { when: 'row.status ==' } })).toBeUndefined();
    });

    it('drops a settings-backed toggle at ROW scope — settings have no row scope', () => {
      expect(actionAt('row', settingToggle())).toBeUndefined();
    });
  });

  describe('the settings target is normalised, so the model stays total', () => {
    it('synthesises a `setting` target from the state, with the scope resolved', () => {
      const panel = actionAt('panel', settingToggle());
      expect(panel?.target).toEqual({
        kind: 'setting',
        setting: 'grid.quickSearch',
        scope: 'panel',
      });
    });

    it('resolves the scope from where the action is DECLARED', () => {
      // A toggle in a panel header changes that panel; one in the app menu changes the app.
      expect(actionAt('global', settingToggle())?.target).toMatchObject({ scope: 'app' });
      expect(actionAt('panel', settingToggle())?.target).toMatchObject({ scope: 'panel' });
    });

    it('drops a settings toggle at VIEW scope — no store routes view scope yet', () => {
      // Found in MR review round 2: `withPanelScope` (#146) routes `panel` only, so a view-scope
      // write falls through to the connection store and throws. The toggle would have published,
      // rendered, and been unable to write — the failure this slice exists to prevent. View-scope
      // settings persistence is its own slice.
      expect(actionAt('view', settingToggle())).toBeUndefined();
    });
  });
});

describe('metadataVersion 1.10 is a HIGHER minor than 1.9 (#158)', () => {
  const doc = (version: string) =>
    JSON.stringify({
      metadataVersion: version,
      app: { id: 'a', version: '1' },
      actions: [
        {
          name: 'go',
          label: 'Go',
          menuLocation: 'Go',
          menuGroup: '1_only_from_1_9',
          target: { builtin: 'settings' },
        },
      ],
    });

  const groupAt = (version: string): string | undefined =>
    parseAppModel(doc(version)).actions.all()[0]?.action.menuGroup;

  it('reads 1.10 as NEWER than 1.9, not older', () => {
    // The trap is string comparison: "1.10" < "1.9" lexically, so anything comparing versions as
    // TEXT reads 1.10 as the older document and silently reverts every gate the newer one relies on.
    // `menuGroup` is honoured only from 1.9, so it is the witness — and it is asserted in THREE
    // versions, because "1.10 keeps it" alone would also pass if the gate were simply always on.
    expect(groupAt('1.8')).toBeUndefined();
    expect(groupAt('1.9')).toBe('1_only_from_1_9');
    expect(groupAt('1.10')).toBe('1_only_from_1_9');
  });

  it('still refuses a major it does not interpret', () => {
    expect(() => parseAppModel(doc('2.0'))).toThrow(/metadataVersion major 2/);
  });
});

const FORMAT_VECTORS = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/format'
);

interface GrammarCase {
  name: string;
  table: { kind: 'source' | 'virtual'; columns: { id: string; type: string }[] };
  ref: string;
  format: unknown;
  server: 'accept' | { error: string };
  clientGrammar: 'number' | 'time' | null;
  comment?: string;
}

const GRAMMAR = JSON.parse(readFileSync(join(FORMAT_VECTORS, 'grammar.json'), 'utf8')) as {
  description: string;
  cases: GrammarCase[];
};

/** The one-panel document each grammar case describes. Shared with the Java side by shape, not code. */
function grammarDoc(c: GrammarCase): string {
  const table =
    c.table.kind === 'source'
      ? {
          id: 't',
          type: 'source',
          source: 's1',
          key: ['k'],
          columns: [{ id: 'k', type: 'string' }, ...c.table.columns],
        }
      : {
          id: 't',
          type: 'virtual',
          key: ['k'],
          pipeline: [{ op: 'project', input: 'src', columns: ['k'] }],
        };
  const tables =
    c.table.kind === 'source'
      ? [table]
      : [
          {
            id: 'src',
            type: 'source',
            source: 's1',
            key: ['k'],
            columns: [{ id: 'k', type: 'string' }],
          },
          table,
        ];
  return JSON.stringify({
    metadataVersion: '1.13',
    app: { id: 'a', version: '1' },
    dataSources: [{ id: 's1', plugin: 'p', adapterGroup: 'g' }],
    tables,
    panels: [
      {
        id: 'p',
        title: 'P',
        view: {
          id: 'v',
          type: 'table',
          table: 't',
          config: { columns: [{ ref: c.ref, format: c.format }] },
        },
      },
    ],
  });
}

describe('grammar selection (ADR-0034 §6)', () => {
  // Driven by `metadata/vectors/format/grammar.json`, the same fixture the Java validator runs.
  // Render vectors cannot reach this: choosing the DATE grammar for `#,##0.00` renders the literal
  // text `#,##0.00` in every cell, identically on both sides, with every render vector still green.
  it('loaded the fixture', () => {
    expect(GRAMMAR.cases.length).toBeGreaterThanOrEqual(12);
    expect(GRAMMAR.cases.some((c) => c.clientGrammar === 'time')).toBe(true);
    expect(GRAMMAR.cases.some((c) => c.clientGrammar === null)).toBe(true);
  });

  it.each(GRAMMAR.cases.map((c) => [c.name, c] as const))('%s', (_name, testCase) => {
    const column = firstView(parseAppModel(grammarDoc(testCase)), 'p')?.tableConfig?.columns[0];
    const format = column?.format;
    if (testCase.clientGrammar === null) {
      // Dropped, not guessed. The column renders its TYPE default — which is what the client owes
      // when nothing in the document can say which grammar a pattern is written in.
      expect(format).toBeUndefined();
    } else {
      expect(format?.grammar).toBe(testCase.clientGrammar);
      expect(format?.via).toBe('pattern');
      expect(format?.via === 'pattern' ? format.pattern : undefined).toBe(
        typeof testCase.format === 'string'
          ? testCase.format
          : (testCase.format as { pattern: string }).pattern
      );
    }
  });
});

interface IntlCase {
  name: string;
  ref: string;
  format: unknown;
  server: 'accept' | { error: string };
  client: { grammar: string; options: Record<string, unknown>; [k: string]: unknown } | null;
  table?: 'virtual';
  comment?: string;
}

const INTL = JSON.parse(readFileSync(join(FORMAT_VECTORS, 'intl.json'), 'utf8')) as {
  description: string;
  cases: IntlCase[];
};

/** The one-panel document each `intl` case describes. Shared with the Java side by shape, not code. */
function intlDoc(c: IntlCase): string {
  // A VIRTUAL table's output schema is derived, so neither publish nor the client can see a column
  // type — which is exactly what a `table: 'virtual'` case is for.
  const tables =
    c.table === 'virtual'
      ? [
          {
            id: 'src',
            type: 'source',
            source: 's1',
            key: ['k'],
            columns: [{ id: 'k', type: 'string' }],
          },
          {
            id: 't',
            type: 'virtual',
            key: ['k'],
            pipeline: [{ op: 'project', input: 'src', columns: ['k'] }],
          },
        ]
      : [
          {
            id: 't',
            type: 'source',
            source: 's1',
            key: ['k'],
            columns: [
              { id: 'k', type: 'string' },
              { id: 'count', type: 'int64' },
              { id: 'price', type: 'decimal' },
              { id: 'rate', type: 'float64' },
              { id: 'at', type: 'timestamp' },
              { id: 'name', type: 'string' },
            ],
          },
        ];
  return JSON.stringify({
    metadataVersion: '1.13',
    app: { id: 'a', version: '1' },
    dataSources: [{ id: 's1', plugin: 'p', adapterGroup: 'g' }],
    tables,
    panels: [
      {
        id: 'p',
        title: 'P',
        view: {
          id: 'v',
          type: 'table',
          table: 't',
          config: { columns: [{ ref: c.ref, format: c.format }] },
        },
      },
    ],
  });
}

describe('the `intl` escape hatch (ADR-0034 §2)', () => {
  // Driven by `metadata/vectors/format/intl.json`, the same fixture the Java validator runs. The two
  // sides pin different halves, as everywhere here: the server REJECTS, the client DROPS — and the
  // client being the more permissive of the two is the drift that would matter.
  it('loaded the fixture, and it covers what its description claims', () => {
    expect(INTL.cases.length).toBeGreaterThanOrEqual(30);
    expect(INTL.cases.some((c) => c.client !== null)).toBe(true);
    expect(INTL.cases.some((c) => c.client === null)).toBe(true);
    // Each of these was claimed by the description before the fixture had it, or was a whole rule
    // with no case at all. A corpus that has drifted from what it says it covers is worse than one
    // that says less.
    expect(INTL.cases.some((c) => c.table === 'virtual')).toBe(true);
    expect(INTL.cases.some((c) => JSON.stringify(c.format).includes('useGrouping'))).toBe(true);
    expect(INTL.cases.some((c) => c.ref === 'at')).toBe(true);
    expect(INTL.cases.some((c) => c.ref === 'price')).toBe(true);
  });

  it.each(INTL.cases.map((c) => [c.name, c] as const))('%s', (_name, testCase) => {
    const format = firstView(parseAppModel(intlDoc(testCase)), 'p')?.tableConfig?.columns[0]
      ?.format;
    if (testCase.client === null) {
      expect(format).toBeUndefined();
      return;
    }
    expect(format?.via).toBe('intl');
    expect(format).toEqual({ via: 'intl', ...testCase.client });
  });
});

describe('a column `format` reaches the render path (ADR-0034, #182)', () => {
  // These go through `parseAppModel`, not a hand-built ViewModel, because the two defects they pin
  // were BOTH in the interpreter: a record view was never given a `tableConfig` at all, and
  // `interpretTableConfig` coerced the object form to `undefined` with `str()`. A hand-built
  // ViewModel carries a `tableConfig` someone wrote by hand and passes either way.
  const doc = (viewType: string, format: unknown): string =>
    JSON.stringify({
      metadataVersion: '1.13',
      app: { id: 'a', version: '1' },
      dataSources: [{ id: 's1', plugin: 'p', adapterGroup: 'g' }],
      tables: [
        {
          id: 't',
          type: 'source',
          source: 's1',
          key: ['pid'],
          columns: [
            { id: 'pid', type: 'string' },
            { id: 'price', type: 'decimal' },
          ],
        },
      ],
      panels: [
        {
          id: 'p',
          title: 'P',
          view: {
            id: 'v',
            type: viewType,
            table: 't',
            ...(viewType === 'record' ? { params: { pid: { column: 'pid' } } } : {}),
            config: { columns: [{ ref: 'price', format }] },
          },
        },
      ],
    });

  const columnOf = (json: string): { ref: string; format?: ColumnFormat } | undefined =>
    firstView(parseAppModel(json), 'p')?.tableConfig?.columns[0];

  it('carries a bare pattern on a table view', () => {
    expect(columnOf(doc('table', "0.0'%'"))?.format).toEqual({
      via: 'pattern',
      grammar: 'number',
      pattern: "0.0'%'",
    });
  });

  it('carries the OBJECT form on a table view, which `str()` used to discard', () => {
    expect(columnOf(doc('table', { pattern: '¤#,##0.00', currency: 'USD' }))?.format).toEqual({
      via: 'pattern',
      grammar: 'number',
      pattern: '¤#,##0.00',
      currency: 'USD',
    });
  });

  it('keeps a rounding mode, and drops one it does not know', () => {
    expect(
      columnOf(doc('table', { pattern: '#,##0.00', roundingMode: 'halfEven' }))?.format
    ).toEqual({ via: 'pattern', grammar: 'number', pattern: '#,##0.00', roundingMode: 'halfEven' });
    expect(
      columnOf(doc('table', { pattern: '#,##0.00', roundingMode: 'bankers' }))?.format
    ).toEqual({ via: 'pattern', grammar: 'number', pattern: '#,##0.00' });
  });

  it('builds a tableConfig for a RECORD view, which had none at all', () => {
    // Without this the record view fell back to raw schema order and saw no formats — so every
    // format declared on demo-system's own detail panel was inert.
    const format = columnOf(doc('record', "0.0'%'"))?.format;
    expect(format?.via === 'pattern' ? format.pattern : undefined).toBe("0.0'%'");
  });

  it('ignores a `format` in a pre-1.13 document', () => {
    // The FIELD is older than the grammar — it was parsed and ignored long before ADR-0034 — so an
    // un-gated reader starts honouring a pattern in a document that predates it. Publish rejects
    // such a document, but the client has no publish step, and a 1.12 definition may well carry a
    // pre-1.13 `format` value meaning something else (`"price"`, say).
    const json = doc('table', "0.0'%'").replace('"1.13"', '"1.12"');
    expect(columnOf(json)?.format).toBeUndefined();
    expect(columnOf(json)?.ref).toBe('price');
  });

  // The `intl` shape's own cases live in the fixture-driven block above, driven by
  // `metadata/vectors/format/intl.json` and shared with the Java validator. An ad-hoc set here as
  // well would be a second contract to keep in step with the first, and the first one drifted the
  // moment §6's decimal rules landed.

  it('drops a format it cannot read rather than passing something through', () => {
    expect(columnOf(doc('table', 42))?.format).toBeUndefined();
    expect(columnOf(doc('table', { roundingMode: 'halfEven' }))?.format).toBeUndefined();
    expect(columnOf(doc('table', ''))?.format).toBeUndefined();
  });
});

/**
 * A view column's `hidden` is read only from metadataVersion 1.20 (#230).
 *
 * Gated because an OLDER document that happens to carry the key means nothing by it — publish did not
 * validate it then — so reading it would make a column vanish from a view that has rendered it for a
 * year. The same reason every other column field carries its own fence.
 */
describe('view column `hidden` (#230)', () => {
  const doc = (version: string): string =>
    JSON.stringify({
      metadataVersion: version,
      app: { id: 'a', version: '1.0.0' },
      tables: [
        {
          id: 't',
          type: 'source',
          key: ['sym'],
          columns: [
            { id: 'sym', type: 'string' },
            { id: 'qty', type: 'int64' },
          ],
        },
      ],
      panels: [
        {
          id: 'p',
          title: 'P',
          view: {
            type: 'table',
            table: 't',
            config: { columns: [{ ref: 'sym' }, { ref: 'qty', hidden: true }] },
          },
        },
      ],
    });

  const hiddenFlags = (version: string): (boolean | undefined)[] => {
    const model = parseAppModel(doc(version));
    const panel = model.panels.get('p');
    const view = panel === undefined ? undefined : panelViews(panel)[0];
    return (view?.tableConfig?.columns ?? []).map((c) => c.hidden);
  };

  it('is read at 1.20', () => {
    expect(hiddenFlags('1.20')).toEqual([false, true]);
  });

  it('is NOT read below the fence, so an older document keeps rendering the column', () => {
    expect(hiddenFlags('1.19')).toEqual([false, false]);
  });
});

describe('interpret — a default its own declaration rejects is dropped (#271, ADR-0045 D7)', () => {
  // The value rule itself is pinned by metadata/vectors/setting-values (both languages); this pins the
  // WIRING: the interpreter applies it to every app declaration's default, reading the declaration's
  // own values and bounds, and keeps the declaration.
  const declared = (decl: Record<string, unknown>) =>
    parseAppModel(
      JSON.stringify({
        app: { id: 'a' },
        settings: [{ id: 'app.x', title: 'X', scopes: ['global'], ...decl }],
      })
    ).settings.find((d) => d.id === 'app.x');

  it.each([
    ['integer above its maximum', { type: 'integer', maximum: 2000, default: 4000 }],
    ['integer below its minimum', { type: 'integer', minimum: 0, default: -1 }],
    ['integer given a string', { type: 'integer', default: 'abc' }],
    ['enum not among its values', { type: 'enum', values: ['a', 'b'], default: 'c' }],
    ['boolean given a string', { type: 'boolean', default: 'yes' }],
    ['decimal that does not parse', { type: 'decimal', default: '5abc' }],
    ['null', { type: 'integer', default: null }],
  ])('drops %s, keeping the setting', (_why: string, decl: Record<string, unknown>) => {
    const d = declared(decl);
    expect(d).toBeDefined();
    expect(d?.default).toBeUndefined();
  });

  it.each([
    ['integer within bounds', { type: 'integer', minimum: 0, maximum: 2000, default: 400 }, 400],
    ['enum member', { type: 'enum', values: ['a', 'b'], default: 'b' }, 'b'],
    ['decimal hex string', { type: 'decimal', default: '0x10' }, '0x10'],
    ['color', { type: 'color', default: '#1a9850' }, '#1a9850'],
  ])('keeps %s', (_why: string, decl: Record<string, unknown>, expected: unknown) => {
    expect(declared(decl)?.default).toBe(expected);
  });
});
