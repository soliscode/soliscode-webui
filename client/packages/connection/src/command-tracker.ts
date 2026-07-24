import type { ConnectionClient } from './client.js';
import type { CommandFieldErrorData, CommandMessage, CommandValue } from './status.js';

/**
 * The observable lifecycle state of one submitted command (forms.md §command lifecycle UX). Starts at
 * {@code sent}, optionally moves to {@code acked}, then settles at exactly one terminal: {@code result},
 * {@code reject}, or {@code timeout}. The timeout {@code reason} distinguishes a server-declared deadline
 * from the client's own backstop and from a disconnect (all unknown-outcome — never auto-retried, R12).
 */
export type CommandState =
  | { phase: 'sent' }
  | { phase: 'acked'; serverTsMicros: bigint }
  | { phase: 'result'; payload: Record<string, CommandValue> }
  | { phase: 'reject'; code: string; message: string; fieldErrors: CommandFieldErrorData[] }
  | { phase: 'timeout'; reason: 'server' | 'clientDeadline' | 'disconnected' };

/** A handle to one in-flight command: its live state, a change subscription, and a settle promise. */
export interface CommandHandle {
  readonly correlation: number;
  state(): CommandState;
  /** Subscribe to state changes; the callback fires immediately with the current state. */
  onChange(listener: (state: CommandState) => void): () => void;
  /** Resolves with the terminal state (result | reject | timeout). */
  readonly settled: Promise<CommandState>;
}

export interface CommandSubmitOptions {
  /** The command's metadata deadline (ms). The client backstop fires a little after this. */
  timeoutMs: number;
  /** Bulk fan-out correlation (#67): the id shared by the N per-row submissions of one user action, so
   *  the server audit trail records them as ONE action. Omit for an ordinary single command. */
  groupId?: string;
}

/** The connection surface the tracker needs (the raw command transport from slice 1). */
type CommandTransport = Pick<
  ConnectionClient,
  'submitCommand' | 'onCommandEvent' | 'releaseCommand'
>;

/** Extra time beyond the command's deadline before the client's own backstop fires (the server's
 * COMMAND_TIMEOUT should normally arrive first; this covers a lost timeout frame). */
const CLIENT_DEADLINE_GRACE_MS = 5_000;

class TrackedCommand implements CommandHandle {
  private current: CommandState = { phase: 'sent' };
  private readonly listeners = new Set<(state: CommandState) => void>();
  private settle!: (state: CommandState) => void;
  readonly settled: Promise<CommandState>;
  timer: ReturnType<typeof setTimeout> | undefined;

  constructor(readonly correlation: number) {
    this.settled = new Promise<CommandState>((resolve) => {
      this.settle = resolve;
    });
  }

  state(): CommandState {
    return this.current;
  }

  onChange(listener: (state: CommandState) => void): () => void {
    this.listeners.add(listener);
    listener(this.current);
    return () => this.listeners.delete(listener);
  }

  set(state: CommandState): void {
    this.current = state;
    for (const listener of this.listeners) {
      listener(state);
    }
    if (state.phase === 'result' || state.phase === 'reject' || state.phase === 'timeout') {
      this.settle(state);
    }
  }
}

/**
 * Submits commands over the connection and tracks each one's ACK→RESULT/REJECT/TIMEOUT lifecycle
 * (command-router.md; forms.md). One tracker serves every command surface in a window. It owns the
 * client-side deadline: a backstop timer (the command's {@code timeoutMs} + a grace) produces a
 * {@code timeout{clientDeadline}} and releases the worker route if no terminal arrives; a server
 * COMMAND_TIMEOUT or a disconnect terminates immediately. ACK never restarts the timer, and a command
 * is never auto-retried (R12) — resubmission is a deliberate caller action.
 */
export class CommandTracker {
  private readonly handles = new Map<number, TrackedCommand>();
  private readonly stopListening: () => void;
  private nextCorrelation = 1;
  private closed = false;

  constructor(private readonly connection: CommandTransport) {
    this.stopListening = connection.onCommandEvent((event) => {
      this.onEvent(event);
    });
  }

  submit(
    commandId: string,
    params: Record<string, CommandValue>,
    options: CommandSubmitOptions
  ): CommandHandle {
    if (this.closed) {
      throw new Error('CommandTracker is closed');
    }
    const correlation = this.nextCorrelation;
    this.nextCorrelation += 1; // monotonic ⇒ no two in-flight commands ever share a correlation
    const handle = new TrackedCommand(correlation);
    this.handles.set(correlation, handle);
    handle.timer = setTimeout(() => {
      // Client backstop: the server timeout / disconnect normally beats this; if not, declare unknown.
      this.terminate(handle, { phase: 'timeout', reason: 'clientDeadline' });
      this.connection.releaseCommand(correlation);
    }, options.timeoutMs + CLIENT_DEADLINE_GRACE_MS);
    this.connection.submitCommand(
      correlation,
      commandId,
      params,
      options.timeoutMs,
      options.groupId
    );
    return handle;
  }

  private onEvent(event: CommandMessage): void {
    const handle = this.handles.get(event.correlation);
    if (!handle) {
      return; // unknown / already-settled correlation — drop
    }
    switch (event.kind) {
      case 'commandAck':
        handle.set({ phase: 'acked', serverTsMicros: event.serverTsMicros }); // non-terminal; keep the timer
        break;
      case 'commandResult':
        this.terminate(handle, { phase: 'result', payload: event.payload });
        break;
      case 'commandReject':
        this.terminate(handle, {
          phase: 'reject',
          code: event.code,
          message: event.message,
          fieldErrors: event.fieldErrors,
        });
        break;
      case 'commandTimeout':
        this.terminate(handle, { phase: 'timeout', reason: 'server' });
        break;
      case 'commandDisconnected':
        this.terminate(handle, { phase: 'timeout', reason: 'disconnected' });
        break;
      default:
        break;
    }
  }

  private terminate(handle: TrackedCommand, state: CommandState): void {
    if (!this.handles.has(handle.correlation)) {
      return; // already settled (e.g. backstop raced a server terminal)
    }
    if (handle.timer !== undefined) {
      clearTimeout(handle.timer);
    }
    this.handles.delete(handle.correlation);
    handle.set(state);
  }

  /**
   * Stop tracking (e.g. on window teardown): settle every in-flight command as an unknown outcome so
   * awaiters of {@code settled} don't hang, release its worker route, and reject later submissions.
   */
  close(): void {
    this.closed = true;
    this.stopListening();
    for (const handle of [...this.handles.values()]) {
      if (handle.timer !== undefined) {
        clearTimeout(handle.timer);
      }
      this.connection.releaseCommand(handle.correlation);
      handle.set({ phase: 'timeout', reason: 'disconnected' });
    }
    this.handles.clear();
  }
}
