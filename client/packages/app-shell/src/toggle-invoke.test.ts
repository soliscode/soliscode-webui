import type { CommandDefinition } from '@soliscode/components';
import { CommandTracker, type CommandHandle, type CommandState } from '@soliscode/data';
import { compile } from '@soliscode/expr';
import { describe, expect, it, vi } from 'vitest';

import type { ActionTarget } from './interpreter.js';
import { submitToggle } from './toggle-invoke.js';
import { TogglePendingStore } from './toggle-pending.js';

type CommandTarget = Extract<ActionTarget, { kind: 'command' }>;

const target = (bind: Record<string, string>): CommandTarget => ({
  kind: 'command',
  mode: 'form',
  command: 'cmd.setActive',
  bind: Object.fromEntries(Object.entries(bind).map(([k, v]) => [k, compile(v)])),
});

const command: CommandDefinition = {
  id: 'cmd.setActive',
  title: 'Set active',
  // Declared like a real command: the send converts each bound value through its param's type, and an
  // undeclared bind is not sent. A fixture with `params: []` is how raw values went unnoticed (#321).
  params: [
    { id: 'orderId', type: 'string' },
    { id: 'active', type: 'bool' },
    { id: 'was', type: 'bool' },
  ],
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
    keys: ['k'],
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
      { orderId: { t: 'string', v: 'o1' }, active: { t: 'bool', v: false } },
      { timeoutMs: 5000 }
    );
  });

  it('exposes `state.current` too, for a compare-and-set', () => {
    const d = deps({ current: true, next: false });
    submitToggle(target({ was: 'state.current' }), command, ctx, d);
    expect(d.submit).toHaveBeenCalledWith(
      'cmd.setActive',
      { was: { t: 'bool', v: true } },
      { timeoutMs: 5000 }
    );
  });

  it('sends what the SURFACE rendered, not a value recomputed here', () => {
    // The click means "make it `next`". Recomputing from the data would send the opposite if the
    // authoritative value moved between the render and the click.
    const d = deps({ current: false, next: true });
    submitToggle(target({ active: 'state.next' }), command, ctx, d); // ctx says ACTIVE; request says otherwise
    expect(d.submit).toHaveBeenCalledWith(
      'cmd.setActive',
      { active: { t: 'bool', v: true } },
      { timeoutMs: 5000 }
    );
  });

  it('hands a REAL tracker typed command values, not the raw bound ones (#321)', () => {
    // The stubbed tracker above accepts anything. The real one forwards params to the connection
    // as-is, and the worker encoder refuses a raw `true` ("unencodable command value") without sending
    // a frame, so the control sat pending until the client deadline. Pin what reaches the transport.
    const submitCommand = vi.fn();
    const tracker = new CommandTracker({
      submitCommand,
      onCommandEvent: () => () => undefined,
      releaseCommand: vi.fn(),
    });
    const d = deps({ current: true, next: false });
    try {
      expect(
        submitToggle(target({ orderId: 'row.key', active: 'state.next' }), command, ctx, {
          ...d,
          tracker,
        })
      ).toBe(true);
    } finally {
      tracker.close();
    }
    expect(submitCommand).toHaveBeenCalledTimes(1);
    expect(submitCommand.mock.calls[0]?.[2]).toEqual({
      orderId: { t: 'string', v: 'o1' },
      active: { t: 'bool', v: false },
    });
  });

  it('refuses, clears pending and says why when a bound value fails its declared type', () => {
    // `active` is a bool; binding it to a string is a value the server would reject and the worker
    // could not encode. Reported and not sent, the same all-or-nothing rule as the other paths.
    const d = deps({ current: true, next: false });
    expect(submitToggle(target({ active: 'row.status' }), command, ctx, d)).toBe(false);
    expect(d.submit).not.toHaveBeenCalled();
    expect(d.pending.isPending('k', true)).toBe(false);
    expect(d.onFailure).toHaveBeenCalledWith('active: must be true or false');
  });

  it('a rejection reports its field errors, not only the top-level message', async () => {
    const d = deps({ current: true, next: false });
    submitToggle(target({}), command, ctx, d);
    d.settle({
      phase: 'reject',
      code: 'VALIDATION',
      message: 'Rejected',
      fieldErrors: [{ field: 'active', message: 'locked' }],
    });
    await Promise.resolve();
    await Promise.resolve();
    expect(d.pending.isPending('k', true)).toBe(false);
    expect(d.onFailure).toHaveBeenCalledWith('Rejected (active: locked)');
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
    expect(d.submit).not.toHaveBeenCalled(); // the point of refusing: no command goes out
    expect(d.pending.isPending('k', true)).toBe(false);
  });

  it('refuses a SECOND set while the first is in flight', () => {
    const d = deps({ current: true, next: false });
    expect(submitToggle(target({}), command, ctx, d)).toBe(true);
    expect(submitToggle(target({}), command, ctx, d)).toBe(false);
    expect(d.submit).toHaveBeenCalledTimes(1);
    expect(d.pending.isPending('k', true)).toBe(true);
  });

  it('a refused second attempt whose bind would fail does not clear the FIRST one’s pending', () => {
    // The re-entrancy defect in its damaging form: the loser's rollback used to be key-scoped, so it
    // cleared the winner and re-enabled a control with a command still in flight.
    const d = deps({ current: true, next: false });
    expect(submitToggle(target({}), command, ctx, d)).toBe(true);
    expect(submitToggle(target({ orderId: 'row.missing' }), command, ctx, d)).toBe(false);
    expect(d.pending.isPending('k', true)).toBe(true);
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

  it('a settlement that arrives AFTER the data settled the toggle reports nothing', async () => {
    // The set is applied and the delta lands; the user sets it back; the first command then times
    // out. Key-scoped, that timeout cleared the SECOND attempt and raised a failure for a set the
    // user had already watched succeed.
    const d = deps({ current: true, next: false });
    submitToggle(target({}), command, ctx, d);
    expect(d.pending.isPending('k', false)).toBe(false); // the data agreed — attempt 1 is settled
    const second = deps({ current: false, next: true });
    second.pending = d.pending; // the same store, the same key
    submitToggle(target({}), command, ctx, second);
    d.settle({ phase: 'timeout', reason: 'server' });
    await Promise.resolve();
    await Promise.resolve();
    expect(d.onFailure).not.toHaveBeenCalled();
    expect(d.pending.isPending('k', false)).toBe(true); // attempt 2 untouched
  });

  it('arms a confirmation DEADLINE on success, and clears if the data never arrives', async () => {
    // The ADR's rule stands — the data clears pending — but not forever. If the row is deleted, or
    // the server acks and never publishes, nothing is coming and the control stays visibly pending
    // with no recovery but a reload.
    const d = deps({ current: true, next: false });
    const scheduled: { fn: () => void; ms: number }[] = [];
    submitToggle(target({}), command, ctx, {
      ...d,
      schedule: (fn, ms) => scheduled.push({ fn, ms }),
    });
    d.settle({ phase: 'result', payload: {} });
    await Promise.resolve();
    await Promise.resolve();
    expect(scheduled).toHaveLength(1);
    expect(scheduled[0]?.ms).toBe(5000); // the command's own timeout, not a hard-coded guess
    expect(d.pending.isPending('k', true)).toBe(true); // still waiting, as the ADR says
    scheduled[0]?.fn();
    expect(d.pending.isPending('k', true)).toBe(false);
    // NOT reported as a failure: the command succeeded. What is unknown is the state.
    expect(d.onFailure).toHaveBeenCalledWith(
      'The command completed, but the new state was not confirmed — the value shown may be stale. Check the blotter before retrying.'
    );
  });

  it('the deadline says nothing when the DATA confirmed first', async () => {
    const d = deps({ current: true, next: false });
    const scheduled: (() => void)[] = [];
    submitToggle(target({}), command, ctx, { ...d, schedule: (fn) => scheduled.push(fn) });
    d.settle({ phase: 'result', payload: {} });
    await Promise.resolve();
    await Promise.resolve();
    expect(d.pending.isPending('k', false)).toBe(false); // the delta arrived and settled it
    scheduled[0]?.();
    expect(d.onFailure).not.toHaveBeenCalled();
  });

  it('floors the deadline, so a fast command does not warn before the data can arrive', async () => {
    const d = deps({ current: true, next: false });
    const scheduled: number[] = [];
    submitToggle(target({}), { ...command, timeoutMs: 10 }, ctx, {
      ...d,
      schedule: (_fn, ms) => scheduled.push(ms),
    });
    d.settle({ phase: 'result', payload: {} });
    await Promise.resolve();
    await Promise.resolve();
    expect(scheduled[0]).toBe(1000);
  });

  it('clears pending when the tracker THROWS instead of returning a handle', () => {
    // `begin` has already run, so a throwing submit leaves the control pending with nothing coming
    // to settle it — a stuck control, not a lost command.
    const d = deps({ current: true, next: false });
    d.tracker.submit = vi.fn(() => {
      throw new Error('no transport');
    });
    expect(submitToggle(target({}), command, ctx, d)).toBe(false);
    expect(d.pending.isPending('k', true)).toBe(false);
    expect(d.onFailure).toHaveBeenCalledWith('no transport');
  });

  it('clears pending when `settled` REJECTS rather than resolving terminal', async () => {
    // A contract the tracker is not supposed to break — and one nobody defended, so an unhandled
    // rejection would have been the only sign, with the control pending for good.
    const d = deps({ current: true, next: false });
    const rejected = Promise.reject(new Error('torn down'));
    d.tracker.submit = vi.fn(() => ({
      correlation: 1,
      state: (): CommandState => ({ phase: 'sent' }),
      onChange: () => () => undefined,
      settled: rejected,
    }));
    expect(submitToggle(target({}), command, ctx, d)).toBe(true);
    await Promise.resolve();
    await Promise.resolve();
    await Promise.resolve();
    expect(d.pending.isPending('k', true)).toBe(false);
    expect(d.onFailure).toHaveBeenCalledWith('Check the blotter before retrying.');
  });

  it('a MULTI-SUBJECT submit pends every subject and clears every one on rejection', () => {
    // One command, N subjects: a toolbar toggle over a multi-row selection submits once and is
    // confirmed N times. An earlier version began the extra entries at the SURFACE and could only
    // ever clear the first, so a rejected command left every other row pending until the view was
    // torn down — the stuck control this machinery exists to prevent, reintroduced by its caller.
    const d = deps({ current: true, next: false });
    expect(submitToggle(target({}), command, ctx, { ...d, keys: ['k1', 'k2', 'k3'] })).toBe(true);
    expect(d.submit).toHaveBeenCalledTimes(1); // ONE command, not three
    for (const key of ['k1', 'k2', 'k3']) {
      expect(d.pending.isPending(key, true)).toBe(true);
    }
    d.settle({ phase: 'reject', code: 'DENIED', message: 'Not permitted', fieldErrors: [] });
    return Promise.resolve()
      .then(() => Promise.resolve())
      .then(() => {
        for (const key of ['k1', 'k2', 'k3']) {
          expect(d.pending.isPending(key, true)).toBe(false);
        }
        expect(d.onFailure).toHaveBeenCalledTimes(1); // reported once, not per subject
      });
  });

  it('a subject already in flight does not block the others', () => {
    const d = deps({ current: true, next: false });
    d.pending.begin('k2', false, true); // k2 is mid-flight from an earlier action
    expect(submitToggle(target({}), command, ctx, { ...d, keys: ['k1', 'k2'] })).toBe(true);
    expect(d.pending.isPending('k1', true)).toBe(true);
    expect(d.submit).toHaveBeenCalledTimes(1);
  });

  it('sends nothing when EVERY subject refuses', () => {
    const d = deps({ current: true, next: true }); // a no-op set for all of them
    expect(submitToggle(target({}), command, ctx, { ...d, keys: ['k1', 'k2'] })).toBe(false);
    expect(d.submit).not.toHaveBeenCalled();
  });
});
