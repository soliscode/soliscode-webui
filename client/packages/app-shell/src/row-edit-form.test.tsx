/**
 * A form that edits one row (ADR-0055 D7): load once, never overwrite, a notice with Reload when the row
 * changes, the follow window after the form's own success, a deleted row, a stale binding, and the
 * identity params loaded from the scope, read-only.
 */
import type { CommandDefinition, FormNotice } from '@soliscode/components';
import type { CommandValue, PanelRow } from '@soliscode/connection';
import type { CommandHandle, CommandState, CommandTracker } from '@soliscode/data';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import type { ViewModel } from './interpreter.js';
import type { PanelHost } from './panel-host.js';
import type { RecordState } from './record-view.js';
import { cellToWire, RowEditSession, wireEquals } from './row-edit-form.js';

class FakeTracker {
  readonly submits: Record<string, CommandValue>[] = [];
  private readonly listeners = new Set<(s: CommandState) => void>();

  submit(_id: string, params: Record<string, CommandValue>): CommandHandle {
    this.submits.push(params);
    return {
      correlation: 1,
      state: () => ({ phase: 'sent' }),
      settled: new Promise<CommandState>(() => undefined),
      onChange: (cb) => {
        this.listeners.add(cb);
        cb({ phase: 'sent' });
        return () => this.listeners.delete(cb);
      },
    };
  }

  emit(state: CommandState): void {
    for (const l of [...this.listeners]) {
      l(state);
    }
  }
}

const COMMAND: CommandDefinition = {
  id: 'cmd.amend',
  title: 'Amend',
  timeoutMs: 1000,
  params: [
    { id: 'orderId', type: 'string', required: true, title: 'Order' },
    { id: 'qty', type: 'int64', title: 'Qty' },
    { id: 'reason', type: 'string', title: 'Reason' },
  ],
};

const VIEW: ViewModel = {
  id: 'amend',
  type: 'form',
  command: 'cmd.amend',
  table: 'orders',
  keyColumns: ['orderId'],
  params: { orderId: { scopes: 'orderId' } },
  form: { onSuccess: 'keep', load: { orderId: 'orderId', qty: 'qty' } },
  columns: [],
  defaultSort: [],
} as unknown as ViewModel;

function row(qty: unknown): PanelRow {
  return { key: 'O-1', index: 0, fields: { orderId: 'O-1', qty } } as PanelRow;
}

function frame(state: RecordState, r: PanelRow | undefined, generation = 1) {
  return { state, row: r, refusal: '', scope: { orderId: 'O-1' }, generation };
}

function setup(host?: Partial<PanelHost>) {
  const tracker = new FakeTracker();
  const props = {
    view: VIEW,
    command: COMMAND,
    tracker: tracker as unknown as CommandTracker,
    host: host as PanelHost | undefined,
    stale: false,
  };
  const r = render(<RowEditSession frame={frame('loading', undefined)} {...props} />);
  const show = (f: ReturnType<typeof frame>, stale = false): void => {
    r.rerender(<RowEditSession frame={f} {...props} stale={stale} />);
  };
  return { tracker, show };
}

const qtyInput = (): HTMLInputElement => screen.getByLabelText('Qty');

describe('cellToWire and wireEquals (D7)', () => {
  it('loads exact values and refuses a rounded one', () => {
    expect(cellToWire('int64', 5)).toEqual({ value: { t: 'int64', v: 5n } });
    expect(cellToWire('int64', 2 ** 60)).toEqual({ tooLarge: true });
    expect(cellToWire('timestamp', 1_000_001)).toEqual({
      value: { t: 'timestamp', v: 1_000_001n },
    });
    expect(cellToWire('decimal', '1.50')).toEqual({ value: { t: 'decimal', v: '1.50' } });
    expect(cellToWire('decimal', 1.5)).toEqual({ mismatch: true });
    expect(cellToWire('enum', 'BUY')).toEqual({ value: { t: 'enum', v: 'BUY' } });
    expect(cellToWire('bool', 'true')).toEqual({ mismatch: true });
    expect(cellToWire('list', [])).toEqual({ mismatch: true });
  });

  it('compares exactly: decimals by value, NaN equal to NaN', () => {
    expect(wireEquals({ t: 'decimal', v: '1.50' }, { t: 'decimal', v: '1.5' })).toBe(true);
    expect(
      wireEquals({ t: 'int64', v: 9007199254740993n }, { t: 'int64', v: 9007199254740992n })
    ).toBe(false);
    expect(wireEquals({ t: 'float64', v: Number.NaN }, { t: 'float64', v: Number.NaN })).toBe(true);
    expect(wireEquals({ t: 'string', v: 'a' }, { t: 'enum', v: 'a' })).toBe(false);
    expect(wireEquals(undefined, undefined)).toBe(true);
    expect(wireEquals(undefined, { t: 'string', v: 'a' })).toBe(false);
  });
});

describe('RowEditSession (D7)', () => {
  it('shows the record states until the row loads, then loads it once', () => {
    const { show } = setup();
    expect(screen.getByText('Loading…')).toBeInTheDocument();
    show(frame('found', row(5)));
    expect(qtyInput().value).toBe('5');
    expect(screen.getByLabelText('Order')).toBeDisabled(); // the identity, from the scope
  });

  it('never overwrites a value: a row change shows the notice, and Reload loads it', async () => {
    const { show } = setup();
    show(frame('found', row(5)));
    show(frame('found', row(7)));
    expect(qtyInput().value).toBe('5');
    expect(
      await screen.findByText('This row has changed since it was loaded.')
    ).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Reload' }));
    await waitFor(() => {
      expect(qtyInput().value).toBe('7');
    });
    expect(screen.queryByText('This row has changed since it was loaded.')).toBeNull();
  });

  it('shows no notice for a row change the form already matches', async () => {
    const { show } = setup();
    show(frame('found', row(5)));
    fireEvent.change(qtyInput(), { target: { value: '7' } });
    show(frame('found', row(7)));
    await waitFor(() => {
      expect(screen.queryByText('This row has changed since it was loaded.')).toBeNull();
    });
  });

  it('after its own success, re-baselines to the row and follows it until the next edit', async () => {
    const { show, tracker } = setup();
    show(frame('found', row(5)));
    fireEvent.change(qtyInput(), { target: { value: '6' } });
    fireEvent.click(screen.getByRole('button', { name: 'Amend' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    expect(tracker.submits[0]?.['orderId']).toEqual({ t: 'string', v: 'O-1' });
    act(() => {
      tracker.emit({ phase: 'result', payload: {} });
    });
    // The servicer normalised the amend to 10 and the delta lands after the result: no warning.
    show(frame('found', row(10)));
    await waitFor(() => {
      expect(qtyInput().value).toBe('10');
    });
    expect(screen.queryByText('This row has changed since it was loaded.')).toBeNull();
    // An edit closes the window: the next change is a stated conflict again.
    fireEvent.change(qtyInput(), { target: { value: '11' } });
    show(frame('found', row(12)));
    expect(
      await screen.findByText('This row has changed since it was loaded.')
    ).toBeInTheDocument();
  });

  it('re-baselines to the row as of the result, not as of the submit', async () => {
    const { show, tracker } = setup();
    show(frame('found', row(5)));
    fireEvent.change(qtyInput(), { target: { value: '6' } });
    fireEvent.click(screen.getByRole('button', { name: 'Amend' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    show(frame('found', row(9))); // the delta lands while the command is in flight
    act(() => {
      tracker.emit({ phase: 'result', payload: {} });
    });
    await waitFor(() => {
      expect(qtyInput().value).toBe('9');
    });
  });

  it('keeps an unmapped value under keep, and returns it to its default under reset', async () => {
    for (const onSuccess of ['keep', 'reset'] as const) {
      const tracker = new FakeTracker();
      const view = { ...VIEW, form: { ...VIEW.form, onSuccess } } as unknown as ViewModel;
      const props = {
        view,
        command: COMMAND,
        tracker: tracker as unknown as CommandTracker,
        host: undefined,
        stale: false,
      };
      const r = render(<RowEditSession frame={frame('found', row(5))} {...props} />);
      fireEvent.change(screen.getByLabelText('Reason'), { target: { value: 'why' } });
      fireEvent.click(screen.getByRole('button', { name: 'Amend' }));
      await waitFor(() => {
        expect(tracker.submits).toHaveLength(1);
      });
      act(() => {
        tracker.emit({ phase: 'result', payload: {} });
      });
      await waitFor(() => {
        expect(screen.getByLabelText<HTMLInputElement>('Reason').value).toBe(
          onSuccess === 'keep' ? 'why' : ''
        );
      });
      r.unmount();
    }
  });

  it('does not reload during a resubmit in the follow window', async () => {
    const { show, tracker } = setup();
    show(frame('found', row(5)));
    fireEvent.click(screen.getByRole('button', { name: 'Amend' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    act(() => {
      tracker.emit({ phase: 'result', payload: {} });
    });
    fireEvent.click(await screen.findByRole('button', { name: 'Amend' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(2);
    });
    show(frame('found', row(8))); // in flight: no remount, so the form stays in flight
    expect(screen.getByRole('button', { name: /Amend/ })).toBeDisabled();
  });

  it('keeps a key field read-only, and blocks submit, when the scope cannot give its value', () => {
    const command: CommandDefinition = {
      ...COMMAND,
      params: [
        { id: 'orderId', type: 'int64', required: true, title: 'Order' },
        ...COMMAND.params.slice(1),
      ],
    };
    const tracker = new FakeTracker();
    render(
      <RowEditSession
        frame={{ ...frame('found', row(5)), scope: { orderId: 'not-a-number' } }}
        view={VIEW}
        command={command}
        tracker={tracker as unknown as CommandTracker}
        host={undefined}
        stale={false}
      />
    );
    expect(screen.getByLabelText('Order')).toBeDisabled();
    expect(screen.getByText('This form cannot name its row (orderId).')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Amend' })).toBeDisabled();
  });

  it('leaves an unconvertible cell empty rather than at the param default', async () => {
    const command: CommandDefinition = {
      ...COMMAND,
      params: COMMAND.params.map((p) => (p.id === 'qty' ? { ...p, default: 1 } : p)),
    };
    const tracker = new FakeTracker();
    render(
      <RowEditSession
        frame={frame('found', row('oops'))}
        view={VIEW}
        command={command}
        tracker={tracker as unknown as CommandTracker}
        host={undefined}
        stale={false}
      />
    );
    expect(qtyInput().value).toBe('');
    fireEvent.click(screen.getByRole('button', { name: 'Amend' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    expect(tracker.submits[0]?.['qty']).toBeUndefined();
  });

  it('keeps an unmapped field the user cleared empty after a success under keep', async () => {
    // A number field: cleared, it is absent from the wire (a string field would send ''), so only the
    // explicit empty override keeps it from coming back at its default.
    const command: CommandDefinition = {
      ...COMMAND,
      params: [...COMMAND.params, { id: 'lots', type: 'int64', title: 'Lots', default: 2 }],
    };
    const tracker = new FakeTracker();
    const r = render(
      <RowEditSession
        frame={frame('found', row(5))}
        view={VIEW}
        command={command}
        tracker={tracker as unknown as CommandTracker}
        host={undefined}
        stale={false}
      />
    );
    expect(screen.getByLabelText<HTMLInputElement>('Lots').value).toBe('2');
    fireEvent.change(screen.getByLabelText('Lots'), { target: { value: '' } });
    fireEvent.click(screen.getByRole('button', { name: 'Amend' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    act(() => {
      tracker.emit({ phase: 'result', payload: {} });
    });
    await waitFor(() => {
      expect(screen.getByText('Done.')).toBeInTheDocument();
    });
    expect(screen.getByLabelText<HTMLInputElement>('Lots').value).toBe('');
    // A row delta in the follow window reloads the form: the cleared field stays empty through it too.
    r.rerender(
      <RowEditSession
        frame={frame('found', row(10))}
        view={VIEW}
        command={command}
        tracker={tracker as unknown as CommandTracker}
        host={undefined}
        stale={false}
      />
    );
    await waitFor(() => {
      expect(qtyInput().value).toBe('10');
    });
    expect(screen.getByLabelText<HTMLInputElement>('Lots').value).toBe('');
  });

  it('blocks submit when the subscription is refused after the row loaded', () => {
    const { show } = setup();
    show(frame('found', row(5)));
    show({ ...frame('refused', undefined), refusal: 'not permitted' });
    expect(screen.getByText('This row is no longer available: not permitted')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Amend' })).toBeDisabled();
  });

  it('decodes a key scope with the server filter rules (a padded, signed int64)', () => {
    const command: CommandDefinition = {
      ...COMMAND,
      params: [
        { id: 'orderId', type: 'int64', required: true, title: 'Order' },
        ...COMMAND.params.slice(1),
      ],
    };
    const tracker = new FakeTracker();
    render(
      <RowEditSession
        frame={{
          ...frame('found', { key: '42', index: 0, fields: { orderId: 42, qty: 5 } } as PanelRow),
          scope: { orderId: ' +42 ' },
        }}
        view={VIEW}
        command={command}
        tracker={tracker as unknown as CommandTracker}
        host={undefined}
        stale={false}
      />
    );
    expect(screen.getByLabelText<HTMLInputElement>('Order').value).toBe('42');
    expect(screen.getByRole('button', { name: 'Amend' })).toBeEnabled();
  });

  it('follows a patch delivered in place to the same row object after its own success', async () => {
    const { show, tracker } = setup();
    const r = row(5);
    show(frame('found', r));
    fireEvent.click(screen.getByRole('button', { name: 'Amend' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    act(() => {
      tracker.emit({ phase: 'result', payload: {} });
    });
    r.fields['qty'] = 9; // PanelStore.apply patches the stored row object in place
    show(frame('found', r));
    await waitFor(() => {
      expect(qtyInput().value).toBe('9');
    });
    expect(screen.queryByText('This row has changed since it was loaded.')).toBeNull();
  });

  it('keeps the edits but blocks submit while the row is unconfirmed (loading after a gap)', () => {
    const { show } = setup();
    show(frame('found', row(5)));
    fireEvent.change(qtyInput(), { target: { value: '6' } });
    show(frame('loading', undefined));
    expect(qtyInput().value).toBe('6');
    expect(screen.getByText('Waiting for the row…')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Amend' })).toBeDisabled();
  });

  it('blocks submit when a key cell is not of its param type (a virtual table publish could not check)', () => {
    const command: CommandDefinition = {
      ...COMMAND,
      params: [
        { id: 'orderId', type: 'int64', required: true, title: 'Order' },
        ...COMMAND.params.slice(1),
      ],
    };
    const tracker = new FakeTracker();
    render(
      <RowEditSession
        frame={{
          ...frame('found', {
            key: '001',
            index: 0,
            fields: { orderId: '001', qty: 5 },
          } as PanelRow),
          scope: { orderId: '001' },
        }}
        view={VIEW}
        command={command}
        tracker={tracker as unknown as CommandTracker}
        host={undefined}
        stale={false}
      />
    );
    expect(
      screen.getByText("This form's key does not match its row's (orderId).")
    ).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Amend' })).toBeDisabled();
  });

  it('keeps a hidden draft an unmapped field held, across a success under keep', async () => {
    const command: CommandDefinition = {
      ...COMMAND,
      params: [
        ...COMMAND.params,
        { id: 'showNote', type: 'bool', title: 'Show note' },
        { id: 'note', type: 'int64', title: 'Note', visibleWhen: 'params.showNote', minimum: 10 },
      ],
    };
    const tracker = new FakeTracker();
    render(
      <RowEditSession
        frame={frame('found', row(5))}
        view={VIEW}
        command={command}
        tracker={tracker as unknown as CommandTracker}
        host={undefined}
        stale={false}
      />
    );
    fireEvent.click(screen.getByLabelText('Show note'));
    fireEvent.change(await screen.findByLabelText('Note'), { target: { value: '3' } }); // invalid (min 10)
    fireEvent.click(screen.getByLabelText('Show note')); // hide it: the draft is not on the wire
    fireEvent.click(screen.getByRole('button', { name: 'Amend' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    act(() => {
      tracker.emit({ phase: 'result', payload: {} });
    });
    await waitFor(() => {
      expect(screen.getByText('Done.')).toBeInTheDocument();
    });
    fireEvent.click(screen.getByLabelText('Show note'));
    expect(screen.getByLabelText<HTMLInputElement>('Note').value).toBe('3');
  });

  it('disables submit while the row is deleted', () => {
    const { show } = setup();
    show(frame('found', row(5)));
    show(frame('not-found', undefined));
    expect(screen.getByText('This row no longer exists.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Amend' })).toBeDisabled();
  });

  it('disables submit on a stale binding (the panel is badged for reload, D9)', () => {
    const { show } = setup();
    show(frame('found', row(5)), true);
    expect(screen.getByText('This form changed; reload it to submit.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Amend' })).toBeDisabled();
  });

  it('leaves a value too large to load exactly empty, and says so', () => {
    const { show } = setup();
    show(frame('found', row(2 ** 60)));
    expect(qtyInput().value).toBe('');
    expect(screen.getByText('Qty: too large to load exactly; re-enter it.')).toBeInTheDocument();
  });

  it('raises a reject through the host', async () => {
    const notices: FormNotice[] = [];
    const { show, tracker } = setup({ notify: (n) => notices.push(n) });
    show(frame('found', row(5)));
    fireEvent.click(screen.getByRole('button', { name: 'Amend' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    act(() => {
      tracker.emit({ phase: 'reject', code: 'V', message: 'no', fieldErrors: [] });
    });
    expect(notices).toHaveLength(1);
  });
});
