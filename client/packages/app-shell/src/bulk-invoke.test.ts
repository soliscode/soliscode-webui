import type { ClientNotification, CommandDefinition } from '@soliscode/components';
import type {
  CommandHandle,
  CommandState,
  CommandTracker,
  CommandValue,
} from '@soliscode/connection';
import { compile, type CompiledExpr } from '@soliscode/expr';
import { describe, expect, it, vi } from 'vitest';

import { invokeBulkPerRow, summarize } from './bulk-invoke.js';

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
 *  the peak number of concurrently in-flight submissions (to assert the concurrency cap). */
function fakeTracker(outcome: (index: number) => CommandState): {
  tracker: CommandTracker;
  submissions: { id: string; params: Record<string, CommandValue> }[];
  peak: () => number;
} {
  const submissions: { id: string; params: Record<string, CommandValue> }[] = [];
  let inFlight = 0;
  let peak = 0;
  const submit = (id: string, params: Record<string, CommandValue>): CommandHandle => {
    const index = submissions.length;
    submissions.push({ id, params });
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
