import { describe, expect, it, vi } from 'vitest';

import type { CommandDefinition, ClientNotification } from '@soliscode/components';
import type { CommandState, CommandTracker } from '@soliscode/data';
import { compile } from '@soliscode/expr';
import type { ViewTypeDeclaration } from '@soliscode/panel-sdk';

import type { ViewModel } from './interpreter.js';
import {
  CLOSED_TEXT,
  GESTURE_TEXT,
  STALE_TEXT,
  mountCommands,
  mountKeyOf,
  type PackCommandServices,
} from './pack-commands.js';

// ADR-0048 D2/D3 (#299): a pack view's `ctx.commands`, unit by unit. The pack view test proves the
// wiring (the contract split, the latch before dispose); this proves each fence and each outcome.

const ORDER: CommandDefinition = {
  id: 'cmd.limitOrder',
  title: 'Limit order',
  timeoutMs: 1_000,
  unknownOutcomeGuidance: 'Check the blotter before resubmitting.',
  params: [
    { id: 'symbol', type: 'string', required: true },
    { id: 'side', type: 'enum', values: ['BUY', 'SELL'], required: true },
    { id: 'price', type: 'decimal', required: true },
    { id: 'qty', type: 'int64', required: true },
  ],
};

const VIEW_TYPE = {
  type: 'probe.ladder',
  name: 'ladder',
  title: 'Ladder',
  data: { mode: 'rows', window: 10 },
  slots: {},
  options: [],
  settings: [],
  commands: [
    {
      id: 'buy',
      title: 'Buy at a price',
      params: [
        { id: 'symbol', type: 'string' },
        { id: 'price', type: 'decimal' },
        { id: 'quantity', type: 'decimal' },
      ],
    },
    { id: 'sell', title: 'Sell at a price', params: [{ id: 'symbol', type: 'string' }] },
  ],
} as const satisfies ViewTypeDeclaration;

const BUY_BIND = {
  symbol: compile('intent.symbol'),
  price: compile('intent.price'),
  qty: compile('intent.quantity'),
  side: compile("'BUY'"),
};

const VIEW: ViewModel = {
  id: 'v',
  type: 'probe.ladder',
  table: 'book',
  commands: { buy: { command: 'cmd.limitOrder', bind: BUY_BIND } },
} as unknown as ViewModel;

const PARAMS = { symbol: 'SYM', price: '101.25', quantity: '3' };

function tracker(state: CommandState): Pick<CommandTracker, 'submit'> & {
  submit: ReturnType<typeof vi.fn>;
} {
  return {
    submit: vi.fn().mockReturnValue({
      correlation: 1,
      state: () => ({ phase: 'sent' }),
      onChange: () => () => undefined,
      settled: Promise.resolve(state),
    }),
  };
}

function setup(
  state: CommandState = { phase: 'result', payload: {} } as unknown as CommandState,
  over: Partial<PackCommandServices> = {}
): {
  mounted: ReturnType<typeof mountCommands>;
  submit: ReturnType<typeof vi.fn>;
  notes: ClientNotification[];
  live: { key: string | undefined; pending: boolean };
} {
  const t = tracker(state);
  const notes: ClientNotification[] = [];
  const live = { key: 'K' as string | undefined, pending: false };
  const mounted = mountCommands(VIEW_TYPE, VIEW, 'K', {
    getCommand: (id) => (id === ORDER.id ? ORDER : undefined),
    getTracker: () => t,
    raiseNotification: (n) => notes.push(n),
    liveMountKey: () => live.key,
    pendingReload: () => live.pending,
    ...over,
  });
  return { mounted, submit: t.submit, notes, live };
}

describe('available', () => {
  it('is true for a declared, mapped intent whose command exists, and false otherwise', () => {
    const { mounted } = setup();
    expect(mounted.commands.available('buy')).toBe(true);
    expect(mounted.commands.available('sell')).toBe(false); // declared, not mapped
    expect(mounted.commands.available('cancel')).toBe(false); // not declared
  });

  it('is false for a mapping whose command the catalog did not have at mount', () => {
    const { mounted } = setup(undefined, { getCommand: () => undefined });
    expect(mounted.commands.available('buy')).toBe(false);
  });
});

describe('send: the binding and the submit', () => {
  it('evaluates each bind over `intent` and submits the converted params', async () => {
    const { mounted, submit, notes } = setup();
    expect(await mounted.commands.send('buy', PARAMS)).toEqual({ status: 'done' });
    expect(submit).toHaveBeenCalledTimes(1);
    const [id, params] = submit.mock.calls[0] as [string, Record<string, unknown>];
    expect(id).toBe('cmd.limitOrder');
    expect(params).toEqual({
      symbol: { t: 'string', v: 'SYM' },
      side: { t: 'enum', v: 'BUY' },
      price: { t: 'decimal', v: '101.25' },
      qty: { t: 'int64', v: 3n },
    });
    expect(notes).toEqual([]); // success is silent
  });

  it('a value the COMMAND refuses is not sent (a fractional qty for an int64)', async () => {
    const { mounted, submit, notes } = setup();
    const outcome = await mounted.commands.send('buy', { ...PARAMS, quantity: '1.5' });
    expect(outcome.status).toBe('not-sent');
    expect(submit).not.toHaveBeenCalled();
    expect(notes[0]?.title).toBe('Buy at a price: not applied');
  });

  it('params that do not match the intent are not sent, and never reach a bind', async () => {
    const { mounted, submit } = setup();
    expect(await mounted.commands.send('buy', { ...PARAMS, price: 101.25 })).toEqual({
      status: 'not-sent',
      message: "'price' must be a plain decimal string of at most 64 characters",
    });
    expect(await mounted.commands.send('buy', { ...PARAMS, extra: 'x' })).toEqual({
      status: 'not-sent',
      message: "'extra' is not a param of this intent",
    });
    expect(submit).not.toHaveBeenCalled();
  });

  it('reads each param once, as an own property, before any expression runs', async () => {
    const { mounted } = setup();
    let reads = 0;
    const params = {
      symbol: 'SYM',
      price: '1',
      get quantity(): string {
        reads += 1;
        return '2';
      },
    };
    await mounted.commands.send('buy', params);
    // Once by the params check and once by the copy: never by an application expression.
    expect(reads).toBe(2);
  });

  it('a bind that resolves to undefined is not sent', async () => {
    const view = {
      ...VIEW,
      commands: {
        buy: { command: 'cmd.limitOrder', bind: { ...BUY_BIND, qty: compile('intent.nope') } },
      },
    } as unknown as ViewModel;
    const notes: ClientNotification[] = [];
    const t = tracker({ phase: 'result', payload: {} } as unknown as CommandState);
    const mounted = mountCommands(VIEW_TYPE, view, 'K', {
      getCommand: () => ORDER,
      getTracker: () => t,
      raiseNotification: (n) => notes.push(n),
      liveMountKey: () => 'K',
      pendingReload: () => false,
    });
    expect(await mounted.commands.send('buy', PARAMS)).toEqual({
      status: 'not-sent',
      message: "'qty' could not be bound",
    });
    expect(t.submit).not.toHaveBeenCalled();
    expect(notes).toHaveLength(1);
  });

  it('an unmapped or undeclared intent is not sent', async () => {
    const { mounted, submit } = setup();
    expect((await mounted.commands.send('sell', { symbol: 'S' })).status).toBe('not-sent');
    expect((await mounted.commands.send('cancel', {})).status).toBe('not-sent');
    expect(submit).not.toHaveBeenCalled();
  });

  it('no tracker (disconnected) is not sent', async () => {
    const { mounted } = setup(undefined, { getTracker: () => null });
    expect(await mounted.commands.send('buy', PARAMS)).toEqual({
      status: 'not-sent',
      message: 'Not connected.',
    });
  });
});

describe('send: the outcome', () => {
  it('a rejection is refused, field errors flattened in, and raised as a notification', async () => {
    const { mounted, notes } = setup({
      phase: 'reject',
      code: 'POSITION_LIMIT',
      message: 'order rejected',
      fieldErrors: [{ field: 'qty', message: 'exceeds the position limit of 100' }],
    });
    const outcome = {
      status: 'refused',
      message: 'order rejected (qty: exceeds the position limit of 100)',
    };
    expect(await mounted.commands.send('buy', PARAMS)).toEqual(outcome);
    expect(notes).toEqual([
      { severity: 'warning', title: 'Buy at a price: not applied', body: outcome.message },
    ]);
  });

  it("a timeout is unknown, with the command's guidance", async () => {
    const { mounted, notes } = setup({ phase: 'timeout', reason: 'server' });
    expect(await mounted.commands.send('buy', PARAMS)).toEqual({
      status: 'unknown',
      message: 'Check the blotter before resubmitting.',
    });
    expect(notes).toHaveLength(1);
  });
});

describe('the fences', () => {
  it('the latch: once closed, nothing is available and nothing sends, for good', async () => {
    const { mounted, submit, notes } = setup();
    mounted.close();
    expect(mounted.commands.available('buy')).toBe(false);
    expect(await mounted.commands.send('buy', PARAMS)).toEqual({
      status: 'not-sent',
      message: CLOSED_TEXT,
    });
    expect(submit).not.toHaveBeenCalled();
    expect(notes[0]?.body).toBe(CLOSED_TEXT);
  });

  it('a live key that differs from the mount key makes the mount stale', async () => {
    const { mounted, submit, live } = setup();
    live.key = 'K2';
    expect(mounted.commands.available('buy')).toBe(false);
    expect(await mounted.commands.send('buy', PARAMS)).toEqual({
      status: 'not-sent',
      message: STALE_TEXT,
    });
    expect(submit).not.toHaveBeenCalled();
  });

  it('a view gone from the live model is stale', async () => {
    const { mounted, live } = setup();
    live.key = undefined;
    expect((await mounted.commands.send('buy', PARAMS)).status).toBe('not-sent');
  });

  it('a panel pending reload is stale even with an unchanged key', async () => {
    const { mounted, submit, live } = setup();
    live.pending = true;
    expect(mounted.commands.available('buy')).toBe(false);
    expect(await mounted.commands.send('buy', PARAMS)).toEqual({
      status: 'not-sent',
      message: STALE_TEXT,
    });
    expect(submit).not.toHaveBeenCalled();
  });
});

describe('mountKeyOf: what a mount depends on', () => {
  const model = (
    over: { commands?: Map<string, CommandDefinition>; tables?: Map<string, unknown> } = {}
  ) => ({
    commands: over.commands ?? new Map([[ORDER.id, ORDER]]),
    tables: over.tables ?? new Map<string, unknown>([['book', { id: 'book', columns: ['price'] }]]),
  });
  const key = mountKeyOf(VIEW, model());

  it('ignores the title', () => {
    expect(mountKeyOf({ ...VIEW, title: 'Renamed' }, model())).toBe(key);
  });

  it.each<[string, ViewModel]>([
    ['the table', { ...VIEW, table: 'other' }],
    ['the bind', { ...VIEW, bind: { price: 'p2' } }],
    ['the options', { ...VIEW, options: { levels: 7 } }],
    [
      'the mapping',
      {
        ...VIEW,
        commands: {
          buy: { command: 'cmd.limitOrder', bind: { ...BUY_BIND, side: compile("'SELL'") } },
        },
      },
    ],
  ])('changes with %s', (_what, changed) => {
    expect(mountKeyOf(changed, model())).not.toBe(key);
  });

  it('changes with a mapped command’s definition', () => {
    const tighter = { ...ORDER, timeoutMs: 2_000 };
    expect(mountKeyOf(VIEW, model({ commands: new Map([[ORDER.id, tighter]]) }))).not.toBe(key);
  });

  it('ignores the bound table: an added column badges nothing, so it must fence nothing (round 5)', () => {
    const wider = new Map<string, unknown>([['book', { id: 'book', columns: ['price', 'extra'] }]]);
    expect(mountKeyOf(VIEW, model({ tables: wider }))).toBe(key);
  });

  it('changes when a mapped command is gone (the role filter dropped it)', () => {
    expect(mountKeyOf(VIEW, model({ commands: new Map() }))).not.toBe(key);
  });
});

describe('a send outside a user gesture (round 5, N8)', () => {
  it('is refused where the browser reports activation, and allowed while it is active', async () => {
    const activation = { isActive: false };
    vi.stubGlobal('navigator', { userActivation: activation });
    try {
      const { mounted, submit } = setup();
      expect(await mounted.commands.send('buy', PARAMS)).toEqual({
        status: 'not-sent',
        message: GESTURE_TEXT,
      });
      expect(submit).not.toHaveBeenCalled();
      activation.isActive = true;
      expect(await mounted.commands.send('buy', PARAMS)).toEqual({ status: 'done' });
    } finally {
      vi.unstubAllGlobals();
    }
  });
});
