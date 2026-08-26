import { describe, expect, it, vi } from 'vitest';

import type { CommandDefinition } from '@soliscode/components';
import type { CommandState, CommandTracker } from '@soliscode/data';

import { rejectionText, submitAndReport } from './submit-invoke.js';

const COMMAND: CommandDefinition = {
  id: 'cmd.go',
  title: 'Go',
  params: [],
  timeoutMs: 1_000,
  unknownOutcomeGuidance: 'Check the blotter before retrying.',
};

/** A tracker whose one command settles however the test says. */
type Tracker = Pick<CommandTracker, 'submit'>;

function trackerOf(state: CommandState): Tracker & { submit: ReturnType<typeof vi.fn> } {
  return {
    submit: vi.fn().mockReturnValue({
      correlation: 1,
      state: () => ({ phase: 'sent' }),
      onChange: () => () => undefined,
      settled: Promise.resolve(state),
    }),
  };
}

describe('rejectionText — field errors are flattened, not dropped', () => {
  it('keeps every field error the server sent', () => {
    // A form maps these onto the inputs they name (forms.md T5). With no form they had nowhere to go,
    // and all three form-less paths reported only the top-level message — showing the user less than
    // actually arrived.
    expect(
      rejectionText({
        phase: 'reject',
        code: 'INVALID',
        message: 'Order rejected',
        fieldErrors: [
          { field: 'qty', message: 'exceeds the position limit' },
          { field: 'symbol', message: 'unknown instrument' },
        ],
      })
    ).toBe('Order rejected (qty: exceeds the position limit; symbol: unknown instrument)');
  });

  it('is just the message when there are no field errors', () => {
    expect(
      rejectionText({ phase: 'reject', code: 'NOPE', message: 'Rejected', fieldErrors: [] })
    ).toBe('Rejected');
  });

  it('KEEPS a field error naming no field — it may be the only reason in the reply', () => {
    // An earlier version filtered these out on the grounds that they name no input. But with no form
    // there is no input to name, and the form path surfaces an unmatched error rather than dropping
    // it — so filtering here would hide exactly the detail that has nowhere else to go.
    expect(
      rejectionText({
        phase: 'reject',
        code: 'X',
        message: 'Rejected',
        fieldErrors: [{ field: '', message: 'the venue is closed' }],
      })
    ).toBe('Rejected (the venue is closed)');
  });

  it('does not leave a dangling separator when the top-level message is empty', () => {
    // A reject may carry field errors and a blank message; joining an empty one would put a stray
    // "( )" in front of the only text there is.
    expect(
      rejectionText({
        phase: 'reject',
        code: 'X',
        message: '',
        fieldErrors: [{ field: 'qty', message: 'too large' }],
      })
    ).toBe('qty: too large');
  });
});

describe('submitAndReport', () => {
  it('BUILDS the params through the command declaration before submitting', () => {
    // The bug this shared path exists to stop: a bind resolves to a raw `1`, the tracker's carrier is
    // `CommandValue`, and every form-less path before this one cast the raw map with `as never` at the
    // submit call — which types clean and hands the worker encoder a value it cannot encode.
    const onFailure = vi.fn();
    const tracker = trackerOf({ phase: 'result', payload: {} });
    const command: CommandDefinition = {
      ...COMMAND,
      params: [{ id: 'qty', type: 'int64' }],
    };

    expect(submitAndReport(command, { qty: 1 }, { tracker, onFailure })).toBe(true);

    expect(tracker.submit).toHaveBeenCalledWith(
      'cmd.go',
      { qty: { t: 'int64', v: 1n } },
      { timeoutMs: 1_000 }
    );
  });

  it('reports and sends NOTHING when a value the command declares would reject', () => {
    const onFailure = vi.fn();
    const tracker = trackerOf({ phase: 'result', payload: {} });
    const command: CommandDefinition = {
      ...COMMAND,
      params: [{ id: 'qty', type: 'int64', minimum: 5 }],
    };

    expect(submitAndReport(command, { qty: 1 }, { tracker, onFailure })).toBe(false);
    expect(tracker.submit).not.toHaveBeenCalled();
    expect(onFailure).toHaveBeenCalledWith(expect.stringContaining('qty'));
  });

  it('submits and stays SILENT on success — the data reports it', async () => {
    const onFailure = vi.fn();
    const tracker = trackerOf({ phase: 'result', payload: {} });

    expect(submitAndReport(COMMAND, {}, { tracker, onFailure })).toBe(true);
    await Promise.resolve();
    await Promise.resolve();

    expect(tracker.submit).toHaveBeenCalledWith('cmd.go', {}, { timeoutMs: 1_000 });
    expect(onFailure).not.toHaveBeenCalled();
  });

  it('reports a rejection WITH its field errors', async () => {
    const onFailure = vi.fn();
    const tracker = trackerOf({
      phase: 'reject',
      code: 'LIMIT',
      message: 'Rejected',
      fieldErrors: [{ field: 'qty', message: 'too large' }],
    });

    submitAndReport(COMMAND, {}, { tracker, onFailure });
    await Promise.resolve();
    await Promise.resolve();

    expect(onFailure).toHaveBeenCalledWith('Rejected (qty: too large)');
  });

  it("reports a timeout as the command's own unknown-outcome guidance", async () => {
    // R12: no auto-retry, and the author's sentence is the one that knows what to check.
    const onFailure = vi.fn();
    const tracker = trackerOf({ phase: 'timeout', reason: 'server' });

    submitAndReport(COMMAND, {}, { tracker, onFailure });
    await Promise.resolve();
    await Promise.resolve();

    expect(onFailure).toHaveBeenCalledWith('Check the blotter before retrying.');
  });

  it('reports a transport refusal instead of throwing, and sends nothing', () => {
    const onFailure = vi.fn();
    const tracker: Tracker = {
      submit: vi.fn(() => {
        throw new Error('the connection is closed');
      }),
    };

    expect(submitAndReport(COMMAND, {}, { tracker, onFailure })).toBe(false);
    expect(onFailure).toHaveBeenCalledWith('the connection is closed');
  });
});
