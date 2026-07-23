import { compile, type ExprContext } from '@soliscode/expr';
import { SettingsService } from '@soliscode/settings';
import { fireEvent, render, screen } from '@testing-library/react';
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
