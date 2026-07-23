import { compile, type ExprContext } from '@soliscode/expr';
import { SettingsService } from '@soliscode/settings';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { ActionToolbar, type ScopedAction } from './action-toolbar.js';
import type { ActionModel } from './interpreter.js';
import { createSelectionStore, type SelectionStore } from './selection-store.js';

function settings(): SettingsService {
  const svc = new SettingsService();
  svc.register({
    id: 'chrome.view-toolbar.labelStyle',
    title: 'View toolbar label style',
    type: 'enum',
    default: 'both',
    values: ['icon', 'text', 'both'],
    scopes: ['global', 'app'],
  });
  return svc;
}

// Default `primary: true` so a bare test action renders as an INLINE button (the guard/selection suites
// assert buttons directly). The inline/overflow split is exercised by the dedicated suite below and by
// action-placement.test.ts; those set `primary`/`placement` explicitly.
const model = (over: Partial<ActionModel>): ActionModel => ({
  id: over.id ?? 'a',
  label: over.label ?? over.id ?? 'A',
  target: { kind: 'builtin', action: 'settings' },
  primary: true,
  ...over,
});

function renderToolbar(
  actions: ScopedAction[],
  opts: { store?: SelectionStore; invoke?: (action: ActionModel, ctx: ExprContext) => void } = {}
) {
  const store = opts.store ?? createSelectionStore();
  const invoke = opts.invoke ?? vi.fn();
  render(
    <ActionToolbar
      actions={actions}
      appId="app"
      panelId="panel.x"
      viewId="grid"
      selectionStore={store}
      settingsService={settings()}
      invoke={invoke}
    />
  );
  return { store, invoke };
}

describe('ActionToolbar — placement filtering', () => {
  it('shows view-scope actions and hides inherited panel/global unless explicitly placement=toolbar', () => {
    renderToolbar([
      { action: model({ id: 'v', label: 'View' }), scope: 'view' },
      { action: model({ id: 'p', label: 'Panel' }), scope: 'panel' },
      {
        action: model({ id: 'g-optin', label: 'GlobalOptIn', placement: 'toolbar' }),
        scope: 'global',
      },
    ]);
    expect(screen.getByRole('button', { name: 'View' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Panel' })).toBeNull(); // inherited, no toolbar opt-in
    expect(screen.getByRole('button', { name: 'GlobalOptIn' })).toBeInTheDocument();
  });

  it('never shows menu/context/row-inline, menuLocation, or unknown-placement actions', () => {
    renderToolbar([
      { action: model({ id: 'm', label: 'Menu', placement: 'menu' }), scope: 'view' },
      { action: model({ id: 'c', label: 'Context', placement: 'context' }), scope: 'view' },
      { action: model({ id: 'ri', label: 'Inline', placement: 'row-inline' }), scope: 'view' },
      { action: model({ id: 'ml', label: 'Located', menuLocation: 'File/Open' }), scope: 'view' },
      { action: model({ id: 'x', label: 'Typo', placement: 'nope' }), scope: 'view' }, // fail closed
    ]);
    expect(screen.queryByRole('button')).toBeNull(); // no strip at all (not even the kebab)
  });

  it('renders nothing (no strip) when no action is visible', () => {
    const { container } = render(
      <ActionToolbar
        actions={[{ action: model({ id: 'p', label: 'Panel' }), scope: 'panel' }]}
        appId="app"
        panelId="panel.x"
        viewId="grid"
        selectionStore={createSelectionStore()}
        settingsService={settings()}
        invoke={vi.fn()}
      />
    );
    expect(container.querySelector('.sc-view-toolbar')).toBeNull();
  });
});

describe('ActionToolbar — inline vs overflow split (#70)', () => {
  it('renders primary actions inline and non-primary ones behind the overflow kebab', () => {
    renderToolbar([
      { action: model({ id: 'p1', label: 'PrimaryOne', primary: true }), scope: 'view' },
      { action: model({ id: 'n1', label: 'Extra', primary: false }), scope: 'view' },
    ]);
    expect(screen.getByRole('button', { name: 'PrimaryOne' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Extra' })).toBeNull(); // in the closed overflow
    expect(screen.getByRole('button', { name: 'More actions' })).toBeInTheDocument();
  });

  it('opens the overflow, invokes an overflowed action with its context, and dismisses', () => {
    const invoke = vi.fn();
    const action = model({ id: 'n1', label: 'Extra', primary: false });
    renderToolbar([{ action, scope: 'view' }], { invoke });
    fireEvent.click(screen.getByRole('button', { name: 'More actions' }));
    fireEvent.click(screen.getByRole('button', { name: 'Extra' }));
    expect(invoke).toHaveBeenCalledWith(action, expect.objectContaining({ app: { id: 'app' } }));
    expect(screen.queryByRole('button', { name: 'Extra' })).toBeNull(); // dismissed after invoke
  });
});

describe('ActionToolbar — guards + selection reactivity', () => {
  it('hides a visibleWhen=false action and disables a selection-requiring one until selection arrives', () => {
    const store = createSelectionStore();
    renderToolbar(
      [
        {
          action: model({ id: 'hidden', label: 'Hidden', visibleWhen: compile('false') }),
          scope: 'view',
        },
        {
          action: model({
            id: 'needsSel',
            label: 'NeedsSel',
            selection: { mode: 'multi', min: 1 },
          }),
          scope: 'view',
        },
      ],
      { store }
    );
    expect(screen.queryByRole('button', { name: 'Hidden' })).toBeNull();
    expect(screen.getByRole('button', { name: 'NeedsSel' })).toBeDisabled();

    // A selection arrives → the store notifies → the toolbar re-renders + re-evaluates enablement.
    act(() => {
      store.set({ keys: ['k1'], rows: [{ index: 0, key: 'k1', fields: {} }] });
    });
    expect(screen.getByRole('button', { name: 'NeedsSel' })).toBeEnabled();
  });

  it('evaluates enabledWhen against the selection context', () => {
    const store = createSelectionStore();
    store.set({ keys: ['k1', 'k2'], rows: [] });
    renderToolbar(
      [
        {
          action: model({
            id: 'single',
            label: 'Single',
            enabledWhen: compile('selection.count == 1'),
          }),
          scope: 'view',
        },
      ],
      { store }
    );
    expect(screen.getByRole('button', { name: 'Single' })).toBeDisabled(); // count is 2
  });

  it('invokes the action with its context on click', () => {
    const invoke = vi.fn();
    const action = model({ id: 'go', label: 'Go', target: { kind: 'openPanel', panel: 'p' } });
    renderToolbar([{ action, scope: 'view' }], { invoke });
    fireEvent.click(screen.getByRole('button', { name: 'Go' }));
    // The toolbar invokes the whole action + its built context (so the shell can route command/bind).
    expect(invoke).toHaveBeenCalledWith(action, expect.objectContaining({ app: { id: 'app' } }));
  });
});
