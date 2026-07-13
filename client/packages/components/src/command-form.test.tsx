import type {
  CommandHandle,
  CommandState,
  CommandTracker,
  CommandValue,
} from '@soliscode/connection';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import { CommandForm, type CommandDefinition } from './command-form.js';

/** A tracker whose single in-flight command's lifecycle the test drives via {@link emit}. */
class FakeTracker {
  readonly submits: { commandId: string; params: Record<string, CommandValue> }[] = [];
  private listener: ((state: CommandState) => void) | undefined;

  submit(commandId: string, params: Record<string, CommandValue>): CommandHandle {
    this.submits.push({ commandId, params });
    return {
      correlation: 1,
      state: () => ({ phase: 'sent' }),
      settled: new Promise<CommandState>(() => undefined),
      onChange: (cb: (state: CommandState) => void) => {
        this.listener = cb;
        cb({ phase: 'sent' });
        return () => undefined;
      },
    };
  }

  emit(state: CommandState): void {
    this.listener?.(state);
  }
}

const COMMAND: CommandDefinition = {
  id: 'cmd.order',
  title: 'Submit',
  timeoutMs: 2000,
  unknownOutcomeGuidance: 'Check the blotter before resubmitting.',
  params: [
    { id: 'symbol', type: 'string', required: true, title: 'Symbol' },
    { id: 'qty', type: 'int64', required: true, title: 'Qty', minimum: 1 },
  ],
};

function setup(): FakeTracker {
  const tracker = new FakeTracker();
  render(<CommandForm command={COMMAND} tracker={tracker as unknown as CommandTracker} />);
  return tracker;
}

async function submitValid(tracker: FakeTracker): Promise<void> {
  fireEvent.change(screen.getByLabelText('Symbol'), { target: { value: 'AAPL' } });
  fireEvent.change(screen.getByLabelText('Qty'), { target: { value: '5' } });
  fireEvent.click(screen.getByRole('button', { name: 'Submit' }));
  await waitFor(() => {
    expect(tracker.submits).toHaveLength(1);
  });
}

describe('CommandForm', () => {
  it('renders a field per param and submits typed wire params', async () => {
    const tracker = setup();
    expect(screen.getByLabelText('Symbol')).toBeInTheDocument();
    await submitValid(tracker);
    expect(tracker.submits[0]).toEqual({
      commandId: 'cmd.order',
      params: { symbol: { t: 'string', v: 'AAPL' }, qty: { t: 'int64', v: 5n } },
    });
  });

  it('disables submit while a required field is missing, and never calls the tracker (forms.md T4)', async () => {
    const tracker = setup();
    fireEvent.change(screen.getByLabelText('Symbol'), { target: { value: 'AAPL' } });
    // qty (required, min 1) is still empty ⇒ the contract is invalid ⇒ submit disabled.
    await waitFor(() => expect(screen.getByRole('button', { name: 'Submit' })).toBeDisabled());
    fireEvent.click(screen.getByRole('button', { name: 'Submit' }));
    expect(tracker.submits).toHaveLength(0);
    // Filling the required field satisfies the contract ⇒ submit enables.
    fireEvent.change(screen.getByLabelText('Qty'), { target: { value: '5' } });
    await waitFor(() => expect(screen.getByRole('button', { name: 'Submit' })).toBeEnabled());
  });

  it('shows the processing hint on ACK then success on RESULT', async () => {
    const tracker = setup();
    await submitValid(tracker);
    tracker.emit({ phase: 'acked', serverTsMicros: 1n });
    expect(await screen.findByText(/processing/i)).toBeInTheDocument();
    tracker.emit({ phase: 'result', payload: { id: { t: 'string', v: 'O-1' } } });
    expect(await screen.findByText('Done.')).toBeInTheDocument();
  });

  it('maps a server REJECT field error onto its field', async () => {
    const tracker = setup();
    await submitValid(tracker);
    tracker.emit({
      phase: 'reject',
      code: 'VALIDATION',
      message: 'invalid order',
      fieldErrors: [{ field: 'qty', message: 'exceeds limit' }],
    });
    expect(await screen.findByText('exceeds limit')).toBeInTheDocument();
  });

  it('shows the unknown-outcome guidance with no-auto-retry wording on TIMEOUT', async () => {
    const tracker = setup();
    await submitValid(tracker);
    tracker.emit({ phase: 'timeout', reason: 'server' });
    expect(await screen.findByText(/Check the blotter/)).toBeInTheDocument();
    expect(screen.getByText(/not retried automatically/)).toBeInTheDocument();
  });
});
