import { compile, type ExprContext } from '@soliscode/expr';
import { SettingsService } from '@soliscode/settings';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { ActionToolbar, type ScopedAction } from './action-toolbar.js';
import type { ActionModel } from './interpreter.js';
import { createSelectionStore, type SelectionStore } from './selection-store.js';
import { TogglePendingStore } from './toggle-pending.js';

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
  opts: {
    store?: SelectionStore;
    invoke?: (action: ActionModel, ctx: ExprContext, choice?: string) => void;
  } = {}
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
    // The third argument is a DROPDOWN's picked value (ADR-0029 §3) and is `undefined` for every
    // other control — asserted rather than elided, so the arity is visible here.
    expect(invoke).toHaveBeenCalledWith(
      action,
      expect.objectContaining({ app: { id: 'app' } }),
      undefined
    );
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
    // TWO arguments here, three from the overflow above: `onInvoke` is by definition the no-value
    // path, while the overflow's seam forwards a dropdown's pick. The asymmetry is real, so the
    // assertions state it rather than being loosened until both pass.
    expect(invoke).toHaveBeenCalledWith(action, expect.objectContaining({ app: { id: 'app' } }));
  });
});

describe('ActionToolbar — dropdown (ADR-0029 §3, slice 1c)', () => {
  const dropdown = (): ActionModel =>
    model({
      id: 'venue',
      label: 'Venue',
      control: 'dropdown',
      choiceValues: ['LSE', 'XETR'],
      target: { kind: 'command', mode: 'form', command: 'cmd.setVenue', param: 'venue' },
    });

  it('renders a PICKER, not a button — a dropdown is a different control', () => {
    // The whole failure this framework keeps producing is a control that publishes and is then not
    // the one declared. A dropdown rendered through the button branch looks identical until used.
    renderToolbar([{ action: dropdown(), scope: 'view' }]);
    expect(screen.queryByRole('button', { name: 'Venue' })).toBeNull();
    expect(screen.getByRole('combobox', { name: 'Venue' })).toBeInTheDocument();
  });

  it('invokes with the PICKED value as the third argument', () => {
    const invoke = vi.fn();
    const action = dropdown();
    renderToolbar([{ action, scope: 'view' }], { invoke });
    fireEvent.mouseDown(screen.getByRole('combobox', { name: 'Venue' }));
    fireEvent.click(screen.getByTitle('XETR'));
    expect(invoke).toHaveBeenCalledWith(
      action,
      expect.objectContaining({ app: { id: 'app' } }),
      'XETR'
    );
  });

  it('shows the label as its placeholder — the affordance says what it does before what it holds', () => {
    renderToolbar([{ action: dropdown(), scope: 'view' }]);
    expect(screen.getByText('Venue')).toBeInTheDocument();
  });
});

describe('ActionToolbar — bound toggle (`state.table`, ADR-0029 §2, slice 1b-2)', () => {
  /** A connection stand-in whose one subscription a test can feed. */
  function fakeConnection() {
    let deliver: ((delta: unknown) => void) | undefined;
    const specs: unknown[] = [];
    const subscribe = vi.fn((spec: unknown) => {
      specs.push(spec);
      const channel: Record<string, unknown> = {
        onSubscribed: () => channel,
        onDelta: (cb: (d: unknown) => void) => {
          deliver = cb;
          return channel;
        },
        onReject: () => channel,
        onStatus: () => channel,
        onResnapshot: () => channel,
        setViewport: () => undefined,
        updateSort: () => undefined,
        updateExpanded: () => undefined,
        updateFilter: () => undefined,
        unsubscribe: () => undefined,
      };
      return channel;
    });
    return {
      runtime: { subscribe } as never,
      specs,
      subscribe,
      push(rows: { key: string; index: number; fields: Record<string, unknown> }[]) {
        act(() => {
          deliver?.({ upserts: rows, patches: [], deletes: [], moves: [], totalRows: rows.length });
        });
      },
    };
  }

  const boundToggle = (): ActionModel =>
    model({
      id: 'active',
      label: 'Active',
      control: 'toggle',
      icons: { on: 'check', off: 'close' },
      state: {
        kind: 'table',
        table: 'orders',
        key: compile('selection.keys'),
        column: 'active',
        keyColumn: 'id',
      },
      target: {
        kind: 'command',
        mode: 'form',
        command: 'cmd.setActive',
        bind: { on: compile('state.next') },
      },
    });

  function renderBound(
    fake: ReturnType<typeof fakeConnection>,
    store = createSelectionStore(),
    over: Partial<ActionModel> = {}
  ) {
    const submit = vi.fn(() => ({
      correlation: 1,
      state: () => ({ phase: 'sent' }) as never,
      onChange: () => () => undefined,
      settled: new Promise<never>(() => undefined),
    }));
    render(
      <ActionToolbar
        actions={[{ action: { ...boundToggle(), ...over }, scope: 'view' }]}
        appId="app"
        panelId="panel.x"
        viewId="grid"
        selectionStore={store}
        settingsService={settings()}
        invoke={vi.fn()}
        bound={{
          connection: fake.runtime,
          pending: new TogglePendingStore(),
          surfaceKey: 'panel.x/grid',
          tracker: () => ({ submit }),
          command: () => ({
            id: 'cmd.setActive',
            title: 'Set',
            params: [{ id: 'on', type: 'bool' }],
            timeoutMs: 5000,
            unknownOutcomeGuidance: 'g',
          }),
          onFailure: vi.fn(),
        }}
      />
    );
    return { store, submit };
  }

  const button = () => screen.getByRole('button', { name: 'Active' });

  it('is UNAVAILABLE when it has nothing to submit through, even while observing', () => {
    // A bound toggle with no tracker can still OBSERVE — its state is true information — but it
    // cannot act, and rendering it enabled makes it a control that answers a click by doing nothing.
    // It is also what keeps every refusal inside the submit path unreachable from a click.
    const fake = fakeConnection();
    const store = createSelectionStore();
    render(
      <ActionToolbar
        actions={[{ action: boundToggle(), scope: 'view' }]}
        appId="app"
        panelId="panel.x"
        viewId="grid"
        selectionStore={store}
        settingsService={settings()}
        invoke={vi.fn()}
        bound={{
          connection: fake.runtime,
          pending: new TogglePendingStore(),
          surfaceKey: 'panel.x/grid',
          tracker: () => null, // no command runtime
          command: () => undefined,
          onFailure: vi.fn(),
        }}
      />
    );
    act(() => {
      store.set({ keys: ['o1'], rows: [{ index: 0, key: 'o1', fields: {} }] });
    });
    fake.push([{ key: 'o1', index: 0, fields: { id: 'o1', active: true } }]);
    expect(button()).toHaveAttribute('aria-pressed', 'true'); // it DOES observe
    expect(button()).toBeDisabled(); // and cannot act
  });

  it('a bound toggle in the OVERFLOW observes too — falling off the strip changes nothing', () => {
    // The overflow is the same surface as the strip beside it. Without the runtime passed through,
    // an action rendered unavailable purely for having been pushed off the end — which looks exactly
    // like a toggle whose data says so.
    const fake = fakeConnection();
    const { store } = renderBound(fake, createSelectionStore(), { primary: false });
    act(() => {
      store.set({ keys: ['o1'], rows: [{ index: 0, key: 'o1', fields: {} }] });
    });
    fireEvent.click(screen.getByRole('button', { name: 'More actions' }));
    fake.push([{ key: 'o1', index: 0, fields: { id: 'o1', active: true } }]);
    const overflowed = screen.getByRole('button', { name: 'Active' });
    expect(overflowed).toHaveAttribute('aria-pressed', 'true');
    expect(overflowed).toBeEnabled();
  });

  it('is UNKNOWN and unavailable with no selection — it opens nothing', () => {
    // No subjects means no question has been asked, and a toggle that cannot say what it is must not
    // accept a click that would mean something it never showed.
    const fake = fakeConnection();
    renderBound(fake);
    expect(button()).toBeDisabled();
    expect(fake.subscribe).not.toHaveBeenCalled();
  });

  it('subscribes on a selection and shows what the DATA says — the reach `state.when` gives up', () => {
    const fake = fakeConnection();
    const { store } = renderBound(fake);
    act(() => {
      store.set({ keys: ['o1'], rows: [{ index: 0, key: 'o1', fields: {} }] });
    });
    expect(fake.subscribe).toHaveBeenCalledTimes(1);
    fake.push([{ key: 'o1', index: 0, fields: { id: 'o1', active: true } }]);
    expect(button()).toHaveAttribute('aria-pressed', 'true');
    expect(button()).toBeEnabled();
  });

  it('follows the data without a selection change — the whole point of observing', () => {
    // `state.when` on a toolbar could not do this: the selection snapshot is pushed on a selection-SET
    // change, never on a data rebind, so the control would show its first reading forever.
    const fake = fakeConnection();
    const { store } = renderBound(fake);
    act(() => {
      store.set({ keys: ['o1'], rows: [{ index: 0, key: 'o1', fields: {} }] });
    });
    fake.push([{ key: 'o1', index: 0, fields: { id: 'o1', active: true } }]);
    expect(button()).toHaveAttribute('aria-pressed', 'true');
    fake.push([{ key: 'o1', index: 0, fields: { id: 'o1', active: false } }]);
    expect(button()).toHaveAttribute('aria-pressed', 'false');
  });

  it('is unavailable while its subjects DISAGREE — determinate only, no third glyph', () => {
    const fake = fakeConnection();
    const { store } = renderBound(fake);
    act(() => {
      store.set({
        keys: ['o1', 'o2'],
        rows: [
          { index: 0, key: 'o1', fields: {} },
          { index: 1, key: 'o2', fields: {} },
        ],
      });
    });
    fake.push([
      { key: 'o1', index: 0, fields: { id: 'o1', active: true } },
      { key: 'o2', index: 1, fields: { id: 'o2', active: false } },
    ]);
    expect(button()).toBeDisabled();
    expect(button()).not.toHaveAttribute('aria-pressed', 'true');
  });

  it('submits a SET and goes pending, showing the OLD state', () => {
    const fake = fakeConnection();
    const { store, submit } = renderBound(fake);
    act(() => {
      store.set({ keys: ['o1'], rows: [{ index: 0, key: 'o1', fields: {} }] });
    });
    fake.push([{ key: 'o1', index: 0, fields: { id: 'o1', active: true } }]);
    act(() => {
      fireEvent.click(button());
    });
    expect(submit).toHaveBeenCalledWith(
      'cmd.setActive',
      { on: { t: 'bool', v: false } },
      { timeoutMs: 5000 }
    );
    expect(button()).toHaveAttribute('aria-pressed', 'true'); // never an optimistic flip
    expect(button()).toHaveAttribute('aria-busy', 'true');
  });
});
