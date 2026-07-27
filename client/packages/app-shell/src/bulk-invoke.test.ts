import type { ClientNotification, CommandDefinition } from '@soliscode/components';
import type { CommandValue } from '@soliscode/connection';
import type { CommandHandle, CommandState, CommandTracker } from '@soliscode/data';
import { compile, type CompiledExpr } from '@soliscode/expr';
import { describe, expect, it, vi } from 'vitest';

import { collectArrayBulkValues, invokeBulkPerRow, summarize } from './bulk-invoke.js';

const command: CommandDefinition = {
  id: 'cmd.order',
  title: 'Order',
  timeoutMs: 1000,
  params: [
    { id: 'symbol', type: 'string', required: true },
    { id: 'qty', type: 'int64', required: true },
  ],
};

/** A fake tracker: each submit settles (async) at the state `outcome(index)` returns, recording params +
 *  the submit options (for the bulk group id) + the peak number of concurrently in-flight submissions. */
function fakeTracker(outcome: (index: number) => CommandState): {
  tracker: CommandTracker;
  submissions: { id: string; params: Record<string, CommandValue>; groupId?: string }[];
  peak: () => number;
} {
  const submissions: { id: string; params: Record<string, CommandValue>; groupId?: string }[] = [];
  let inFlight = 0;
  let peak = 0;
  const submit = (
    id: string,
    params: Record<string, CommandValue>,
    options: { timeoutMs: number; groupId?: string }
  ): CommandHandle => {
    const index = submissions.length;
    submissions.push({ id, params, groupId: options.groupId });
    inFlight += 1;
    peak = Math.max(peak, inFlight);
    const settled = new Promise<CommandState>((resolve) => {
      setTimeout(() => {
        inFlight -= 1;
        resolve(outcome(index));
      }, 0);
    });
    return {
      correlation: index,
      state: () => ({ phase: 'sent' }),
      onChange: () => () => undefined,
      settled,
    };
  };
  return {
    tracker: { submit } as unknown as CommandTracker,
    submissions,
    peak: () => peak,
  };
}

function rowsOf(...symbols: string[]): Record<string, unknown>[] {
  return symbols.map((symbol) => ({ symbol, key: symbol }));
}

const bindSymbolQty: Record<string, CompiledExpr> = {
  symbol: compile('row.symbol'),
  qty: compile('1'),
};

const result: CommandState = { phase: 'result', payload: {} };

describe('invokeBulkPerRow', () => {
  it('submits one command per selected row, binding each row, and summarizes success', async () => {
    const fake = fakeTracker(() => result);
    const raise = vi.fn<(n: ClientNotification) => void>();
    await invokeBulkPerRow(command, bindSymbolQty, {}, rowsOf('AAA', 'BBB'), 2, {
      tracker: fake.tracker,
      raise,
    });
    expect(fake.submissions.map((s) => s.params['symbol'])).toEqual([
      { t: 'string', v: 'AAA' },
      { t: 'string', v: 'BBB' },
    ]);
    expect(raise).toHaveBeenCalledTimes(1);
    expect(raise.mock.calls[0]?.[0]).toMatchObject({
      severity: 'success',
      title: 'Order: 2 of 2 submitted',
    });
  });

  it('tags every submission of one fan-out with a single shared group id (#67 slice 4)', async () => {
    const fake = fakeTracker(() => result);
    const raise = vi.fn<(n: ClientNotification) => void>();
    await invokeBulkPerRow(command, bindSymbolQty, {}, rowsOf('AAA', 'BBB', 'CCC'), 3, {
      tracker: fake.tracker,
      raise,
    });
    const groups = fake.submissions.map((s) => s.groupId);
    expect(groups).toHaveLength(3);
    expect(new Set(groups).size).toBe(1); // all three share ONE group id
    expect(groups[0]).toBeTruthy(); // and it is a real (non-empty) id
  });

  it('summarizes a partial failure (result / reject / timeout) as a warning', async () => {
    const outcomes: CommandState[] = [
      result,
      { phase: 'reject', code: 'BAD', message: 'no', fieldErrors: [] },
      { phase: 'timeout', reason: 'server' },
    ];
    const fake = fakeTracker((i) => outcomes[i] ?? result);
    const raise = vi.fn<(n: ClientNotification) => void>();
    await invokeBulkPerRow(command, bindSymbolQty, {}, rowsOf('AAA', 'BBB', 'CCC'), 3, {
      tracker: fake.tracker,
      raise,
    });
    expect(fake.submissions).toHaveLength(3);
    expect(raise.mock.calls[0]?.[0]).toMatchObject({
      severity: 'warning',
      title: 'Order: 1 of 3 submitted',
      body: '1 succeeded, 1 rejected, 1 timed out. Bulk actions are not retried automatically.',
    });
  });

  it('preflights every row and submits NOTHING when one row cannot resolve a bind', async () => {
    const fake = fakeTracker(() => result);
    const raise = vi.fn<(n: ClientNotification) => void>();
    // `row.missing` is undefined for every row → the group aborts before any submission.
    await invokeBulkPerRow(
      command,
      { symbol: compile('row.missing'), qty: compile('1') },
      {},
      rowsOf('AAA', 'BBB'),
      2,
      { tracker: fake.tracker, raise }
    );
    expect(fake.submissions).toHaveLength(0);
    expect(raise).toHaveBeenCalledTimes(1);
    expect(raise.mock.calls[0]?.[0]).toMatchObject({
      severity: 'warning',
      title: 'Order: not submitted',
    });
  });

  it('preflights validation and submits nothing when a bound value is the wrong type', async () => {
    const fake = fakeTracker(() => result);
    const raise = vi.fn<(n: ClientNotification) => void>();
    // qty binds to a non-integer literal → the int64 contract rejects it → abort.
    await invokeBulkPerRow(
      command,
      { symbol: compile('row.symbol'), qty: compile("'abc'") },
      {},
      rowsOf('AAA'),
      1,
      { tracker: fake.tracker, raise }
    );
    expect(fake.submissions).toHaveLength(0);
    expect(raise.mock.calls[0]?.[0]).toMatchObject({
      severity: 'warning',
      title: 'Order: not submitted',
    });
  });

  it('aborts (submits nothing) when fewer rows resolve than are selected', async () => {
    const fake = fakeTracker(() => result);
    const raise = vi.fn<(n: ClientNotification) => void>();
    // 2 rows selected, but only 1 resolved its values (the other scrolled out of the loaded window).
    await invokeBulkPerRow(command, bindSymbolQty, {}, rowsOf('AAA'), 2, {
      tracker: fake.tracker,
      raise,
    });
    expect(fake.submissions).toHaveLength(0);
    expect(raise).toHaveBeenCalledTimes(1);
    expect(raise.mock.calls[0]?.[0]).toMatchObject({
      severity: 'warning',
      title: 'Order: not submitted',
    });
  });

  it('aborts with a warning when the only selected row is unreadable (count=1, rows=0)', async () => {
    const fake = fakeTracker(() => result);
    const raise = vi.fn<(n: ClientNotification) => void>();
    await invokeBulkPerRow(command, bindSymbolQty, {}, [], 1, { tracker: fake.tracker, raise });
    expect(fake.submissions).toHaveLength(0);
    expect(raise).toHaveBeenCalledTimes(1);
    expect(raise.mock.calls[0]?.[0]).toMatchObject({
      severity: 'warning',
      title: 'Order: not submitted',
    });
  });

  it('caps concurrency at 8 in-flight submissions', async () => {
    const fake = fakeTracker(() => result);
    const raise = vi.fn<(n: ClientNotification) => void>();
    await invokeBulkPerRow(
      command,
      bindSymbolQty,
      {},
      rowsOf(...Array.from({ length: 20 }, (_, i) => `S${String(i)}`)),
      20,
      { tracker: fake.tracker, raise }
    );
    expect(fake.submissions).toHaveLength(20);
    expect(fake.peak()).toBeLessThanOrEqual(8);
    expect(fake.peak()).toBe(8);
  });

  it('no-ops on an empty selection (nothing selected)', async () => {
    const fake = fakeTracker(() => result);
    const raise = vi.fn<(n: ClientNotification) => void>();
    await invokeBulkPerRow(command, bindSymbolQty, {}, [], 0, { tracker: fake.tracker, raise });
    expect(fake.submissions).toHaveLength(0);
    expect(raise).not.toHaveBeenCalled();
  });
});

describe('collectArrayBulkValues (#67 slice 3)', () => {
  const arrayCommand: CommandDefinition = {
    id: 'cmd.bulk',
    title: 'Bulk',
    timeoutMs: 1000,
    params: [
      { id: 'ids', type: 'list', items: 'string' },
      { id: 'reason', type: 'string' },
    ],
  };
  const selectionCtx = { selection: { count: 2, keys: ['A', 'B'], rows: rowsOf('A', 'B') } };

  it('collects a row-dependent list bind once per selected row (order preserved)', () => {
    const result = collectArrayBulkValues(
      arrayCommand,
      { ids: compile('row.key'), reason: compile("'cleanup'") },
      selectionCtx,
      rowsOf('A', 'B'),
      2
    );
    expect(result).toEqual({ ok: true, values: { ids: ['A', 'B'], reason: 'cleanup' } });
  });

  it('evaluates a whole-array (non-row-dependent) list bind once, requiring an array', () => {
    const ok = collectArrayBulkValues(
      arrayCommand,
      { ids: compile('selection.keys') },
      selectionCtx,
      rowsOf('A', 'B'),
      2
    );
    expect(ok).toEqual({ ok: true, values: { ids: ['A', 'B'] } });

    // A non-row-dependent list bind that resolves to a non-array aborts (never wraps a scalar into a list).
    const bad = collectArrayBulkValues(
      { ...arrayCommand, params: [{ id: 'ids', type: 'list', items: 'string' }] },
      { ids: compile("'not-a-list'") },
      selectionCtx,
      rowsOf('A', 'B'),
      2
    );
    expect(bad.ok).toBe(false);
  });

  it('aborts (opens nothing) when a per-row list bind needs rows that are not all readable', () => {
    const result = collectArrayBulkValues(
      arrayCommand,
      { ids: compile('row.key') },
      selectionCtx,
      rowsOf('A'), // only 1 of 2 selected rows is readable
      2
    );
    expect(result.ok).toBe(false);
    if (!result.ok) {
      expect(result.error.body).toContain('could not be read');
    }
  });

  it('aborts when a bind is unresolved (fail-closed, no partial prefill)', () => {
    const result = collectArrayBulkValues(
      arrayCommand,
      { ids: compile('row.key'), reason: compile('nope') }, // scalar `reason` binds an unknown identifier
      selectionCtx,
      rowsOf('A', 'B'),
      2
    );
    expect(result.ok).toBe(false);
  });

  it('aborts when the action binds no list param (never opens an unbound modal; mirrors the validator)', () => {
    // No bind at all: nothing to collect the selection into.
    expect(
      collectArrayBulkValues(arrayCommand, undefined, selectionCtx, rowsOf('A', 'B'), 2).ok
    ).toBe(false);
    // A scalar-only bind: the list param is unbound, so there is still nothing to collect.
    const scalarOnly = collectArrayBulkValues(
      arrayCommand,
      { reason: compile("'cleanup'") },
      selectionCtx,
      rowsOf('A', 'B'),
      2
    );
    expect(scalarOnly.ok).toBe(false);
  });
});

describe('summarize', () => {
  it('is success when all submitted, error when none, warning when partial', () => {
    expect(summarize(command, { total: 3, succeeded: 3, rejected: 0, timedOut: 0 }).severity).toBe(
      'success'
    );
    expect(summarize(command, { total: 3, succeeded: 0, rejected: 2, timedOut: 1 }).severity).toBe(
      'error'
    );
    expect(summarize(command, { total: 3, succeeded: 2, rejected: 1, timedOut: 0 }).severity).toBe(
      'warning'
    );
  });
});
