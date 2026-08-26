import { compile, type ExprContext } from '@soliscode/expr';
import { SettingsService } from '@soliscode/settings';
import { act, fireEvent, render, screen } from '@testing-library/react';
import type { ComponentProps } from 'react';
import { describe, expect, it, vi } from 'vitest';

import type { ScopedAction } from './action-toolbar.js';
import { buildScopeContext } from './action-context.js';
import type { ActionModel } from './interpreter.js';
import { RowActionMenu, showsInRowMenu } from './row-action-menu.js';
import { TogglePendingStore } from './toggle-pending.js';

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
    bound?: ComponentProps<typeof RowActionMenu>['bound'];
  } = {}
) {
  const onInvoke = opts.onInvoke ?? vi.fn();
  const onDismiss = opts.onDismiss ?? vi.fn();
  render(
    <RowActionMenu
      {...(opts.bound === undefined ? {} : { bound: opts.bound })}
      actions={actions}
      ctx={opts.ctx ?? buildScopeContext({ appId: 'app', row: { columns: {}, key: 'r1' } })}
      appId="app"
      x={100}
      y={120}
      settingsService={settings()}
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

describe('RowActionMenu — a BOUND toggle still dismisses the menu (round 3)', () => {
  it('closes on a bound toggle click, as it does for every other control', () => {
    // The dismissal used to live inside `onInvoke`. A bound toggle REPLACES that with its own
    // submit, so it silently stopped happening for exactly one control type — and a menu that stays
    // open over the row it just acted on is the one thing every caller of this assumes cannot occur.
    // A real observation, because an unobserved toggle is correctly DISABLED and a disabled control
    // dismisses nothing — the test would pass for the wrong reason.
    let deliver: ((delta: unknown) => void) | undefined;
    const subscribe = vi.fn(() => {
      const ch: Record<string, unknown> = {
        onSubscribed: () => ch,
        onDelta: (cb: (d: unknown) => void) => {
          deliver = cb;
          return ch;
        },
        onReject: () => ch,
        onStatus: () => ch,
        onResnapshot: () => ch,
        setViewport: () => undefined,
        updateSort: () => undefined,
        updateExpanded: () => undefined,
        updateFilter: () => undefined,
        unsubscribe: () => undefined,
      };
      return ch;
    });
    const bound = {
      connection: { subscribe } as never,
      pending: new TogglePendingStore(),
      surfaceKey: 'panel.x/grid',
      tracker: () => ({
        submit: vi.fn(() => ({
          correlation: 1,
          state: () => ({ phase: 'sent' }) as never,
          onChange: () => () => undefined,
          settled: new Promise<never>(() => undefined),
        })),
      }),
      command: () => ({
        id: 'c',
        title: 'C',
        params: [],
        timeoutMs: 1000,
        unknownOutcomeGuidance: 'g',
      }),
      onFailure: vi.fn(),
    };
    const { onDismiss } = renderMenu(
      [
        {
          action: model({
            id: 'active',
            label: 'Active',
            control: 'toggle',
            icons: { on: 'check', off: 'close' },
            state: {
              kind: 'table',
              table: 'orders',
              key: compile('row.key'),
              column: 'active',
              keyColumn: 'id',
            },
            target: { kind: 'command', mode: 'form', command: 'c' },
          }),
          scope: 'row',
        },
      ],
      { bound }
    );
    act(() => {
      deliver?.({
        upserts: [{ key: 'r1', index: 0, fields: { id: 'r1', active: true } }],
        patches: [],
        deletes: [],
        moves: [],
        totalRows: 1,
      });
    });
    expect(screen.getByRole('button', { name: 'Active' })).toBeEnabled();
    fireEvent.click(screen.getByRole('button', { name: 'Active' }));
    expect(onDismiss).toHaveBeenCalledTimes(1);
  });
});

describe('showsInRowMenu and the pin model (ADR-0029 §6, slice 2)', () => {
  const rowAction = (pinModel: boolean): ScopedAction => ({
    action: {
      id: 'cancel',
      label: 'Cancel',
      target: { kind: 'builtin', action: 'settings' },
      menuLocation: 'Cancel',
      ...(pinModel ? { pinModel: true } : {}),
    },
    scope: 'row',
  });

  it('=<1.8: a menuLocation row action is hidden from the row menu', () => {
    expect(showsInRowMenu(rowAction(false))).toBe(false);
  });

  it('1.9: it shows — otherwise slice 3 would empty every row context menu', () => {
    // The twin of `toolbarSlot`'s rule, and the one this slice's own proposal missed. §5 requires
    // `menuLocation` on EVERY action from 1.9, including row scope, so leaving this in place would
    // hide every row action the moment the field became mandatory.
    expect(showsInRowMenu(rowAction(true))).toBe(true);
  });

  it('1.9: an unplaced row action keeps its default home, as it always had', () => {
    expect(
      showsInRowMenu({
        action: {
          id: 'plain',
          label: 'Plain',
          target: { kind: 'builtin', action: 'settings' },
          pinModel: true,
        },
        scope: 'row',
      })
    ).toBe(true);
  });
});
