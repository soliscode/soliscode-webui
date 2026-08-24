import { compile, type ExprContext } from '@soliscode/expr';
import { SettingsService } from '@soliscode/settings';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { ActionToolbar, type ScopedAction } from './action-toolbar.js';
import { TogglePendingStore, toggleKey } from './toggle-pending.js';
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
      togglePending={new TogglePendingStore()}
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
        togglePending={new TogglePendingStore()}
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

describe('ActionToolbar — data-backed toggles (ADR-0029 §2, #148 slice 1b-1)', () => {
  const dataToggle = (src = "row.status == 'ACTIVE'"): ScopedAction => ({
    action: {
      id: 'act',
      label: 'Active',
      control: 'toggle',
      icons: { on: 'check', off: 'close' },
      state: { kind: 'when', when: compile(src) },
      target: { kind: 'command', command: 'cmd.setActive' },
      primary: true,
    } as unknown as ActionModel,
    scope: 'view',
  });

  function renderWithSelection(statuses: string[], pending = new TogglePendingStore()) {
    const store = createSelectionStore();
    const invoke = vi.fn();
    render(
      <ActionToolbar
        actions={[dataToggle()]}
        appId="app"
        panelId="panel.x"
        viewId="grid"
        selectionStore={store}
        settingsService={settings()}
        togglePending={pending}
        invoke={invoke}
      />
    );
    act(() => {
      // The store maps each grid row's `fields` (plus the reserved `key`) into `selection.rows`, so
      // the fixture has to be shaped like a grid row, not like the resulting context entry.
      store.set({
        keys: statuses.map((_, i) => `r${String(i)}`),
        rows: statuses.map((status, i) => ({
          key: `r${String(i)}`,
          index: i,
          fields: { status },
        })),
      });
    });
    return { store, invoke };
  }

  it('renders pressed from the DATA, per the selected rows', () => {
    renderWithSelection(['ACTIVE'], new TogglePendingStore());
    expect(screen.getByRole('button', { pressed: true, name: 'Active' })).toBeInTheDocument();
  });

  it('renders unpressed when the selected rows say so', () => {
    renderWithSelection(['DONE'], new TogglePendingStore());
    expect(screen.getByRole('button', { pressed: false, name: 'Active' })).toBeInTheDocument();
  });

  it('DISABLES on a mixed selection rather than picking a side', () => {
    // Determinate-only (ADR-0029 §2): no tri-state, no "turn all on". A click here would mean
    // something the control never showed.
    renderWithSelection(['ACTIVE', 'DONE'], new TogglePendingStore());
    const button = screen.getByRole('button', { name: 'Active' });
    expect(button).toBeDisabled();
    expect(button.hasAttribute('aria-pressed')).toBe(true); // still a toggle, just undecided
  });

  it('shows the OLD state, disabled and aria-busy, while a request is in flight', () => {
    // Pending, never optimistic: an early flip that silently reverts is indistinguishable from
    // success until the revert.
    const pending = new TogglePendingStore();
    pending.begin(toggleKey('act', 'panel.x/grid'), false, true);
    renderWithSelection(['ACTIVE'], pending);
    const button = screen.getByRole('button', { name: 'Active' });
    expect(button.getAttribute('aria-pressed')).toBe('true'); // NOT flipped early
    expect(button).toBeDisabled();
    expect(button.getAttribute('aria-busy')).toBe('true');
  });

  it('stops being pending once the data agrees with what was asked for', () => {
    const pending = new TogglePendingStore();
    pending.begin(toggleKey('act', 'panel.x/grid'), false, true);
    renderWithSelection(['DONE'], pending); // the data now says false — what was requested
    const button = screen.getByRole('button', { name: 'Active' });
    expect(button.getAttribute('aria-pressed')).toBe('false');
    expect(button).not.toBeDisabled();
  });

  it('announces a mixed selection as ARIA `mixed`, not as a plain button', () => {
    // Still a toggle to assistive technology, just undecided — omitting the attribute would announce
    // it as an ordinary disabled button and lose what the control is.
    renderWithSelection(['ACTIVE', 'DONE']);
    expect(screen.getByRole('button', { name: 'Active' }).getAttribute('aria-pressed')).toBe(
      'mixed'
    );
  });
});
