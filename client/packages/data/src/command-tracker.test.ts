import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { CommandMessage, CommandValue } from '@soliscode/connection';

import { CommandTracker, type CommandState } from './command-tracker.js';

/** A fake connection that records submits/releases and lets the test drive command events. */
class FakeConnection {
  readonly submitted: {
    correlation: number;
    commandId: string;
    params: Record<string, CommandValue>;
    timeoutMs?: number;
  }[] = [];
  readonly released: number[] = [];
  private listener: ((event: CommandMessage) => void) | undefined;

  submitCommand(
    correlation: number,
    commandId: string,
    params: Record<string, CommandValue>,
    timeoutMs?: number
  ): void {
    this.submitted.push({ correlation, commandId, params, timeoutMs });
  }

  onCommandEvent(cb: (event: CommandMessage) => void): () => void {
    this.listener = cb;
    return () => {
      this.listener = undefined;
    };
  }

  releaseCommand(correlation: number): void {
    this.released.push(correlation);
  }

  emit(event: CommandMessage): void {
    this.listener?.(event);
  }
}

function tracker(connection: FakeConnection): CommandTracker {
  return new CommandTracker(connection);
}

describe('CommandTracker', () => {
  beforeEach(() => {
    vi.useFakeTimers();
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it('submits with the command timeout and moves sent → acked → result', async () => {
    const connection = new FakeConnection();
    const handle = tracker(connection).submit(
      'cmd.ping',
      { qty: { t: 'int64', v: 5n } },
      { timeoutMs: 2000 }
    );
    const seen: CommandState[] = [];
    handle.onChange((s) => seen.push(s));

    expect(connection.submitted[0]).toMatchObject({
      correlation: 1,
      commandId: 'cmd.ping',
      timeoutMs: 2000,
    });
    expect(handle.state().phase).toBe('sent');

    connection.emit({ kind: 'commandAck', correlation: 1, serverTsMicros: 99n });
    expect(handle.state()).toEqual({ phase: 'acked', serverTsMicros: 99n });

    connection.emit({
      kind: 'commandResult',
      correlation: 1,
      payload: { status: { t: 'string', v: 'ok' } },
    });
    const terminal = await handle.settled;
    expect(terminal).toEqual({ phase: 'result', payload: { status: { t: 'string', v: 'ok' } } });
    expect(seen.map((s) => s.phase)).toEqual(['sent', 'acked', 'result']);
  });

  it('maps a server reject with field errors', async () => {
    const connection = new FakeConnection();
    const handle = tracker(connection).submit('cmd.req', {}, { timeoutMs: 2000 });
    connection.emit({
      kind: 'commandReject',
      correlation: 1,
      code: 'VALIDATION',
      message: 'bad',
      fieldErrors: [{ field: 'amount', message: 'required' }],
    });
    const terminal = await handle.settled;
    expect(terminal).toEqual({
      phase: 'reject',
      code: 'VALIDATION',
      message: 'bad',
      fieldErrors: [{ field: 'amount', message: 'required' }],
    });
  });

  it('maps a server timeout and a disconnect to distinct timeout reasons', async () => {
    const connection = new FakeConnection();
    const fromServer = tracker(connection).submit('a', {}, { timeoutMs: 2000 });
    connection.emit({ kind: 'commandTimeout', correlation: 1, timeoutMs: 2000n });
    expect(await fromServer.settled).toEqual({ phase: 'timeout', reason: 'server' });

    const onDrop = tracker(connection).submit('b', {}, { timeoutMs: 2000 });
    connection.emit({ kind: 'commandDisconnected', correlation: 1 });
    expect(await onDrop.settled).toEqual({ phase: 'timeout', reason: 'disconnected' });
  });

  it('fires the client backstop (and releases the route) when no terminal arrives', async () => {
    const connection = new FakeConnection();
    const handle = tracker(connection).submit('cmd.slow', {}, { timeoutMs: 2000 });
    connection.emit({ kind: 'commandAck', correlation: 1, serverTsMicros: 1n }); // ACK must NOT restart the timer

    vi.advanceTimersByTime(2000 + 5000); // timeoutMs + grace
    expect(await handle.settled).toEqual({ phase: 'timeout', reason: 'clientDeadline' });
    expect(connection.released).toEqual([1]);
  });

  it('a server terminal cancels the client backstop (no late clientDeadline)', () => {
    const connection = new FakeConnection();
    const handle = tracker(connection).submit('cmd.ping', {}, { timeoutMs: 2000 });
    connection.emit({ kind: 'commandResult', correlation: 1, payload: {} });
    expect(handle.state().phase).toBe('result');

    vi.advanceTimersByTime(60_000); // the backstop must not fire after a terminal
    expect(handle.state().phase).toBe('result');
    expect(connection.released).toEqual([]);
  });

  it('ignores events for unknown or already-settled correlations', () => {
    const connection = new FakeConnection();
    const handle = tracker(connection).submit('cmd.ping', {}, { timeoutMs: 2000 });
    connection.emit({ kind: 'commandResult', correlation: 1, payload: {} });
    connection.emit({
      kind: 'commandReject',
      correlation: 1,
      code: 'X',
      message: 'late',
      fieldErrors: [],
    });
    expect(handle.state().phase).toBe('result'); // the late reject is dropped
    connection.emit({ kind: 'commandResult', correlation: 999, payload: {} }); // unknown ⇒ no throw
  });

  it('close settles in-flight commands as disconnected, releases routes, and rejects later submits', async () => {
    const connection = new FakeConnection();
    const commandTracker = tracker(connection);
    const handle = commandTracker.submit('cmd.ping', {}, { timeoutMs: 2000 });
    commandTracker.close();

    expect(await handle.settled).toEqual({ phase: 'timeout', reason: 'disconnected' });
    expect(connection.released).toEqual([1]);
    vi.advanceTimersByTime(60_000); // the backstop timer was cleared — no further state change
    expect(handle.state()).toEqual({ phase: 'timeout', reason: 'disconnected' });
    expect(() => commandTracker.submit('cmd.ping', {}, { timeoutMs: 2000 })).toThrow();
  });
});
