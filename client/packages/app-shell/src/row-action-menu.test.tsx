import { compile, type ExprContext } from '@soliscode/expr';
import { SettingsService } from '@soliscode/settings';
import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import type { ScopedAction } from './action-toolbar.js';
import { buildScopeContext } from './action-context.js';
import { TogglePendingStore } from './toggle-pending.js';
import type { ActionModel } from './interpreter.js';
import { RowActionMenu } from './row-action-menu.js';

function settings(): SettingsService {
  const svc = new SettingsService();
  svc.register({
    id: 'chrome.row.labelStyle',
    title: 'Row menu label style',
    type: 'enum',
    default: 'both',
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

function renderMenu(
  actions: ScopedAction[],
  opts: {
    ctx?: ExprContext;
    onInvoke?: (a: ActionModel, ctx: ExprContext) => void;
    onDismiss?: () => void;
  } = {}
) {
  const onInvoke = opts.onInvoke ?? vi.fn();
  const onDismiss = opts.onDismiss ?? vi.fn();
  render(
    <RowActionMenu
      actions={actions}
      ctx={opts.ctx ?? buildScopeContext({ appId: 'app', row: { columns: {}, key: 'r1' } })}
      appId="app"
      x={100}
      y={120}
      settingsService={settings()}
      togglePending={new TogglePendingStore()}
      onInvoke={onInvoke}
      onDismiss={onDismiss}
    />
  );
  return { onInvoke, onDismiss };
}

describe('RowActionMenu — placement filtering', () => {
  it('shows row-scope actions (+ explicit context) and hides inherited unless placement=context', () => {
    renderMenu([
      { action: model({ id: 'r', label: 'Row' }), scope: 'row' },
      { action: model({ id: 'v', label: 'View' }), scope: 'view' },
      { action: model({ id: 'v-ctx', label: 'ViewCtx', placement: 'context' }), scope: 'view' },
    ]);
    expect(screen.getByRole('button', { name: 'Row' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'View' })).toBeNull(); // inherited, no context opt-in
    expect(screen.getByRole('button', { name: 'ViewCtx' })).toBeInTheDocument();
  });

  it('never shows toolbar/menu/overflow or menuLocation actions', () => {
    const { container } = render(
      <RowActionMenu
        actions={[
          { action: model({ id: 't', label: 'T', placement: 'toolbar' }), scope: 'row' },
          { action: model({ id: 'ml', label: 'ML', menuLocation: 'File/Open' }), scope: 'row' },
        ]}
        ctx={{}}
        appId="app"
        x={0}
        y={0}
        settingsService={settings()}
        togglePending={new TogglePendingStore()}
        onInvoke={vi.fn()}
        onDismiss={vi.fn()}
      />
    );
    expect(container.querySelector('.sc-row-menu')).toBeNull(); // no visible actions → no menu
  });
});

describe('RowActionMenu — guards, invoke, dismiss', () => {
  it('hides a visibleWhen=false action and disables an enabledWhen=false one', () => {
    const ctx = buildScopeContext({ appId: 'app', row: { columns: { qty: 0 }, key: 'r1' } });
    renderMenu(
      [
        {
          action: model({ id: 'hidden', label: 'Hidden', visibleWhen: compile('false') }),
          scope: 'row',
        },
        {
          action: model({ id: 'gated', label: 'Gated', enabledWhen: compile('row.qty > 0') }),
          scope: 'row',
        },
      ],
      { ctx }
    );
    expect(screen.queryByRole('button', { name: 'Hidden' })).toBeNull();
    expect(screen.getByRole('button', { name: 'Gated' })).toBeDisabled(); // row.qty is 0
  });

  it('invokes + dismisses on click', () => {
    const onInvoke = vi.fn();
    const onDismiss = vi.fn();
    const action = model({ id: 'go', label: 'Go', target: { kind: 'openPanel', panel: 'p' } });
    renderMenu([{ action, scope: 'row' }], { onInvoke, onDismiss });
    fireEvent.click(screen.getByRole('button', { name: 'Go' }));
    expect(onInvoke).toHaveBeenCalledWith(action, expect.any(Object)); // (action, ctx)
    expect(onDismiss).toHaveBeenCalledOnce();
  });

  it('dismisses on Escape and on an outside mousedown', () => {
    const onDismiss = vi.fn();
    renderMenu([{ action: model({ id: 'r', label: 'Row' }), scope: 'row' }], { onDismiss });
    fireEvent.keyDown(document, { key: 'Escape' });
    expect(onDismiss).toHaveBeenCalledTimes(1);
    fireEvent.mouseDown(document.body);
    expect(onDismiss).toHaveBeenCalledTimes(2);
  });
});
