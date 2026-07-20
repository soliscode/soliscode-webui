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

const model = (over: Partial<ActionModel>): ActionModel => ({
  id: over.id ?? 'a',
  label: over.label ?? over.id ?? 'A',
  target: { kind: 'builtin', action: 'settings' },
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

  it('never shows menu/context/overflow/row-inline or menuLocation actions', () => {
    renderHeader([
      { action: model({ id: 'm', label: 'Menu', placement: 'menu' }), scope: 'panel' },
      { action: model({ id: 'c', label: 'Context', placement: 'context' }), scope: 'panel' },
      { action: model({ id: 'o', label: 'Overflow', placement: 'overflow' }), scope: 'panel' },
      { action: model({ id: 'ri', label: 'Inline', placement: 'row-inline' }), scope: 'panel' },
      { action: model({ id: 'ml', label: 'Located', menuLocation: 'File/Open' }), scope: 'panel' },
    ]);
    expect(screen.queryByRole('button')).toBeNull();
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
