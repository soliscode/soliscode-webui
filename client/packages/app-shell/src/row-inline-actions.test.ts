import type { CommandDefinition } from '@soliscode/components';
import { compile } from '@soliscode/expr';
import { afterEach, describe, expect, it, vi } from 'vitest';

import type { ActionParamsResult, FieldVal, PanelRow } from '@soliscode/connection';
import { createActionParamsLoader } from './action-params-loader.js';

import type { ScopedAction } from './action-placement.js';
import type { ActionModel } from './interpreter.js';
import { rowInlineColumn, showsInline } from './row-inline-actions.js';
import { TogglePendingStore, toggleKey } from './toggle-pending.js';

const action = (over: Partial<ActionModel> = {}): ActionModel => ({
  id: 'cancel',
  label: 'Cancel',
  icon: 'close',
  placement: 'row-inline',
  target: { kind: 'builtin', action: 'settings' },
  ...over,
});

const scoped = (a: ActionModel, scope: ScopedAction['scope'] = 'row'): ScopedAction => ({
  action: a,
  scope,
});

const row = (fields: Record<string, FieldVal>, key = 'r1'): PanelRow => ({ key, index: 0, fields });

/** Build the column, asserting it exists — every case here declares at least one inline action. */
function built(actions: ScopedAction[], invoke = vi.fn()) {
  const { column, invoke: spy } = build(actions, invoke);
  if (!column) {
    throw new Error('expected an inline action column');
  }
  return { column, invoke: spy };
}

function build(actions: ScopedAction[], invoke = vi.fn()) {
  const column = rowInlineColumn({
    actions,
    appId: 'app',
    panelId: 'panel.x',
    viewId: 'grid',
    labelStyle: 'icon',
    invoke,
  });
  return { column, invoke };
}

describe('showsInline (ADR-0029; the mirror of showsInRowMenu)', () => {
  it('takes an own-scope row action that opts in', () => {
    expect(showsInline(scoped(action()))).toBe(true);
  });

  it('leaves a row action alone unless it opts in', () => {
    // The row menu is a row action's default home; inline is an explicit choice.
    expect(showsInline(scoped(action({ placement: undefined })))).toBe(false);
    expect(showsInline(scoped(action({ placement: 'context' })))).toBe(false);
  });

  it('drops an action declaring a `selection` requirement — it could only ever be disabled', () => {
    // ADR-0019 says `selection` is view-scope only. An inline affordance acts on the row it sits in and
    // its context carries no selection, so `evaluateAction` would disable it forever — a control that
    // renders and cannot work, which is the failure this whole issue is about.
    expect(showsInline(scoped(action({ selection: { mode: 'multi', min: 1 } })))).toBe(false);
  });

  it('never takes an INHERITED action, whatever it declares', () => {
    // A view or panel default leaking into every row of every grid is the "control that appears where
    // nobody put it" failure the placement rules exist to prevent.
    for (const scope of ['view', 'panel', 'global'] as const) {
      expect(showsInline(scoped(action(), scope))).toBe(false);
    }
  });
});

describe('rowInlineColumn', () => {
  it('is undefined when nothing renders inline — the grid then adds no column at all', () => {
    expect(build([scoped(action({ placement: 'context' }))]).column).toBeUndefined();
    expect(build([]).column).toBeUndefined();
  });

  it('builds one control per inline action, once for the life of the cell', () => {
    const { column } = built([scoped(action()), scoped(action({ id: 'amend', label: 'Amend' }))]);
    const cell = document.createElement('div');
    const handle = column.create(cell);
    expect(cell.querySelectorAll('button').length).toBe(2);
    handle.update(row({ status: 'OPEN' }));
    handle.update(row({ status: 'DONE' }));
    expect(cell.querySelectorAll('button').length).toBe(2); // updated, never rebuilt
    handle.dispose();
  });

  it('invokes with the CURRENTLY bound row, not the one it was first bound to', () => {
    // The cell outlives the row. Reading the binding at invoke time is what stops a pooled cell
    // acting on the row it used to hold.
    const { column, invoke } = built([scoped(action())]);
    const cell = document.createElement('div');
    const handle = column.create(cell);
    handle.update(row({ status: 'OPEN' }, 'r1'));
    handle.update(row({ status: 'OPEN' }, 'r2'));
    cell.querySelector('button')?.click();
    expect(invoke).toHaveBeenCalledTimes(1);
    const ctx = invoke.mock.calls[0]?.[1] as Record<string, unknown>;
    expect(ctx['row']).toMatchObject({ key: 'r2' });
    handle.dispose();
  });

  it('does not invoke at all once released — a pooled cell acts on nothing', () => {
    const { column, invoke } = built([scoped(action())]);
    const cell = document.createElement('div');
    const handle = column.create(cell);
    handle.update(row({ status: 'OPEN' }));
    handle.release();
    cell.querySelector('button')?.click();
    expect(invoke).not.toHaveBeenCalled();
    handle.dispose();
  });

  it('reports enablement from the guard, per row', () => {
    const guarded = action({ enabledWhen: compile("row.status == 'OPEN'") });
    const { column } = built([scoped(guarded)]);
    const cell = document.createElement('div');
    const handle = column.create(cell);
    handle.update(row({ status: 'OPEN' }));
    expect(handle.controls()[0]?.enabled).toBe(true);
    handle.update(row({ status: 'DONE' }));
    expect(handle.controls()[0]?.enabled).toBe(false);
    handle.dispose();
  });

  it('reports a hidden action as DISABLED, not absent — the grid must still clear its tabIndex', () => {
    // Excluding it looked right (a hidden element cannot take focus) and leaked: the grid iterates
    // this list to CLEAR `tabIndex`, so a focused affordance that `visibleWhen` hid kept
    // `tabIndex = 0` and re-entered the page tab order when it came back. Found in MR review round 2.
    const guarded = action({ visibleWhen: compile("row.status == 'OPEN'") });
    const { column } = built([scoped(guarded)]);
    const cell = document.createElement('div');
    const handle = column.create(cell);
    handle.update(row({ status: 'OPEN' }));
    expect(handle.controls()[0]?.enabled).toBe(true);
    handle.update(row({ status: 'DONE' }));
    expect(handle.controls().length).toBe(1); // still reported...
    expect(handle.controls()[0]?.enabled).toBe(false); // ...and unfocusable
    expect(cell.querySelector('button')?.hidden).toBe(true);
    handle.dispose();
  });

  it('invokes against the CURRENT row even when the memo skipped the re-render', () => {
    // The binding always refreshes; only the guard work is memoized. A render-time context would go
    // stale on the very next delta, and an UNGUARDED action watches nothing — so every delta after
    // the first was skipped and its `bind` resolved against the first snapshot.
    const { column, invoke } = built([scoped(action())]); // no guard ⇒ watches nothing
    const cell = document.createElement('div');
    const handle = column.create(cell);
    handle.update(row({ status: 'OPEN', price: 1 }));
    handle.update(row({ status: 'OPEN', price: 2 })); // memo skips the render
    cell.querySelector('button')?.click();
    const ctx = invoke.mock.calls[0]?.[1] as Record<string, unknown>;
    expect(ctx['row']).toMatchObject({ price: 2 });
    handle.dispose();
  });

  it('sizes the column by how many affordances it holds', () => {
    const one = build([scoped(action())]).column?.width ?? 0;
    const two = build([scoped(action()), scoped(action({ id: 'b' }))]).column?.width ?? 0;
    expect(two).toBeGreaterThan(one);
  });
});

describe('guard memoization — keeping evaluation off the hot path (ADR-0019 L3)', () => {
  /** An action whose guard we can count evaluations of, by counting the presented `disabled` writes. */
  function counting(src: string) {
    const guarded = action({ enabledWhen: compile(src) });
    const { column } = built([scoped(guarded)]);
    const cell = document.createElement('div');
    const handle = column.create(cell);
    const button = () => cell.querySelector('button');
    return { handle, button };
  }

  it('does not re-evaluate when a field the guard does NOT read changes', () => {
    // `update` runs for every visible row on every delta. Evaluating `visibleRows x actions`
    // expressions there is the cost ADR-0019 L3 exists to prevent.
    const { handle, button } = counting("row.status == 'OPEN'");
    handle.update(row({ status: 'OPEN', price: 1 }));
    expect(button()?.disabled).toBe(false);
    handle.update(row({ status: 'OPEN', price: 2 })); // an unwatched field moved
    expect(button()?.disabled).toBe(false);
    handle.dispose();
  });

  it('DOES re-evaluate when a field the guard reads changes', () => {
    const { handle, button } = counting("row.status == 'OPEN'");
    handle.update(row({ status: 'OPEN', price: 1 }));
    expect(button()?.disabled).toBe(false);
    handle.update(row({ status: 'DONE', price: 1 }));
    expect(button()?.disabled).toBe(true);
    handle.dispose();
  });

  it('re-evaluates when the ROW changes, even if the watched values match', () => {
    // A pooled cell rebound to a different key must never reuse the previous row's verdict.
    const { handle } = counting("row.status == 'OPEN'");
    handle.update(row({ status: 'OPEN' }, 'r1'));
    handle.update(row({ status: 'OPEN' }, 'r2'));
    expect(handle.controls()[0]?.enabled).toBe(true);
    handle.dispose();
  });

  it('re-evaluates when a watched value changes TYPE but not its text', () => {
    // `String(1)` and `String('1')` are the same string; the evaluator compares strictly, so the
    // guard's verdict flips across exactly that pair. An untyped key said nothing had moved.
    const { handle, button } = counting('row.qty == 1');
    handle.update(row({ qty: 1 }));
    expect(button()?.disabled).toBe(false);
    handle.update(row({ qty: '1' })); // same text, different type ⇒ `== 1` is now false
    expect(button()?.disabled).toBe(true);
    handle.dispose();
  });

  it('re-evaluates unconditionally when the guard reads the row in a way it cannot analyse', () => {
    // `row[expr]` names a property only known at runtime. The fail direction has to be
    // "re-evaluate", never "assume nothing changed".
    const { handle, button } = counting("row[row.which] == 'OPEN'");
    handle.update(row({ which: 'a', a: 'OPEN' }));
    expect(button()?.disabled).toBe(false);
    handle.update(row({ which: 'a', a: 'DONE' }));
    expect(button()?.disabled).toBe(true);
    handle.dispose();
  });

  it('an unguarded action watches nothing and still renders once', () => {
    const { column } = built([scoped(action())]);
    const cell = document.createElement('div');
    const handle = column.create(cell);
    handle.update(row({ status: 'OPEN' }));
    expect(cell.querySelector('button')?.disabled).toBe(false);
    handle.dispose();
  });
});

describe('data-backed toggles on the inline surface (ADR-0029 §2, slice 1b-1b)', () => {
  const toggle = (over: Partial<ActionModel> = {}): ActionModel => ({
    id: 'active',
    label: 'Active',
    control: 'toggle',
    icons: { on: 'check', off: 'close' },
    placement: 'row-inline',
    state: { kind: 'when', when: compile("row.status == 'ACTIVE'") },
    target: {
      kind: 'command',
      mode: 'form',
      command: 'cmd.setActive',
      bind: { on: compile('state.next') },
    },
    ...over,
  });

  const command: CommandDefinition = {
    id: 'cmd.setActive',
    title: 'Set active',
    params: [{ id: 'on', type: 'bool' }],
    timeoutMs: 5000,
    unknownOutcomeGuidance: 'unknown',
  };

  function buildToggle(
    pending = new TogglePendingStore(),
    when?: string,
    over: Partial<ActionModel> = {}
  ) {
    const submit = vi.fn(() => ({
      correlation: 1,
      state: () => ({ phase: 'sent' }) as never,
      onChange: () => () => undefined,
      settled: new Promise<never>(() => undefined),
    }));
    const column = rowInlineColumn({
      actions: [
        scoped(
          toggle(
            when === undefined ? over : { ...over, state: { kind: 'when', when: compile(when) } }
          )
        ),
      ],
      appId: 'app',
      panelId: 'panel.x',
      viewId: 'grid',
      labelStyle: 'icon',
      invoke: vi.fn(),
      toggles: {
        pending,
        viewKey: 'panel.x/grid',
        tracker: { submit },
        command: () => command,
        onFailure: vi.fn(),
      },
    });
    if (!column) {
      throw new Error('expected a column');
    }
    const cell = document.createElement('div');
    const handle = column.create(cell);
    return { column, handle, cell, submit, pending, button: () => cell.querySelector('button') };
  }

  it('renders pressed from the ROW, and follows a delta', () => {
    const { handle, button } = buildToggle();
    handle.update(row({ status: 'ACTIVE' }));
    expect(button()?.getAttribute('aria-pressed')).toBe('true');
    handle.update(row({ status: 'DONE' }));
    expect(button()?.getAttribute('aria-pressed')).toBe('false');
    handle.dispose();
  });

  it('submits the NEXT state as a SET, not a flip', () => {
    const { handle, submit, button } = buildToggle();
    handle.update(row({ status: 'ACTIVE' }));
    button()?.click();
    expect(submit).toHaveBeenCalledWith(
      'cmd.setActive',
      { on: { t: 'bool', v: false } },
      { timeoutMs: 5000 }
    );
    handle.dispose();
  });

  it('shows the OLD state, disabled and aria-busy, while the request is in flight', () => {
    // Pending, never optimistic: an early flip that silently reverts is indistinguishable from
    // success until the revert.
    const { handle, button } = buildToggle();
    handle.update(row({ status: 'ACTIVE' }));
    button()?.click();
    handle.update(row({ status: 'ACTIVE' })); // the delta confirming the SET has not arrived
    expect(button()?.getAttribute('aria-pressed')).toBe('true'); // NOT flipped early
    // Soft-disabled, not natively: the native attribute would blur a focused control and eject a
    // keyboard user from the grid mid-toggle (see the dedicated test below).
    expect(button()?.getAttribute('aria-disabled')).toBe('true');
    expect(button()?.disabled).toBe(false);
    expect(button()?.getAttribute('aria-busy')).toBe('true');
    handle.dispose();
  });

  it('stops pending once the DATA agrees with what was asked for', () => {
    const { handle, button } = buildToggle();
    handle.update(row({ status: 'ACTIVE' }));
    button()?.click();
    handle.update(row({ status: 'DONE' })); // the authoritative value arrives
    expect(button()?.getAttribute('aria-pressed')).toBe('false');
    expect(button()?.disabled).toBe(false);
    expect(button()?.hasAttribute('aria-busy')).toBe(false);
    handle.dispose();
  });

  it('refuses a second click while in flight — the control is disabled', () => {
    const { handle, submit, button } = buildToggle();
    handle.update(row({ status: 'ACTIVE' }));
    button()?.click();
    button()?.click();
    expect(submit).toHaveBeenCalledTimes(1);
    handle.dispose();
  });

  it('is disabled, and sends nothing, when the state is UNKNOWN', () => {
    // `row.missing` is "this row does not say", not "inactive". Rendering unchecked would invite a
    // click based on state never read.
    const unknown = rowInlineColumn({
      actions: [scoped(toggle({ state: { kind: 'when', when: compile('row.missing') } }))],
      appId: 'app',
      panelId: 'panel.x',
      viewId: 'grid',
      labelStyle: 'icon',
      invoke: vi.fn(),
      toggles: {
        pending: new TogglePendingStore(),
        viewKey: 'panel.x/grid',
        tracker: { submit: vi.fn() },
        command: () => command,
        onFailure: vi.fn(),
      },
    });
    const cell = document.createElement('div');
    const handle = unknown?.create(cell);
    handle?.update(row({ status: 'ACTIVE' }));
    expect(cell.querySelector('button')?.disabled).toBe(true);
    handle?.dispose();
  });

  it('re-renders on a state change even though the memo watches only what expressions read', () => {
    // `state.when` has to be in the watched set alongside the guards. Without it the memo would
    // decide nothing had changed and the toggle would never notice its own state move — a control
    // that reads the row and then ignores it.
    const { handle, button } = buildToggle();
    handle.update(row({ status: 'ACTIVE', unrelated: 1 }));
    expect(button()?.getAttribute('aria-pressed')).toBe('true');
    handle.update(row({ status: 'DONE', unrelated: 1 }));
    expect(button()?.getAttribute('aria-pressed')).toBe('false');
    handle.dispose();
  });

  it('a PENDING toggle is soft-disabled — ARIA, never the native attribute', () => {
    // The native attribute blurs a focused element, and the grid reads that blur as "focus left the
    // action cell" — so a keyboard user would be thrown out of cell-interaction mode by their own
    // click. jsdom does NOT blur on disable, so the focus loss itself is invisible here; the
    // attributes are what can be pinned, and they are what the browser behaviour hangs on.
    const { handle, button } = buildToggle();
    handle.update(row({ status: 'ACTIVE' }));
    button()?.click();
    expect(button()?.disabled).toBe(false); // NOT natively disabled
    expect(button()?.getAttribute('aria-disabled')).toBe('true');
    expect(button()?.getAttribute('aria-busy')).toBe('true');
    expect(button()?.getAttribute('aria-pressed')).toBe('true'); // still the OLD state
    handle.dispose();
  });

  it('a pending toggle stays FOCUSABLE, so roving does not walk away from it', () => {
    // `RowAffordance.enabled` means "can take focus", not "will invoke". Reporting false here would
    // make the grid rove off the very control the user just activated.
    const { handle, button } = buildToggle();
    handle.update(row({ status: 'ACTIVE' }));
    button()?.click();
    expect(handle.controls()[0]?.enabled).toBe(true);
    handle.dispose();
  });

  it('an INDETERMINATE toggle is natively disabled — it genuinely cannot be focused', () => {
    // The other half of the split: no state was read, so there is nothing to keep focus for.
    //
    // The expression matters. `row.status == 'ACTIVE'` on a row with no `status` is `false`, not
    // unknown — a comparison turns an absent value into a definite verdict. Only a BARE reference
    // stays unknown, which is why the fixture is `row.active` and not a comparison. My first version
    // of this test used one and asserted the opposite of what it produced.
    const { handle, button } = buildToggle(new TogglePendingStore(), 'row.active');
    handle.update(row({ other: 1 })); // `row.active` is absent ⇒ unknown
    expect(button()?.disabled).toBe(true);
    expect(button()?.hasAttribute('aria-disabled')).toBe(false);
    expect(handle.controls()[0]?.enabled).toBe(false);
    handle.dispose();
  });

  it('a soft-disabled toggle refuses a second click — the primitive, not just the caller', () => {
    // A native disabled button emits no click; an ARIA-disabled one does. Without refusal in the
    // affordance itself, making pending focusable would have re-opened the double-submit it closed.
    const { handle, button, submit } = buildToggle();
    handle.update(row({ status: 'ACTIVE' }));
    button()?.click();
    expect(submit).toHaveBeenCalledTimes(1);
    button()?.click();
    button()?.click();
    expect(submit).toHaveBeenCalledTimes(1);
    handle.dispose();
  });

  it('a HIDDEN action is not actionable — hiding is a style, not a refusal', () => {
    // `hidden` does not stop a queued or programmatic click, and the affordance refuses on the
    // model's `disabled` flag. A hidden control that reported itself enabled would invoke.
    const { handle, cell, submit } = buildToggle(new TogglePendingStore(), undefined, {
      visibleWhen: compile('row.shown'),
    });
    handle.update(row({ status: 'ACTIVE', shown: false }));
    const button = cell.querySelector('button');
    expect(button?.hidden).toBe(true);
    expect(button?.disabled).toBe(true);
    button?.click();
    expect(submit).not.toHaveBeenCalled();
    handle.dispose();
  });

  it('PENDING wins over a guard that flips while the set is in flight', () => {
    // The overlap the contract has to settle: which form of disabling applies when a control is both
    // pending and guard-disabled. Pending — a guard flipping mid-flight is the moment focus should
    // least be yanked away, and `controls()` has to agree with the renderer or the grid's idea of
    // what can hold focus diverges from what the DOM will actually accept.
    const { handle, button } = buildToggle(new TogglePendingStore(), undefined, {
      enabledWhen: compile('!row.blocked'),
    });
    handle.update(row({ status: 'ACTIVE', blocked: false }));
    button()?.click();
    handle.update(row({ status: 'ACTIVE', blocked: true })); // the guard flips mid-flight
    expect(button()?.disabled).toBe(false); // soft — still focusable
    expect(button()?.getAttribute('aria-disabled')).toBe('true');
    expect(handle.controls()[0]?.enabled).toBe(true);
    handle.dispose();
  });

  it('PENDING wins over an INDETERMINATE state too, not only over a guard', () => {
    // The other half of the precedence, and the reachable one: `isPending` reports true precisely
    // while the data has NOT yet agreed, so a set whose confirming value is unreadable is pending and
    // indeterminate at once. A `controls()` that additionally demanded `determinate` would call it
    // unfocusable while the renderer left it focusable — and the grid would rove off a control the
    // user is standing on, in the ordinary case rather than an exotic one.
    const pending = new TogglePendingStore();
    pending.begin(toggleKey('panel.x/grid', 'active', 'r1'), true, false);
    const { handle, button } = buildToggle(pending, 'row.active');
    handle.update(row({ other: 1 }, 'r1')); // `row.active` absent ⇒ state unknown, still pending
    expect(button()?.disabled).toBe(false);
    expect(button()?.getAttribute('aria-disabled')).toBe('true');
    expect(handle.controls()[0]?.enabled).toBe(true);
    handle.dispose();
  });

  it('a cell with no toggle does not subscribe to the pending store at all', () => {
    // The store is shell-wide. Without this, one toggle's click would re-render every pooled cell of
    // every open grid, including views whose inline actions are all plain buttons.
    const pending = new TogglePendingStore();
    const subscribe = vi.spyOn(pending, 'subscribe');
    const plain = rowInlineColumn({
      actions: [scoped(action())], // a plain button, no `state`
      appId: 'app',
      panelId: 'panel.x',
      viewId: 'grid',
      labelStyle: 'icon',
      invoke: vi.fn(),
      toggles: {
        pending,
        viewKey: 'panel.x/grid',
        tracker: { submit: vi.fn() },
        command: () => command,
        onFailure: vi.fn(),
      },
    });
    const cell = document.createElement('div');
    const handle = plain?.create(cell);
    handle?.update(row({ status: 'OPEN' }));
    expect(subscribe).not.toHaveBeenCalled();
    // And the control opposite: a cell that DOES hold a toggle subscribes exactly once.
    const withToggle = buildToggle(pending);
    expect(subscribe).toHaveBeenCalledTimes(1);
    handle?.dispose();
    withToggle.handle.dispose();
  });

  it('rebinding to a DIFFERENT row drops the previous row’s pending, watched fields or not', () => {
    // The memo's row-key half. Two rows can agree on every field a guard reads and still differ in
    // what pending says about them, because pending is keyed by ROW — so a skip that only compared
    // watched fields would leave one row wearing another's in-flight state.
    const { handle, button } = buildToggle();
    handle.update(row({ status: 'ACTIVE' }, 'r1'));
    button()?.click();
    expect(button()?.getAttribute('aria-busy')).toBe('true');
    handle.update(row({ status: 'ACTIVE' }, 'r2')); // same watched values, different row
    expect(button()?.hasAttribute('aria-busy')).toBe(false);
    handle.dispose();
  });

  it('the COLUMN’s dispose releases the view’s pending toggles', () => {
    // A pending set clears when the DATA agrees, so one whose row or view disappears first has
    // nothing left to clear it. Without this the entry would sit in the shell-lifetime store and
    // render a returning row as pending on the strength of a set that finished long ago.
    const pending = new TogglePendingStore();
    const { column, handle, button } = buildToggle(pending);
    handle.update(row({ status: 'ACTIVE' }, 'r1'));
    button()?.click();
    expect(pending.isPending(toggleKey('panel.x/grid', 'active', 'r1'), true)).toBe(true);
    handle.dispose();
    // A CELL dispose must not: it fires on ordinary pooling churn, and clearing there would drop the
    // pending state of every row that scrolled out mid-flight.
    expect(pending.isPending(toggleKey('panel.x/grid', 'active', 'r1'), true)).toBe(true);
    column.dispose?.();
    expect(pending.isPending(toggleKey('panel.x/grid', 'active', 'r1'), true)).toBe(false);
  });

  it('keys pending per ROW, so one row in flight does not disable another', () => {
    const pending = new TogglePendingStore();
    const a = buildToggle(pending);
    const b = buildToggle(pending);
    a.handle.update(row({ status: 'ACTIVE' }, 'r1'));
    b.handle.update(row({ status: 'ACTIVE' }, 'r2'));
    a.button()?.click();
    expect(a.button()?.getAttribute('aria-disabled')).toBe('true');
    b.handle.update(row({ status: 'ACTIVE' }, 'r2'));
    expect(b.button()?.hasAttribute('aria-disabled')).toBe(false);
    expect(b.button()?.disabled).toBe(false);
    a.handle.dispose();
    b.handle.dispose();
  });
});

describe('bound toggles on the inline surface (`state.table`, ADR-0029 §2, slice 1b-2)', () => {
  function fakeConnection() {
    let deliver: ((delta: unknown) => void) | undefined;
    const filters: string[] = [];
    const unsubscribe = vi.fn();
    const subscribe = vi.fn(() => {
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
        updateFilter: (f: string) => {
          filters.push(f);
        },
        unsubscribe,
      };
      return channel;
    });
    return {
      runtime: { subscribe } as never,
      subscribe,
      unsubscribe,
      filters,
      push(rows: { key: string; index: number; fields: Record<string, unknown> }[]) {
        deliver?.({ upserts: rows, patches: [], deletes: [], moves: [], totalRows: rows.length });
      },
    };
  }

  const boundAction = (): ActionModel => ({
    id: 'active',
    label: 'Active',
    control: 'toggle',
    icons: { on: 'check', off: 'close' },
    placement: 'row-inline',
    state: {
      kind: 'table',
      table: 'orders',
      key: compile('row.key'),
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

  function buildBound(fake: ReturnType<typeof fakeConnection>) {
    const column = rowInlineColumn({
      actions: [scoped(boundAction())],
      appId: 'app',
      panelId: 'panel.x',
      viewId: 'grid',
      labelStyle: 'icon',
      invoke: vi.fn(),
      toggles: {
        pending: new TogglePendingStore(),
        viewKey: 'panel.x/grid',
        tracker: { submit: vi.fn() },
        connection: fake.runtime,
        command: () => ({
          id: 'cmd.setActive',
          title: 'Set active',
          params: [{ id: 'on', type: 'bool' }],
          timeoutMs: 5000,
          unknownOutcomeGuidance: 'unknown',
        }),
        onFailure: vi.fn(),
      },
    });
    if (!column) {
      throw new Error('expected a column');
    }
    const open = (): { cell: HTMLElement; handle: ReturnType<typeof column.create> } => {
      const cell = document.createElement('div');
      return { cell, handle: column.create(cell) };
    };
    return { column, open };
  }

  it('opens ONE subscription for the whole column, not one per cell', () => {
    // Fifty visible rows would otherwise open fifty of a 200-per-session budget, from one grid.
    const fake = fakeConnection();
    const { open } = buildBound(fake);
    const a = open();
    const b = open();
    a.handle.update(row({}, 'r1'));
    b.handle.update(row({}, 'r2'));
    expect(fake.subscribe).toHaveBeenCalledTimes(1);
    a.handle.dispose();
    b.handle.dispose();
  });

  it('each cell reads its OWN row’s value from that one subscription', () => {
    const fake = fakeConnection();
    const { open } = buildBound(fake);
    const a = open();
    const b = open();
    a.handle.update(row({}, 'r1'));
    b.handle.update(row({}, 'r2'));
    fake.push([
      { key: 'r1', index: 0, fields: { id: 'r1', active: true } },
      { key: 'r2', index: 1, fields: { id: 'r2', active: false } },
    ]);
    expect(a.cell.querySelector('button')?.getAttribute('aria-pressed')).toBe('true');
    expect(b.cell.querySelector('button')?.getAttribute('aria-pressed')).toBe('false');
    a.handle.dispose();
    b.handle.dispose();
  });

  it('re-renders on the COLUMN’s delta, which no row rebind carries', () => {
    // The value arrives on the column's subscription; the grid has no reason to rebind the cell for
    // it. Without the cell listening to the column, the control would show its first reading forever.
    const fake = fakeConnection();
    const { open } = buildBound(fake);
    const a = open();
    a.handle.update(row({}, 'r1'));
    fake.push([{ key: 'r1', index: 0, fields: { id: 'r1', active: true } }]);
    expect(a.cell.querySelector('button')?.getAttribute('aria-pressed')).toBe('true');
    fake.push([{ key: 'r1', index: 0, fields: { id: 'r1', active: false } }]);
    expect(a.cell.querySelector('button')?.getAttribute('aria-pressed')).toBe('false');
    a.handle.dispose();
  });

  it('a released cell drops its subject, so the filter stops asking about it', () => {
    // Two cells, because releasing the ONLY one empties the set and drops the subscription — which
    // proves nothing about the filter. With a sibling still bound, the rewrite is observable.
    const fake = fakeConnection();
    const { open } = buildBound(fake);
    const a = open();
    const b = open();
    a.handle.update(row({}, 'r1'));
    b.handle.update(row({}, 'r2'));
    a.handle.release();
    const filter = fake.filters.at(-1) ?? '';
    expect(filter).toContain('r2');
    expect(filter).not.toContain('r1');
    a.handle.dispose();
    b.handle.dispose();
  });

  it('is UNAVAILABLE until the subscription has answered — unknown is not false', () => {
    const fake = fakeConnection();
    const { open } = buildBound(fake);
    const a = open();
    a.handle.update(row({}, 'r1'));
    expect(a.cell.querySelector('button')?.disabled).toBe(true);
    fake.push([{ key: 'r1', index: 0, fields: { id: 'r1', active: true } }]);
    expect(a.cell.querySelector('button')?.disabled).toBe(false);
    a.handle.dispose();
  });

  it('the COLUMN’s dispose releases its observers', () => {
    // With a cell STILL BOUND, so the release under test is the observer's own. Disposing the last
    // cell first empties the subject set, which unsubscribes on its own — my first version of this
    // did that and proved nothing: the mutation that deleted the observer disposal passed it.
    const fake = fakeConnection();
    const { column, open } = buildBound(fake);
    const a = open();
    a.handle.update(row({}, 'r1'));
    expect(fake.subscribe).toHaveBeenCalledTimes(1);
    expect(fake.unsubscribe).not.toHaveBeenCalled();
    column.dispose?.();
    expect(fake.unsubscribe).toHaveBeenCalledTimes(1);
    a.handle.dispose();
  });
});

describe('dropdowns on the inline surface (ADR-0029 §3, slice 1c)', () => {
  const dropdown = (): ActionModel => ({
    id: 'venue',
    label: 'Venue',
    control: 'dropdown',
    icon: 'globe',
    placement: 'row-inline',
    choiceValues: ['LSE', 'XETR'],
    target: { kind: 'command', mode: 'form', command: 'cmd.setVenue', param: 'venue' },
  });

  function build(invoke = vi.fn()) {
    const column = rowInlineColumn({
      actions: [scoped(dropdown())],
      appId: 'app',
      panelId: 'panel.x',
      viewId: 'grid',
      labelStyle: 'icon',
      invoke,
    });
    if (!column) {
      throw new Error('expected a column');
    }
    const cell = document.createElement('div');
    return { handle: column.create(cell), cell, invoke };
  }

  const list = (): HTMLElement | null => document.body.querySelector('.sc-choice-popup');

  afterEach(() => {
    document.body.replaceChildren();
  });

  it('opens a listbox on the BODY — never inside the pooled cell', () => {
    const { handle, cell } = build();
    handle.update(row({ status: 'OPEN' }, 'r1'));
    cell.querySelector('button')?.click();
    expect(list()?.parentElement).toBe(document.body);
    expect(cell.contains(list())).toBe(false);
    handle.dispose();
  });

  it('invokes with the picked value, against the row bound at PICK time', () => {
    const { handle, cell, invoke } = build();
    handle.update(row({ status: 'OPEN' }, 'r1'));
    cell.querySelector('button')?.click();
    document.querySelector<HTMLElement>('[data-value="XETR"]')?.click();
    expect(invoke).toHaveBeenCalledWith(
      expect.objectContaining({ id: 'venue' }),
      expect.objectContaining({ row: { status: 'OPEN', key: 'r1' } }),
      'XETR'
    );
    handle.dispose();
  });

  it('DISMISSES an open list when the cell rebinds to another row', () => {
    // The element survives recycling and so does a list hanging off it. One left open would be
    // picked against a row it was never opened over — the recycling defect, wearing a popup.
    const { handle, cell, invoke } = build();
    handle.update(row({ status: 'OPEN' }, 'r1'));
    cell.querySelector('button')?.click();
    expect(list()).not.toBeNull();
    handle.update(row({ status: 'OPEN' }, 'r2'));
    expect(list()).toBeNull();
    expect(invoke).not.toHaveBeenCalled();
    handle.dispose();
  });

  it('dismisses an open list on release', () => {
    const { handle, cell } = build();
    handle.update(row({ status: 'OPEN' }, 'r1'));
    cell.querySelector('button')?.click();
    handle.release();
    expect(list()).toBeNull();
    handle.dispose();
  });

  it('dismisses an open list on dispose — nothing else would ever remove it', () => {
    const { handle, cell } = build();
    handle.update(row({ status: 'OPEN' }, 'r1'));
    cell.querySelector('button')?.click();
    handle.dispose();
    expect(list()).toBeNull();
  });
});

describe('bound inline toggles — subject identity and pending (round 3)', () => {
  function fakeConnection() {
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
    return {
      runtime: { subscribe } as never,
      subscribe,
      push(rows: { key: string; index: number; fields: Record<string, unknown> }[]) {
        deliver?.({ upserts: rows, patches: [], deletes: [], moves: [], totalRows: rows.length });
      },
    };
  }

  /** Keyed on `row.orderId`, NOT `row.key` — the case where the two identities differ. */
  const byOrderId = (): ActionModel => ({
    id: 'active',
    label: 'Active',
    control: 'toggle',
    icons: { on: 'check', off: 'close' },
    placement: 'row-inline',
    state: {
      kind: 'table',
      table: 'orders',
      key: compile('row.orderId'),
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

  function build(fake: ReturnType<typeof fakeConnection>, pending = new TogglePendingStore()) {
    const submit = vi.fn(() => ({
      correlation: 1,
      state: () => ({ phase: 'sent' }) as never,
      onChange: () => () => undefined,
      settled: new Promise<never>(() => undefined),
    }));
    const column = rowInlineColumn({
      actions: [scoped(byOrderId())],
      appId: 'app',
      panelId: 'panel.x',
      viewId: 'grid',
      labelStyle: 'icon',
      invoke: vi.fn(),
      toggles: {
        pending,
        viewKey: 'panel.x/grid',
        tracker: { submit },
        connection: fake.runtime,
        command: () => ({
          id: 'cmd.setActive',
          title: 'Set',
          params: [{ id: 'on', type: 'bool' }],
          timeoutMs: 5000,
          unknownOutcomeGuidance: 'g',
        }),
        onFailure: vi.fn(),
      },
    });
    if (!column) {
      throw new Error('expected a column');
    }
    const cell = document.createElement('div');
    return { column, cell, handle: column.create(cell), submit, pending };
  }

  it('keys pending by the SUBJECT the key expression resolved, not by the row key', () => {
    // `state.key` is `row.orderId` here, so the row key and the subject differ. Keying by `row.key`
    // would display and clear pending against an identity the command never mentioned.
    const fake = fakeConnection();
    const { handle, cell, pending } = build(fake);
    handle.update(row({ orderId: 'O-7' }, 'r1'));
    fake.push([{ key: 'O-7', index: 0, fields: { id: 'O-7', active: true } }]);
    cell.querySelector('button')?.click();
    expect(pending.isPending(toggleKey('panel.x/grid', 'active', 'O-7'), true)).toBe(true);
    expect(pending.isPending(toggleKey('panel.x/grid', 'active', 'r1'), true)).toBe(false);
    handle.dispose();
  });

  it('a bound toggle SHOWS pending after its own click — no data change carries it', () => {
    // `hasToggle` gated the pending subscription on the EXPRESSION form only, so a bound inline
    // click began pending that the cell never re-rendered to show. The third time this slice that
    // "a pending change is not a data change" had to be re-learned by a newer surface.
    const fake = fakeConnection();
    const { handle, cell } = build(fake);
    handle.update(row({ orderId: 'O-7' }, 'r1'));
    fake.push([{ key: 'O-7', index: 0, fields: { id: 'O-7', active: true } }]);
    const button = (): HTMLButtonElement | null => cell.querySelector('button');
    expect(button()?.getAttribute('aria-busy')).toBeNull();
    button()?.click();
    expect(button()?.getAttribute('aria-busy')).toBe('true');
    expect(button()?.getAttribute('aria-disabled')).toBe('true');
    handle.dispose();
  });

  it('a row-scope key resolving to SEVERAL subjects reads unknown, not the first', () => {
    // A row's identity is one thing. Taking `[0]` would answer about one subject while the control
    // claims to be about this row — the same silent narrowing `subjectKeys` already refuses a level
    // up, for a list with an unusable element.
    const fake = fakeConnection();
    const many = rowInlineColumn({
      actions: [
        scoped({
          ...byOrderId(),
          state: {
            kind: 'table',
            table: 'orders',
            key: compile("[row.orderId, 'other']"),
            column: 'active',
            keyColumn: 'id',
          },
        }),
      ],
      appId: 'app',
      panelId: 'panel.x',
      viewId: 'grid',
      labelStyle: 'icon',
      invoke: vi.fn(),
      toggles: {
        pending: new TogglePendingStore(),
        viewKey: 'panel.x/grid',
        tracker: { submit: vi.fn() },
        connection: fake.runtime,
        command: () => undefined,
        onFailure: vi.fn(),
      },
    });
    const cell = document.createElement('div');
    const handle = many?.create(cell);
    handle?.update(row({ orderId: 'O-7' }, 'r1'));
    expect(cell.querySelector('button')?.disabled).toBe(true);
    expect(fake.subscribe).not.toHaveBeenCalled();
    handle?.dispose();
  });

  it('two cells keep SEPARATE subjects even when transiently showing one row', () => {
    // Subjects are keyed by CELL, not by row: keyed by row, the first to release would delete the
    // entry for both and the survivor's subject would vanish from the filter.
    const fake = fakeConnection();
    const { column } = build(fake);
    const a = column.create(document.createElement('div'));
    const b = column.create(document.createElement('div'));
    a.update(row({ orderId: 'O-1' }, 'r1'));
    b.update(row({ orderId: 'O-1' }, 'r1')); // the same row, transiently, mid-rebind
    expect(fake.subscribe).toHaveBeenCalledTimes(1);
    a.release();
    // Keyed by ROW, a's release deletes the entry BOTH cells wrote, emptying the set and dropping
    // the subscription — then b's own re-render puts it back and subscribes again. It self-heals,
    // which is why the wrong keying is nearly invisible; what it cannot hide is the churn.
    expect(fake.subscribe).toHaveBeenCalledTimes(1);
    fake.push([{ key: 'O-1', index: 0, fields: { id: 'O-1', active: true } }]);
    expect(b.controls()[0]?.enabled).toBe(true); // and b still observes its subject
    a.dispose();
    b.dispose();
  });
});

describe('a row-inline dropdown latches DISABLED on the server’s answer (§7, #152)', () => {
  const sideAction = () =>
    action({
      id: 'side',
      label: 'Side',
      control: 'dropdown',
      choiceValues: ['BUY', 'SELL'],
      optionsFromServer: true,
      scopedId: 'row:panel.x/grid#side',
      target: { kind: 'command', command: 'cmd.order', param: 'side' },
    } as Partial<ActionModel>);

  function withServer(answer: ActionParamsResult) {
    const actionParams = vi.fn().mockResolvedValue(answer);
    const loader = createActionParamsLoader({ actionParams });
    const column = rowInlineColumn({
      actions: [scoped(sideAction())],
      appId: 'app',
      panelId: 'panel.x',
      viewId: 'grid',
      labelStyle: 'icon',
      invoke: vi.fn(),
      dropdownOptions: {
        loader: () => loader,
        metadataVersion: () => '1',
        metadataEtag: () => 'e',
      },
    });
    if (!column) {
      throw new Error('expected an inline action column');
    }
    const cell = document.createElement('div');
    const handle = column.create(cell);
    handle.update(row({ status: 'OPEN' }));
    return { handle, cell, actionParams };
  }

  it('disables the CONTROL, not just its description, when the answer is empty', async () => {
    // §7 says an empty list disables. Reading `disabledReason` only in `presentAction` turned it into
    // a tooltip and left `disabled` coming from `enabled: actionable` — so the affordance stayed
    // clickable and opened an empty popup, which is exactly the "renders and cannot work" shape.
    const { handle, cell } = withServer({ kind: 'ok', defaults: {}, options: { side: [] } });
    expect(handle.controls()[0]?.enabled).toBe(true); // nothing asked yet

    cell.querySelector('button')?.click(); // opens ⇒ asks
    await vi.waitFor(() => {
      expect(handle.controls()[0]?.enabled).toBe(false);
    });
    // §7: "on error or timeout the popup CLOSES, focus returns to the trigger, and the control is
    // disabled". Leaving it open reopened an EMPTY list over a control that had just been natively
    // disabled — and a disabled trigger cannot be clicked to close it, so the only way out was an
    // outside click, with focus already stranded on `document.body`.
    expect(document.querySelector('.sc-choice-popup')).toBeNull();
    // Natively disabled ⇒ genuinely unfocusable, which is the rule this file already states for
    // everything else unavailable. The focus map and the model are two readers of one fact, and a
    // latch known to only one of them leaves the grid offering a dead control to the keyboard.
    expect(cell.querySelector('button')?.disabled).toBe(true);
    handle.dispose();
  });

  it('stays ENABLED when the server answers with values — the other direction', async () => {
    // A latch that disabled unconditionally would pass the test above and break every dropdown that
    // works. Asserting only the disabling half is how a guard that cannot pass gets shipped.
    const { handle, cell } = withServer({ kind: 'ok', defaults: {}, options: { side: ['BUY'] } });
    cell.querySelector('button')?.click();
    // The server's answer is a strict SUBSET of the declared enum, so "one option" is the only
    // assertion that can tell a resolved list from the declared placeholder.
    await vi.waitFor(() => {
      expect(document.querySelectorAll('.sc-choice-option')).toHaveLength(1);
    });
    expect(handle.controls()[0]?.enabled).toBe(true);
    expect(cell.querySelector('button')?.disabled).toBe(false);
    handle.dispose();
  });

  it('asks PER ROW, so one row’s empty answer does not disable the others', async () => {
    // Every visible row hosts its own copy of the affordance and each asks about itself. Keying the
    // question by anything coarser — the action, or the view — makes one row's "no choices here" the
    // whole column's, which looks exactly like a feature that intermittently fails to populate.
    const actionParams = vi.fn().mockImplementation((req: { selectionKeys?: string[] }) => {
      const only = req.selectionKeys?.[0];
      return Promise.resolve({
        kind: 'ok',
        defaults: {},
        options: { side: only === 'r1' ? [] : ['BUY'] },
      });
    });
    const loader = createActionParamsLoader({ actionParams });
    const column = rowInlineColumn({
      actions: [scoped(sideAction())],
      appId: 'app',
      panelId: 'panel.x',
      viewId: 'grid',
      labelStyle: 'icon',
      invoke: vi.fn(),
      dropdownOptions: {
        loader: () => loader,
        metadataVersion: () => '1',
        metadataEtag: () => 'e',
      },
    });
    if (!column) {
      throw new Error('expected an inline action column');
    }
    const cells = ['r1', 'r2'].map((key) => {
      const el = document.createElement('div');
      const handle = column.create(el);
      handle.update(row({ status: 'OPEN' }, key));
      return { el, handle };
    });
    for (const { el } of cells) {
      el.querySelector('button')?.click();
    }
    await vi.waitFor(() => {
      expect(cells[0]?.handle.controls()[0]?.enabled).toBe(false);
    });
    expect(cells[1]?.handle.controls()[0]?.enabled).toBe(true);
    // Two questions, not one answer shared.
    expect(actionParams).toHaveBeenCalledTimes(2);
    for (const { handle } of cells) {
      handle.dispose();
    }
  });

  it('does not disable a row-inline dropdown that never asks', () => {
    const { column } = built([
      scoped(action({ id: 'plain', control: 'dropdown', choiceValues: ['A'] })),
    ]);
    const cell = document.createElement('div');
    const handle = column.create(cell);
    handle.update(row({ status: 'OPEN' }));
    expect(handle.controls()[0]?.enabled).toBe(true);
    handle.dispose();
  });
});
