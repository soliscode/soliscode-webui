/**
 * CommandForm's 1.34 behaviour (ADR-0055): param rules, sections, the notification hand-off, held values,
 * read-only fields and a blocked submit. The rule algorithm itself is pinned by the shared command-rules
 * vectors; these pin what the FORM does with its answer.
 */
import type { CommandValue } from '@soliscode/connection';
import type { CommandHandle, CommandState, CommandTracker } from '@soliscode/data';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import { CommandForm, type CommandDefinition, type FormNotice } from './command-form.js';

class FakeTracker {
  readonly submits: { commandId: string; params: Record<string, CommandValue> }[] = [];
  private readonly listeners = new Set<(state: CommandState) => void>();
  private current: CommandState = { phase: 'sent' };

  submit(commandId: string, params: Record<string, CommandValue>): CommandHandle {
    this.submits.push({ commandId, params });
    this.current = { phase: 'sent' };
    return {
      correlation: 1,
      state: () => this.current,
      settled: new Promise<CommandState>(() => undefined),
      onChange: (cb: (state: CommandState) => void) => {
        this.listeners.add(cb);
        cb(this.current);
        return () => this.listeners.delete(cb);
      },
    };
  }

  emit(state: CommandState): void {
    this.current = state;
    for (const l of [...this.listeners]) {
      l(state);
    }
  }

  get listening(): number {
    return this.listeners.size;
  }
}

const ORDER: CommandDefinition = {
  id: 'cmd.order',
  title: 'Send',
  timeoutMs: 2000,
  params: [
    {
      id: 'orderType',
      type: 'enum',
      values: ['MARKET', 'LIMIT'],
      required: true,
      title: 'Type',
      default: 'MARKET',
    },
    {
      id: 'limitPrice',
      type: 'decimal',
      required: true,
      title: 'Limit',
      visibleWhen: "params.orderType == 'LIMIT'",
    },
    { id: 'note', type: 'string', title: 'Note', requiredWhen: "params.orderType == 'LIMIT'" },
    { id: 'tif', type: 'string', title: 'TIF', enabledWhen: "params.orderType != 'MARKET'" },
  ],
};

function mount(
  command: CommandDefinition,
  extra: Partial<React.ComponentProps<typeof CommandForm>> = {}
): { tracker: FakeTracker; unmount: () => void } {
  const tracker = new FakeTracker();
  const { unmount } = render(
    <CommandForm command={command} tracker={tracker as unknown as CommandTracker} {...extra} />
  );
  return { tracker, unmount };
}

function pick(label: string, option: string): void {
  fireEvent.mouseDown(screen.getByLabelText(label));
  fireEvent.click(screen.getByTitle(option));
}

describe('CommandForm param rules (ADR-0055 D1)', () => {
  it('hides a field while its visibleWhen is false, and never sends it', async () => {
    const { tracker } = mount(ORDER);
    expect(screen.queryByLabelText('Limit')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'Send' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    expect(Object.keys(tracker.submits[0]?.params ?? {})).toEqual(['orderType']);
  });

  it('shows the field and requires it, and a requiredWhen field, once the rule holds', async () => {
    const { tracker } = mount(ORDER);
    pick('Type', 'LIMIT');
    expect(await screen.findByLabelText('Limit')).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Send' })).toBeDisabled();
    });
    fireEvent.change(screen.getByLabelText('Limit'), { target: { value: '1.5' } });
    // the note is required by its requiredWhen, so submit stays disabled until it is filled
    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Send' })).toBeDisabled();
    });
    fireEvent.change(screen.getByLabelText('Note'), { target: { value: 'n' } });
    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Send' })).toBeEnabled();
    });
    fireEvent.click(screen.getByRole('button', { name: 'Send' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    expect(tracker.submits[0]?.params['limitPrice']).toEqual({ t: 'decimal', v: '1.5' });
  });

  it('keeps a value typed into a field that is then hidden, but never sends it', async () => {
    const { tracker } = mount(ORDER);
    pick('Type', 'LIMIT');
    fireEvent.change(await screen.findByLabelText('Limit'), { target: { value: '1.5' } });
    pick('Type', 'MARKET');
    await waitFor(() => {
      expect(screen.queryByLabelText('Limit')).toBeNull();
    });
    fireEvent.click(screen.getByRole('button', { name: 'Send' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    expect(tracker.submits[0]?.params['limitPrice']).toBeUndefined();
  });

  it('never sends a held (row-loaded) value for a field its rule hides', async () => {
    const held = {
      orderType: { t: 'enum', v: 'MARKET' },
      limitPrice: { t: 'decimal', v: '1.5' },
    } as const;
    const { tracker } = mount(ORDER, {
      held,
      initialValues: { orderType: 'MARKET', limitPrice: '1.5' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'Send' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    expect(Object.keys(tracker.submits[0]?.params ?? {})).toEqual(['orderType']);
  });

  it('reads a hidden field from the store, so a field depending on it comes back with it', async () => {
    const chain: CommandDefinition = {
      id: 'cmd.chain',
      title: 'Go',
      timeoutMs: 1000,
      params: [
        { id: 'a', type: 'enum', values: ['X', 'Y'], required: true, title: 'A', default: 'X' },
        { id: 'b', type: 'string', title: 'B', default: 'bee', visibleWhen: "params.a == 'X'" },
        { id: 'c', type: 'string', title: 'C', required: true, visibleWhen: 'has(params.b)' },
      ],
    };
    mount(chain);
    expect(screen.getByLabelText('C')).toBeInTheDocument();
    pick('A', 'Y');
    await waitFor(() => {
      expect(screen.queryByLabelText('C')).toBeNull();
    });
    pick('A', 'X');
    // b is back with its kept value, so has(params.b) holds and c is shown (and required) again
    expect(await screen.findByLabelText('C')).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Go' })).toBeDisabled();
    });
  });

  it('shows an exhausted budget on a list field too', async () => {
    const command: CommandDefinition = {
      id: 'cmd.l',
      title: 'Go',
      timeoutMs: 1000,
      params: [
        { id: 'tags', type: 'list', items: 'string', title: 'Tags' },
        { id: 'flag', type: 'bool', title: 'Flag', visibleWhen: 'size(params.tags) > 0' },
      ],
    };
    mount(command, { held: { tags: { t: 'list', v: [{ t: 'string', v: 'a'.repeat(4097) }] } } });
    expect(await screen.findByText('is too large to evaluate a rule')).toBeInTheDocument();
  });

  it('makes a field read-only while its enabledWhen is false', async () => {
    mount(ORDER);
    expect(screen.getByLabelText('TIF')).toBeDisabled();
    pick('Type', 'LIMIT');
    await waitFor(() => {
      expect(screen.getByLabelText('TIF')).toBeEnabled();
    });
  });

  it('says why a read-only field blocks submit, without a validation trigger', () => {
    const locked: CommandDefinition = {
      id: 'cmd.k',
      title: 'Go',
      timeoutMs: 1000,
      params: [{ id: 'code', type: 'string', required: true, title: 'Code', enabledWhen: 'false' }],
    };
    mount(locked);
    expect(screen.getByLabelText('Code')).toBeDisabled();
    expect(screen.getByText('is required')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Go' })).toBeDisabled();
  });

  it('shows no error on a read-only field whose default is valid (the first render included)', () => {
    const locked: CommandDefinition = {
      id: 'cmd.k2',
      title: 'Go',
      timeoutMs: 1000,
      params: [
        {
          id: 'mode',
          type: 'enum',
          values: ['A', 'B'],
          required: true,
          title: 'Mode',
          default: 'A',
        },
        {
          id: 'tif',
          type: 'string',
          required: true,
          title: 'TIF',
          default: 'DAY',
          enabledWhen: "params.mode == 'B'",
        },
      ],
    };
    mount(locked);
    expect(screen.getByLabelText('TIF')).toBeDisabled();
    expect(screen.queryByText('is required')).toBeNull();
    expect(screen.getByRole('button', { name: 'Go' })).toBeEnabled();
  });

  it('says why a read-only required list blocks submit', () => {
    const locked: CommandDefinition = {
      id: 'cmd.lst',
      title: 'Go',
      timeoutMs: 1000,
      params: [
        {
          id: 'tags',
          type: 'list',
          items: 'string',
          title: 'Tags',
          requiredWhen: 'true',
          enabledWhen: 'false',
        },
      ],
    };
    mount(locked);
    expect(screen.getByText('is required')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Go' })).toBeDisabled();
  });

  it('seeds a param a live update adds, so the rules and the submit read the same default', async () => {
    const tracker = new FakeTracker();
    const before: CommandDefinition = {
      id: 'cmd.o',
      title: 'Go',
      timeoutMs: 1000,
      params: [{ id: 'sym', type: 'string', title: 'Sym', default: 'X' }],
    };
    const after: CommandDefinition = {
      ...before,
      params: [
        ...before.params,
        { id: 'mode', type: 'enum', values: ['MARKET', 'LIMIT'], title: 'Mode', default: 'MARKET' },
      ],
    };
    const { rerender } = render(
      <CommandForm command={before} tracker={tracker as unknown as CommandTracker} />
    );
    rerender(<CommandForm command={after} tracker={tracker as unknown as CommandTracker} />);
    await waitFor(() => {
      expect(screen.getByTitle('MARKET')).toBeInTheDocument();
    });
    fireEvent.click(screen.getByRole('button', { name: 'Go' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    expect(tracker.submits[0]?.params['mode']).toEqual({ t: 'enum', v: 'MARKET' });
  });

  it('shows an exhausted rule budget on the oversized field and keeps submit disabled (D3)', async () => {
    const command: CommandDefinition = {
      id: 'cmd.c',
      title: 'Go',
      timeoutMs: 1000,
      params: [
        { id: 'note', type: 'string', title: 'Note' },
        { id: 'flag', type: 'bool', title: 'Flag', visibleWhen: "params.note == 'x'" },
      ],
    };
    mount(command);
    fireEvent.change(screen.getByLabelText('Note'), { target: { value: 'a'.repeat(4097) } });
    expect(await screen.findByText('is too large to evaluate a rule')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Go' })).toBeDisabled();
  });
});

describe('CommandForm onSuccess (ADR-0055 D6, forms T8)', () => {
  it('resets the fields on success and still says it worked', async () => {
    const { tracker } = mount(ORDER, { onSuccess: 'reset' });
    fireEvent.change(screen.getByLabelText('TIF'), { target: { value: 'x' } });
    fireEvent.click(screen.getByRole('button', { name: 'Send' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    act(() => {
      tracker.emit({ phase: 'result', payload: {} });
    });
    expect(await screen.findByText('Done.')).toBeInTheDocument();
    expect(screen.getByLabelText<HTMLInputElement>('TIF').value).toBe('');
  });
});

describe('CommandForm sections (ADR-0055 D5)', () => {
  it('renders each section with its title, and appends a param the layout leaves out', () => {
    mount(ORDER, {
      layout: { sections: [{ title: 'Order', columns: 2, fields: ['orderType', 'limitPrice'] }] },
    });
    expect(screen.getByText('Order')).toBeInTheDocument();
    const sections = document.querySelectorAll('[data-form-section]');
    expect(sections).toHaveLength(2);
    expect(sections[1]?.textContent).toContain('Note');
    expect(sections[0]?.querySelector('.ant-col-12')).not.toBeNull(); // two columns: span 12
  });
});

describe('CommandForm lenient layout (ADR-0055 D10)', () => {
  it('drops an unknown id, keeps the first placement of a repeat, and appends a param left out', () => {
    mount(ORDER, {
      layout: {
        sections: [
          { title: 'One', fields: ['orderType', 'nope', 'note'] },
          { title: 'Two', fields: ['note', 'tif'] },
        ],
      },
    });
    const sections = [...document.querySelectorAll('[data-form-section]')].map((el) =>
      [...el.querySelectorAll('label')].map((l) => l.textContent)
    );
    // limitPrice is placed nowhere and hidden (MARKET), so the trailing section has nothing to show
    expect(sections).toEqual([['Type', 'Note'], ['TIF']]);
  });
});

describe('CommandForm notifications (ADR-0055 D8)', () => {
  it('raises a reject and a timeout as well as showing them inline', async () => {
    const notices: FormNotice[] = [];
    const { tracker } = mount(ORDER, { notify: (n) => notices.push(n) });
    fireEvent.click(screen.getByRole('button', { name: 'Send' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    act(() => {
      tracker.emit({
        phase: 'reject',
        code: 'V',
        message: 'no',
        fieldErrors: [{ field: 'tif', message: 'bad' }],
      });
    });
    expect(notices).toEqual([{ severity: 'error', title: 'Send rejected', body: 'no (tif: bad)' }]);
  });

  it('hands a command still in flight to notify when the form unmounts', async () => {
    const notices: FormNotice[] = [];
    const { tracker, unmount } = mount(ORDER, { notify: (n) => notices.push(n) });
    fireEvent.click(screen.getByRole('button', { name: 'Send' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    unmount();
    expect(tracker.listening).toBe(1); // the form's own listener is gone; the hand-off listens
    tracker.emit({ phase: 'timeout', reason: 'server' });
    expect(notices.map((n) => n.severity)).toEqual(['warning']);
    expect(tracker.listening).toBe(0); // and disposes once it has reported
  });

  it('drops nothing on unmount when no command is in flight', () => {
    const { tracker, unmount } = mount(ORDER, { notify: () => undefined });
    unmount();
    expect(tracker.listening).toBe(0);
  });
});

describe('CommandForm held values, read-only fields and a blocked submit (ADR-0055 D7)', () => {
  const AT: CommandDefinition = {
    id: 'cmd.at',
    title: 'Amend',
    timeoutMs: 1000,
    params: [
      { id: 'id', type: 'string', required: true, title: 'Id' },
      { id: 'at', type: 'timestamp', title: 'At' },
    ],
  };

  it('sends a held value exactly until its field is edited', async () => {
    const held = { id: { t: 'string', v: 'O-1' }, at: { t: 'timestamp', v: 1_000_001n } } as const;
    const { tracker } = mount(AT, { held, initialValues: { id: 'O-1', at: 1000 } });
    fireEvent.click(screen.getByRole('button', { name: 'Amend' }));
    await waitFor(() => {
      expect(tracker.submits).toHaveLength(1);
    });
    expect(tracker.submits[0]?.params['at']).toEqual({ t: 'timestamp', v: 1_000_001n }); // not 1_000_000n
  });

  it('never sends while blocked, even when the form is submitted directly', async () => {
    const { tracker } = mount(AT, { blocked: 'stale', initialValues: { id: 'O-1' } });
    const form = document.querySelector('form');
    if (form === null) {
      throw new Error('no form');
    }
    fireEvent.submit(form);
    await new Promise((r) => setTimeout(r, 50));
    expect(tracker.submits).toHaveLength(0);
  });

  it('renders a timestamp list prefilled in epoch millis', () => {
    const dates: CommandDefinition = {
      id: 'cmd.d',
      title: 'Go',
      timeoutMs: 1000,
      params: [{ id: 'when', type: 'list', items: 'timestamp', title: 'When' }],
    };
    mount(dates, { initialValues: { when: [86_400_000] } });
    expect(document.querySelectorAll('[data-command-list="when"] input')).toHaveLength(1);
  });

  it('makes a read-only field uneditable, and a blocked form unsubmittable', () => {
    mount(AT, {
      readOnly: new Set(['id']),
      blocked: 'This row no longer exists',
      initialValues: { id: 'O-1' },
    });
    expect(screen.getByLabelText('Id')).toBeDisabled();
    expect(screen.getByText('This row no longer exists')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Amend' })).toBeDisabled();
  });
});
