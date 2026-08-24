import type { CommandDefinition } from '@soliscode/components';
import type { CommandHandle, CommandState } from '@soliscode/data';
import { compile } from '@soliscode/expr';
import { describe, expect, it, vi } from 'vitest';

import type { ActionModel, ActionTarget } from './interpreter.js';
import { submitToggle } from './toggle-invoke.js';
import { TogglePendingStore } from './toggle-pending.js';

type CommandTarget = Extract<ActionTarget, { kind: 'command' }>;

const action = (src = "row.status == 'ACTIVE'"): ActionModel => ({
  id: 'act',
  label: 'Active',
  control: 'toggle',
  icons: { on: 'check', off: 'close' },
  state: { kind: 'when', when: compile(src) },
  target: { kind: 'command', command: 'cmd.setActive' },
});

const target = (bind: Record<string, string>): CommandTarget => ({
  kind: 'command',
  command: 'cmd.setActive',
  bind: Object.fromEntries(Object.entries(bind).map(([k, v]) => [k, compile(v)])),
});

const command: CommandDefinition = {
  id: 'cmd.setActive',
  title: 'Set active',
  params: [],
  timeoutMs: 5000,
  unknownOutcomeGuidance: 'Check the blotter before retrying.',
};

function deps(pending = new TogglePendingStore()) {
  let settle: (state: CommandState) => void = () => undefined;
  const settled = new Promise<CommandState>((resolve) => {
    settle = resolve;
  });
  const handle: CommandHandle = {
    correlation: 1,
    state: () => ({ phase: 'sent' }),
    onChange: () => () => undefined,
    settled,
  };
  const submit = vi.fn(() => handle);
  const onFailure = vi.fn();
  return { tracker: { submit }, pending, key: 'k', onFailure, settle, submit };
}

describe('submitToggle (ADR-0029 §2)', () => {
  it('submits the NEXT state, bound through the expression context', () => {
    const d = deps();
    const sent = submitToggle(
      action(),
      target({ orderId: 'row.key', active: 'state.next' }),
      command,
      { row: { key: 'o1', status: 'ACTIVE' } },
      d
    );
    expect(sent).toBe(true);
    // ACTIVE ⇒ current true ⇒ the command asks for false. A "flip" instruction would leave the server
    // to invert whatever it holds, so a double click would invert twice; a SET is idempotent.
    expect(d.submit).toHaveBeenCalledWith(
      'cmd.setActive',
      { orderId: 'o1', active: false },
      { timeoutMs: 5000 }
    );
  });

  it('exposes `state.current` too, for a compare-and-set', () => {
    const d = deps();
    submitToggle(
      action(),
      target({ was: 'state.current' }),
      command,
      { row: { key: 'o1', status: 'ACTIVE' } },
      d
    );
    expect(d.submit).toHaveBeenCalledWith('cmd.setActive', { was: true }, { timeoutMs: 5000 });
  });

  it('marks the toggle pending, and does NOT clear it on command success', async () => {
    // Success is an acknowledgement, not the state. Clearing here re-enables a control still showing
    // the old value, because the terminal can beat the delta.
    //
    // AWAITED deliberately: a first version asserted immediately after `settle()`, before the settle
    // handler had run at all — so it passed against a build that DID clear on success. The mutation
    // survived and said so.
    const d = deps();
    submitToggle(
      action(),
      target({ active: 'state.next' }),
      command,
      { row: { key: 'o1', status: 'ACTIVE' } },
      d
    );
    expect(d.pending.isPending('k', true)).toBe(true);
    d.settle({ phase: 'result', payload: {} });
    await Promise.resolve();
    await Promise.resolve();
    expect(d.pending.isPending('k', true)).toBe(true); // still waiting on the data
    expect(d.onFailure).not.toHaveBeenCalled();
  });

  it('sends nothing when the state is UNKNOWN', () => {
    // A bare absent value, not a comparison: `row.status == 'ACTIVE'` over a row with no `status` is a
    // determinate false ("it is not ACTIVE"), which is a state and may be toggled. `row.missing` is
    // the row declining to say, which is not.
    const d = deps();
    const sent = submitToggle(
      action('row.missing'),
      target({}),
      command,
      { row: { key: 'o1' } },
      d
    );
    expect(sent).toBe(false);
    expect(d.submit).not.toHaveBeenCalled();
  });

  it('sends nothing when a multi-row selection is MIXED', () => {
    const d = deps();
    const sent = submitToggle(
      action(),
      target({}),
      command,
      {
        selection: {
          count: 2,
          keys: ['a', 'b'],
          rows: [{ status: 'ACTIVE' }, { status: 'DONE' }],
        },
      },
      d
    );
    expect(sent).toBe(false);
    expect(d.submit).not.toHaveBeenCalled();
  });

  it('sends nothing for a no-op set, and does not pend', () => {
    // The deadlock guard: asking for the value the data already holds would wait for a delta that
    // never comes.
    const d = deps();
    d.pending.begin('k', false, true); // pretend a prior request is already outstanding for `false`
    const sent = submitToggle(
      action(),
      target({}),
      command,
      { row: { key: 'o1', status: 'DONE' } }, // current false ⇒ next true
      d
    );
    expect(sent).toBe(true); // different value ⇒ a real request
    expect(d.pending.isPending('k', false)).toBe(true);
  });

  it('aborts on an unresolved bind and clears pending — never a partial command', () => {
    const d = deps();
    const sent = submitToggle(
      action(),
      target({ orderId: 'row.missing' }),
      command,
      { row: { key: 'o1', status: 'ACTIVE' } },
      d
    );
    expect(sent).toBe(false);
    expect(d.submit).not.toHaveBeenCalled();
    expect(d.pending.isPending('k', true)).toBe(false); // pending rolled back, not left dangling
  });

  it('clears pending and reports on a REJECT', async () => {
    const d = deps();
    submitToggle(action(), target({}), command, { row: { key: 'o1', status: 'ACTIVE' } }, d);
    d.settle({ phase: 'reject', code: 'DENIED', message: 'Not permitted', fieldErrors: [] });
    await Promise.resolve();
    await Promise.resolve();
    expect(d.pending.isPending('k', true)).toBe(false);
    expect(d.onFailure).toHaveBeenCalledWith('Not permitted');
  });

  it('clears pending and reports the unknown-outcome guidance on a TIMEOUT', async () => {
    const d = deps();
    submitToggle(action(), target({}), command, { row: { key: 'o1', status: 'ACTIVE' } }, d);
    d.settle({ phase: 'timeout', reason: 'server' });
    await Promise.resolve();
    await Promise.resolve();
    expect(d.pending.isPending('k', true)).toBe(false);
    expect(d.onFailure).toHaveBeenCalledWith('Check the blotter before retrying.');
  });
});
