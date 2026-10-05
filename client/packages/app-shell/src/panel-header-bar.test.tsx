import { compile, type ExprContext } from '@soliscode/expr';
import { SettingsService, type SettingDeclaration } from '@soliscode/settings';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import type { ScopedAction } from './action-placement.js';
import type { ActionModel } from './interpreter.js';
import { PanelHeaderBar } from './panel-header-bar.js';

function settings(labelStyle = 'both'): SettingsService {
  const svc = new SettingsService();
  svc.register({
    id: 'chrome.panel-header.labelStyle',
    title: 'Panel header label style',
    type: 'enum',
    default: labelStyle,
    values: ['icon', 'text', 'both'],
    scopes: ['global', 'app'],
  });
  return svc;
}

// Default `primary: true` so a bare test action renders as an INLINE button (the guard/invocation suites
// assert buttons directly). The inline/overflow split itself is exercised by the dedicated suite below and
// by action-placement.test.ts; those cases set `primary`/`placement` explicitly.
const model = (over: Partial<ActionModel>): ActionModel => ({
  id: over.id ?? 'a',
  label: over.label ?? over.id ?? 'A',
  target: { kind: 'builtin', action: 'settings' },
  primary: true,
  ...over,
});

function renderHeader(
  actions: ScopedAction[],
  opts: { invoke?: (action: ActionModel, ctx: ExprContext) => void } = {}
) {
  const invoke = opts.invoke ?? vi.fn();
  const rendered = render(
    <PanelHeaderBar
      actions={actions}
      appId="app"
      panelId="panel.x"
      settingsService={settings()}
      invoke={invoke}
    />
  );
  return { invoke, ...rendered };
}

describe('PanelHeaderBar — placement filtering', () => {
  it('shows panel-scope actions and hides an inherited global unless it opts into placement=toolbar', () => {
    renderHeader([
      { action: model({ id: 'p', label: 'Panel' }), scope: 'panel' },
      { action: model({ id: 'g', label: 'Global' }), scope: 'global' },
      {
        action: model({ id: 'g-optin', label: 'GlobalOptIn', placement: 'toolbar' }),
        scope: 'global',
      },
    ]);
    expect(screen.getByRole('button', { name: 'Panel' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Global' })).toBeNull(); // inherited, no opt-in
    expect(screen.getByRole('button', { name: 'GlobalOptIn' })).toBeInTheDocument();
  });

  it('never shows menu/context/row-inline, menuLocation, or unknown-placement actions', () => {
    renderHeader([
      { action: model({ id: 'm', label: 'Menu', placement: 'menu' }), scope: 'panel' },
      { action: model({ id: 'c', label: 'Context', placement: 'context' }), scope: 'panel' },
      { action: model({ id: 'ri', label: 'Inline', placement: 'row-inline' }), scope: 'panel' },
      { action: model({ id: 'ml', label: 'Located', menuLocation: 'File/Open' }), scope: 'panel' },
      { action: model({ id: 'x', label: 'Typo', placement: 'nope' }), scope: 'panel' }, // fail closed
    ]);
    expect(screen.queryByRole('button')).toBeNull(); // no strip at all (not even the kebab)
  });

  it('renders nothing (no strip) when no action is visible', () => {
    const { container } = renderHeader([
      { action: model({ id: 'g', label: 'Global' }), scope: 'global' },
    ]);
    expect(container.querySelector('.sc-panel-header')).toBeNull();
  });

  it('tags the strip with the panel id', () => {
    const { container } = renderHeader([
      { action: model({ id: 'p', label: 'Panel' }), scope: 'panel' },
    ]);
    expect(container.querySelector('.sc-panel-header')).toHaveAttribute(
      'data-panel-header',
      'panel.x'
    );
  });
});

describe('PanelHeaderBar — inline vs overflow split (#70)', () => {
  it('renders primary actions inline and non-primary ones behind the overflow kebab', () => {
    renderHeader([
      { action: model({ id: 'p1', label: 'PrimaryOne', primary: true }), scope: 'panel' },
      { action: model({ id: 'n1', label: 'Extra', primary: false }), scope: 'panel' },
    ]);
    // The primary action is an inline button; the non-primary one is NOT (it's in the closed overflow).
    expect(screen.getByRole('button', { name: 'PrimaryOne' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Extra' })).toBeNull();
    // The kebab trigger appears (there is an overflow member).
    expect(screen.getByRole('button', { name: 'More actions' })).toBeInTheDocument();
  });

  it('opens the overflow menu on kebab click and reveals the overflowed action', () => {
    renderHeader([{ action: model({ id: 'n1', label: 'Extra', primary: false }), scope: 'panel' }]);
    // Closed: only the kebab shows.
    expect(screen.queryByRole('button', { name: 'Extra' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'More actions' }));
    expect(screen.getByRole('button', { name: 'Extra' })).toBeInTheDocument();
  });

  it('shows a `placement:"overflow"` action in the menu even when it is primary', () => {
    renderHeader([
      {
        action: model({ id: 'o', label: 'Buried', primary: true, placement: 'overflow' }),
        scope: 'panel',
      },
    ]);
    expect(screen.queryByRole('button', { name: 'Buried' })).toBeNull(); // placement wins over primary
    fireEvent.click(screen.getByRole('button', { name: 'More actions' }));
    expect(screen.getByRole('button', { name: 'Buried' })).toBeInTheDocument();
  });

  it('invokes an overflowed action with the panel context and closes the menu', () => {
    const invoke = vi.fn();
    renderHeader(
      [{ action: model({ id: 'n1', label: 'Extra', primary: false }), scope: 'panel' }],
      {
        invoke,
      }
    );
    fireEvent.click(screen.getByRole('button', { name: 'More actions' }));
    fireEvent.click(screen.getByRole('button', { name: 'Extra' }));
    expect(invoke).toHaveBeenCalledTimes(1);
    const [action, ctx] = invoke.mock.calls[0] as [ActionModel, ExprContext];
    expect(action.id).toBe('n1');
    expect(ctx['panel']).toEqual({ id: 'panel.x' });
    expect(screen.queryByRole('button', { name: 'Extra' })).toBeNull(); // dismissed after invoke
  });
});

describe('PanelHeaderBar — guards over a selection-less panel context', () => {
  it('evaluates app/panel guards against the panel context', () => {
    renderHeader([
      {
        action: model({
          id: 'match',
          label: 'Match',
          visibleWhen: compile('panel.id == "panel.x"'),
        }),
        scope: 'panel',
      },
      {
        action: model({
          id: 'miss',
          label: 'Miss',
          visibleWhen: compile('panel.id == "panel.other"'),
        }),
        scope: 'panel',
      },
    ]);
    expect(screen.getByRole('button', { name: 'Match' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Miss' })).toBeNull();
  });

  it('fails closed on a guard that reaches for selection (no selection at panel scope)', () => {
    // A panel context carries no `selection`, so `selection.count` is a runtime error → hidden/disabled.
    renderHeader([
      {
        action: model({
          id: 'vis',
          label: 'HiddenGuard',
          visibleWhen: compile('selection.count > 0'),
        }),
        scope: 'panel',
      },
      {
        action: model({
          id: 'en',
          label: 'DisabledGuard',
          enabledWhen: compile('selection.count > 0'),
        }),
        scope: 'panel',
      },
    ]);
    expect(screen.queryByRole('button', { name: 'HiddenGuard' })).toBeNull();
    expect(screen.getByRole('button', { name: 'DisabledGuard' })).toBeDisabled();
  });

  it('disables an action declaring a selection requirement (never satisfiable at panel scope)', () => {
    renderHeader([
      {
        action: model({ id: 's', label: 'NeedsRow', selection: { mode: 'single' } }),
        scope: 'panel',
      },
    ]);
    expect(screen.getByRole('button', { name: 'NeedsRow' })).toBeDisabled();
  });
});

describe('PanelHeaderBar — invocation', () => {
  it('invokes with the action and the panel context', () => {
    const invoke = vi.fn();
    renderHeader([{ action: model({ id: 'p', label: 'Panel' }), scope: 'panel' }], { invoke });
    fireEvent.click(screen.getByRole('button', { name: 'Panel' }));
    expect(invoke).toHaveBeenCalledTimes(1);
    const [action, ctx] = invoke.mock.calls[0] as [ActionModel, ExprContext];
    expect(action.id).toBe('p');
    expect(ctx['panel']).toEqual({ id: 'panel.x' });
    expect(ctx['app']).toEqual({ id: 'app' });
    expect(ctx['selection']).toBeUndefined();
  });
});

describe('panel settings gear (ADR-0028, #146)', () => {
  const decl = (over: Partial<SettingDeclaration> = {}): SettingDeclaration => ({
    id: 'chrome.panel-header.labelStyle',
    title: 'Panel header label style',
    type: 'enum',
    default: 'both',
    values: ['icon', 'text', 'both'],
    scopes: ['global', 'app', 'panel'],
    ...over,
  });

  const renderHeader = (svc: SettingsService, actions: ScopedAction[] = []) =>
    render(
      <PanelHeaderBar
        actions={actions}
        appId="a"
        panelId="panel.p"
        settingsService={svc}
        invoke={() => undefined}
      />
    );

  it('renders the strip for a panel with settings and NO actions', () => {
    // The header used to return null on "no visible actions"; the gear would have had nowhere to live.
    const svc = new SettingsService();
    svc.register(decl());
    renderHeader(svc);
    expect(document.querySelector('[data-panel-settings-trigger="panel.p"]')).not.toBeNull();
  });

  it('hides the gear when no panel-scoped declaration is visible', () => {
    const svc = new SettingsService();
    svc.register(decl({ scopes: ['global', 'app'] })); // not panel-scopeable
    renderHeader(svc);
    expect(document.querySelector('[data-panel-settings-trigger="panel.p"]')).toBeNull();
  });

  it('hides the gear for a panel-scoped declaration marked hidden', () => {
    const svc = new SettingsService();
    svc.register(decl({ ui: { hidden: true } }));
    renderHeader(svc);
    expect(document.querySelector('[data-panel-settings-trigger="panel.p"]')).toBeNull();
  });

  it('the HEADER honours a panel override — its accessor is bound to the panel', async () => {
    // Asserted through the rendered header, not through an accessor built in the test: without
    // `panelId` in the header's OWN accessor context the cascade skips panel scope and every override
    // is dead on arrival — and a test that builds its own accessor passes right through that bug.
    const svc = new SettingsService();
    svc.register(decl());
    await svc
      .accessor({ appId: 'a', panelId: 'panel.p' })
      .set('chrome.panel-header.labelStyle', 'icon', 'panel');

    renderHeader(svc, [{ action: model({ id: 'p', label: 'Panel' }), scope: 'panel' }]);
    // `data-label-style` is the resolved style the header actually applied. Asserted instead of the
    // accessible name because icon mode deliberately keeps `aria-label = label`, and an icon-less
    // action falls back to text anyway — so the name could never distinguish the two.
    expect(document.querySelector('[data-action="p"]')?.getAttribute('data-label-style')).toBe(
      'icon'
    );
  });

  it('hides the gear when the only panel-scoped declaration is one this panel cannot consume', () => {
    // The gear predicate and the popover list MUST be the same filtered set (ADR-0028 §5): a gear that
    // opens an empty popover is the same defect as a popover with no gear. Asserted with a service
    // that registers ONLY a grid setting, because the framework's own `chrome.panel-header.*` always
    // applies — so with it present the gear shows either way and the filter is unobservable here.
    const svc = new SettingsService();
    svc.register(
      decl({ id: 'grid.flashDurationMs', title: 'Flash duration', type: 'integer', default: 400 })
    );
    render(
      <PanelHeaderBar
        actions={[]}
        appId="a"
        panelId="panel.p"
        hostedViewTypes={new Set(['chart'])}
        settingsService={svc}
        invoke={() => undefined}
      />
    );
    expect(document.querySelector('[data-panel-settings-trigger="panel.p"]')).toBeNull();
  });

  it('shows it for the same declaration when the panel hosts a table', () => {
    const svc = new SettingsService();
    svc.register(
      decl({ id: 'grid.flashDurationMs', title: 'Flash duration', type: 'integer', default: 400 })
    );
    render(
      <PanelHeaderBar
        actions={[]}
        appId="a"
        panelId="panel.p"
        hostedViewTypes={new Set(['table'])}
        settingsService={svc}
        invoke={() => undefined}
      />
    );
    expect(document.querySelector('[data-panel-settings-trigger="panel.p"]')).not.toBeNull();
  });

  it('a panel override does not leak to another panel', async () => {
    const svc = new SettingsService();
    svc.register(decl());
    await svc
      .accessor({ appId: 'a', panelId: 'panel.p' })
      .set('chrome.panel-header.labelStyle', 'icon', 'panel');

    render(
      <PanelHeaderBar
        actions={[{ action: model({ id: 'p', label: 'Panel' }), scope: 'panel' }]}
        appId="a"
        panelId="panel.other"
        settingsService={svc}
        invoke={() => undefined}
      />
    );
    expect(document.querySelector('[data-action="p"]')?.getAttribute('data-label-style')).toBe(
      'both'
    ); // the other panel keeps the inherited style
  });
});

describe('PanelHeaderBar — toggle controls (ADR-0029 §1/§2, #148 slice 1a)', () => {
  const quickSearch = (): SettingsService => {
    const svc = new SettingsService();
    svc.register({
      id: 'grid.quickSearch',
      title: 'Quick search',
      type: 'boolean',
      default: false,
      scopes: ['global', 'app', 'panel'],
    });
    return svc;
  };

  const toggleAction: ScopedAction = {
    action: {
      id: 'qs',
      label: 'Quick search',
      control: 'toggle',
      icons: { on: 'eye', off: 'eye-off' },
      target: { kind: 'setting', setting: 'grid.quickSearch', scope: 'panel' },
      primary: true,
    } as unknown as ActionModel,
    scope: 'panel',
  };

  const renderWith = (svc: SettingsService) =>
    render(
      <PanelHeaderBar
        actions={[toggleAction]}
        appId="a"
        panelId="panel.p"
        settingsService={svc}
        invoke={() => undefined}
      />
    );

  it("renders the toggle from the PANEL-scoped value, through the header's own accessor", () => {
    // Asserted through the rendered header rather than an accessor built here: without `panelId` in
    // the header's own context the cascade skips panel scope, and a test that builds its own accessor
    // passes straight through that bug (the #146 lesson).
    const svc = quickSearch();
    void svc.accessor({ appId: 'a', panelId: 'panel.p' }).set('grid.quickSearch', true, 'panel');
    renderWith(svc);
    expect(screen.getByRole('button', { pressed: true, name: 'Quick search' })).toBeInTheDocument();
  });

  it('re-renders when the setting changes underneath it', async () => {
    // The subscription that makes it live. `useSetting` in this component covers ONE id (labelStyle),
    // so without a general onChange the gear's label-style would track changes and the toggle beside
    // it would not — which looks identical to a working control until someone changes the value.
    const svc = quickSearch();
    renderWith(svc);
    expect(
      screen.getByRole('button', { pressed: false, name: 'Quick search' })
    ).toBeInTheDocument();
    await act(async () => {
      await svc.accessor({ appId: 'a', panelId: 'panel.p' }).set('grid.quickSearch', true, 'panel');
    });
    expect(screen.getByRole('button', { pressed: true, name: 'Quick search' })).toBeInTheDocument();
  });

  it('a panel override does not press the same toggle in another panel', async () => {
    const svc = quickSearch();
    await svc.accessor({ appId: 'a', panelId: 'panel.p' }).set('grid.quickSearch', true, 'panel');
    render(
      <PanelHeaderBar
        actions={[toggleAction]}
        appId="a"
        panelId="panel.other"
        settingsService={svc}
        invoke={() => undefined}
      />
    );
    expect(screen.getAllByRole('button', { pressed: false, name: 'Quick search' }).length).toBe(1);
  });
});

describe('the header lays out like the shell topbar (#158)', () => {
  /** A service whose declaration is PANEL-scoped, which is what makes the gear appear at all. */
  const withGear = (): SettingsService => {
    const svc = new SettingsService();
    svc.register({
      id: 'chrome.panel-header.labelStyle',
      title: 'Panel header label style',
      type: 'enum',
      default: 'both',
      values: ['icon', 'text', 'both'],
      scopes: ['global', 'app', 'panel'],
    });
    return svc;
  };

  const foldedHost = (): HTMLElement => {
    const el = document.createElement('div');
    el.className = 'sc-view-toolbar';
    el.textContent = 'folded';
    return el;
  };

  const headerOf = (): HTMLElement => {
    const el = document.querySelector('[data-panel-header="panel.x"]');
    if (!el) {
      throw new Error('expected a panel header');
    }
    return el as HTMLElement;
  };

  it('puts the settings gear LAST, after the actions', () => {
    // It used to sit between the inline actions and the overflow, which made it read as one more
    // action rather than as the panel's own control. The topbar already puts it last.
    render(
      <PanelHeaderBar
        actions={[{ action: model({ id: 'p', label: 'Panel' }), scope: 'panel' }]}
        appId="app"
        panelId="panel.x"
        settingsService={withGear()}
        invoke={vi.fn()}
      />
    );
    const header = headerOf();
    const gear = header.querySelector('[data-panel-settings-trigger]');
    expect(gear).not.toBeNull();
    expect(header.lastElementChild?.contains(gear as Node)).toBe(true);
  });

  it('carries the spacer that pushes everything after it to the right', () => {
    // jsdom has no layout, so this asserts the MECHANISM and not the effect — deleting the spacer
    // fails here, but only the browser can say the actions actually sit on the right. The e2e
    // (`panel-header.spec.ts`) measures the geometry; this stops the element vanishing silently.
    renderHeader([{ action: model({ id: 'p', label: 'Panel' }), scope: 'panel' }]);
    const spacer = [...headerOf().children].find(
      (k) => (k as HTMLElement).style.marginLeft === 'auto'
    );
    expect(spacer).not.toBeUndefined();
  });

  it('renders a folded view toolbar between the actions and the gear', () => {
    // The order the design gate asked to fix: menu, spacer, panel-header pins, folded view-toolbar
    // pins, gear. Two pin containers share one row, and each editor can only reorder within its own
    // — so the boundary between them has to be deterministic rather than emergent.
    const host = foldedHost();
    render(
      <PanelHeaderBar
        actions={[{ action: model({ id: 'p', label: 'Panel' }), scope: 'panel' }]}
        appId="app"
        panelId="panel.x"
        settingsService={withGear()}
        invoke={vi.fn()}
        foldedToolbarHost={host}
      />
    );
    const header = headerOf();
    const kids = [...header.children];
    // `closest`-style matching, not `querySelector`: an inline action IS the button, and
    // `querySelector` does not match the element itself — which made the finder silently return -1
    // and the assertion read as a layout failure.
    const has = (k: Element, sel: string): boolean =>
      k.matches(sel) || k.querySelector(sel) !== null;
    const actionIdx = kids.findIndex((k) => has(k, '[data-action="p"]'));
    const foldedIdx = kids.findIndex((k) => k.contains(host));
    const gearIdx = kids.findIndex((k) => has(k, '[data-panel-settings-trigger]'));
    expect(foldedIdx).toBeGreaterThan(actionIdx);
    expect(gearIdx).toBeGreaterThan(foldedIdx);
  });

  it('renders the bar for a folded toolbar ALONE — folding must not remove the only toolbar', () => {
    // A one-view panel with no panel-scope actions and no visible panel settings still has its
    // view's actions. Without this the fold would suppress the very bar it moved them into.
    //
    // SCOPE: the host here is a stand-in, so this pins what the header does with a host it is GIVEN,
    // not when it is given one. "Only fold a view that has toolbar actions" is decided in
    // `mountPanel` and asserted in `panel-header.spec.ts` against the real `ActionToolbar` — an MR
    // review caught this test claiming the broader property on the strength of a fake with text in
    // it.
    const host = foldedHost();
    render(
      <PanelHeaderBar
        actions={[]}
        appId="app"
        panelId="panel.x"
        settingsService={new SettingsService()} // no declarations ⇒ no gear
        invoke={vi.fn()}
        foldedToolbarHost={host}
      />
    );
    expect(document.querySelector('[data-panel-header="panel.x"]')).not.toBeNull();
    expect(headerOf().contains(host)).toBe(true);
  });

  it('renders NO bar when there is nothing at all — not even an empty row', () => {
    // The other direction. A bar that always rendered would cost every action-less panel a row, and
    // would pass the test above for the wrong reason.
    render(
      <PanelHeaderBar
        actions={[]}
        appId="app"
        panelId="panel.x"
        settingsService={new SettingsService()}
        invoke={vi.fn()}
      />
    );
    expect(document.querySelector('[data-panel-header="panel.x"]')).toBeNull();
  });
});
