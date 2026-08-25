import type { CommandDefinition } from '@soliscode/components';
import type { CommandHandle, CommandState } from '@soliscode/data';
import { compile } from '@soliscode/expr';
import { describe, expect, it, vi } from 'vitest';

import type { ActionTarget } from './interpreter.js';
import { submitToggle } from './toggle-invoke.js';
import { TogglePendingStore } from './toggle-pending.js';

type CommandTarget = Extract<ActionTarget, { kind: 'command' }>;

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

const ctx = { row: { key: 'o1', status: 'ACTIVE' } };

function deps(request: { current: boolean | undefined; next: boolean }) {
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
  return {
    tracker: { submit },
    pending: new TogglePendingStore(),
    key: 'k',
    request,
    onFailure,
    settle,
    submit,
  };
}

describe('submitToggle (ADR-0029 §2)', () => {
  it('submits the NEXT state, bound through the expression context', () => {
    const d = deps({ current: true, next: false });
    expect(
      submitToggle(target({ orderId: 'row.key', active: 'state.next' }), command, ctx, d)
    ).toBe(true);
    // A "flip" instruction would leave the server to invert whatever it holds, so a double click
    // inverts twice; a SET is idempotent.
    expect(d.submit).toHaveBeenCalledWith(
      'cmd.setActive',
      { orderId: 'o1', active: false },
      { timeoutMs: 5000 }
    );
  });

  it('exposes `state.current` too, for a compare-and-set', () => {
    const d = deps({ current: true, next: false });
    submitToggle(target({ was: 'state.current' }), command, ctx, d);
    expect(d.submit).toHaveBeenCalledWith('cmd.setActive', { was: true }, { timeoutMs: 5000 });
  });

  it('sends what the SURFACE rendered, not a value recomputed here', () => {
    // The click means "make it `next`". Recomputing from the data would send the opposite if the
    // authoritative value moved between the render and the click.
    const d = deps({ current: false, next: true });
    submitToggle(target({ active: 'state.next' }), command, ctx, d); // ctx says ACTIVE; request says otherwise
    expect(d.submit).toHaveBeenCalledWith('cmd.setActive', { active: true }, { timeoutMs: 5000 });
  });

  it('marks the toggle pending, and does NOT clear it on command success', async () => {
    // Success is an acknowledgement, not the state. Clearing here re-enables a control still showing
    // the old value, because the terminal can beat the delta. AWAITED deliberately: asserting before
    // the settle handler runs passes against a build that DOES clear.
    const d = deps({ current: true, next: false });
    submitToggle(target({}), command, ctx, d);
    expect(d.pending.isPending('k', true)).toBe(true);
    d.settle({ phase: 'result', payload: {} });
    await Promise.resolve();
    await Promise.resolve();
    expect(d.pending.isPending('k', true)).toBe(true); // still waiting on the data
    expect(d.onFailure).not.toHaveBeenCalled();
  });

  it('sends nothing when the rendered state was unknown', () => {
    const d = deps({ current: undefined, next: true });
    expect(submitToggle(target({}), command, ctx, d)).toBe(false);
    expect(d.submit).not.toHaveBeenCalled();
  });

  it('sends nothing for a no-op set, and does not pend', () => {
    // The deadlock guard: asking for the value the data already holds would wait for a delta that
    // never comes.
    const d = deps({ current: true, next: true });
    expect(submitToggle(target({}), command, ctx, d)).toBe(false);
    expect(d.pending.isPending('k', true)).toBe(false);
  });

  it('aborts on an unresolved bind and rolls pending back — never a partial command', () => {
    const d = deps({ current: true, next: false });
    expect(submitToggle(target({ orderId: 'row.missing' }), command, ctx, d)).toBe(false);
    expect(d.submit).not.toHaveBeenCalled();
    expect(d.pending.isPending('k', true)).toBe(false);
  });

  it('also rolls pending back when a bind THROWS, not only when it resolves undefined', () => {
    // Two different branches. `row.missing` resolves to undefined; `'x' in 7` raises an
    // ExprRuntimeError — and only the second exercises the catch. The mutation that deleted its
    // rollback survived a suite that tested just the first.
    const d = deps({ current: true, next: false });
    expect(submitToggle(target({ orderId: "'x' in 7" }), command, ctx, d)).toBe(false);
    expect(d.submit).not.toHaveBeenCalled();
    expect(d.pending.isPending('k', true)).toBe(false);
  });

  it('clears pending and reports on a REJECT', async () => {
    const d = deps({ current: true, next: false });
    submitToggle(target({}), command, ctx, d);
    d.settle({ phase: 'reject', code: 'DENIED', message: 'Not permitted', fieldErrors: [] });
    await Promise.resolve();
    await Promise.resolve();
    expect(d.pending.isPending('k', true)).toBe(false);
    expect(d.onFailure).toHaveBeenCalledWith('Not permitted');
  });

  it('clears pending and reports the unknown-outcome guidance on a TIMEOUT', async () => {
    const d = deps({ current: true, next: false });
    submitToggle(target({}), command, ctx, d);
    d.settle({ phase: 'timeout', reason: 'server' });
    await Promise.resolve();
    await Promise.resolve();
    expect(d.pending.isPending('k', true)).toBe(false);
    expect(d.onFailure).toHaveBeenCalledWith('Check the blotter before retrying.');
  });
});
