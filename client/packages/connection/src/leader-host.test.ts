import { create } from '@bufbuild/protobuf';
import {
  decodeProto,
  encodeProto,
  MsgType,
  SubscribedSchema,
  WelcomeSchema,
  type Hello,
} from '@soliscode/protocol';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { directPortPair } from './host-port.js';
import type { LeaderElection } from './leader-election.js';
import {
  FOLLOWER_PING_INTERVAL_MS,
  FOLLOWER_TTL_INTERVALS,
  startLeaderHost,
} from './leader-host.js';

/** Minimal controllable fake WebSocket (mirrors worker-core.test.ts). */
class FakeWebSocket {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSING = 2;
  static readonly CLOSED = 3;
  static instances: FakeWebSocket[] = [];

  binaryType = 'blob';
  readyState = FakeWebSocket.CONNECTING;
  onopen: (() => void) | null = null;
  onmessage: ((e: { data: ArrayBuffer }) => void) | null = null;
  onclose: (() => void) | null = null;
  readonly sent: Uint8Array[] = [];

  constructor(readonly url: string) {
    FakeWebSocket.instances.push(this);
  }

  send(data: ArrayBuffer): void {
    this.sent.push(new Uint8Array(data));
  }

  close(): void {
    this.readyState = FakeWebSocket.CLOSED;
    this.onclose?.();
  }

  open(): void {
    this.readyState = FakeWebSocket.OPEN;
    this.onopen?.();
  }
  emit(bytes: Uint8Array): void {
    this.onmessage?.({ data: bytes.buffer as ArrayBuffer });
  }
}

/** A leader-side election stub that records what the host fans out to follower windows. */
function recordingElection() {
  const toWindows: { to: string; msg: unknown }[] = [];
  const election: LeaderElection = {
    role: () => 'leader',
    epoch: () => 1,
    leaderKey: () => 'L',
    start: () => undefined,
    postToLeader: () => undefined,
    postToWindow: (busKey, msg) => {
      toWindows.push({ to: busKey, msg });
    },
    ping: () => undefined,
    publishSnapshot: () => undefined,
    drain: () => undefined,
    stop: () => undefined,
  };
  return { election, toWindows };
}

function serverFrame(
  seq: number,
  type: MsgType,
  subId: number,
  payload: ReturnType<typeof create>
) {
  return encodeProto({ seq: BigInt(seq), type, subId, correlation: 0n, payload });
}

function socket(index = 0): FakeWebSocket {
  const ws = FakeWebSocket.instances[index];
  if (!ws) {
    throw new Error(`no socket at index ${String(index)}`);
  }
  return ws;
}

function sentTypes(ws: FakeWebSocket): MsgType[] {
  return ws.sent.map((b) => decodeProto(b).type);
}

/** Boot a dev-mode leader host with an injectable clock; connect via a follower `start`. */
function bootHost() {
  const { election, toWindows } = recordingElection();
  let nowMs = 0;
  const host = startLeaderHost({
    election,
    workerOptions: {},
    now: () => nowMs,
  });
  return {
    host,
    toWindows,
    advance: (ms: number): void => {
      nowMs += ms;
    },
  };
}

describe('leader host (ADR-0005 fallback: the same worker core behind synthetic ports)', () => {
  beforeEach(() => {
    FakeWebSocket.instances = [];
    vi.stubGlobal('WebSocket', FakeWebSocket);
    vi.useFakeTimers();
    vi.setSystemTime(0);
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it('serves the leader window’s own client over an attached local port', () => {
    const { host } = bootHost();
    const [clientEnd, hostEnd] = directPortPair();
    const received: unknown[] = [];
    clientEnd.onmessage = (event): void => {
      received.push(event.data);
    };
    clientEnd.start();
    // The client posts before the host attaches (the election was still resolving): buffered.
    clientEnd.postMessage({ type: 'start', url: 'ws://x/swp', devToken: 'dev-1' });
    host.attach(hostEnd);

    expect(FakeWebSocket.instances).toHaveLength(1); // the buffered start flushed into the core
    const ws = socket();
    ws.open();
    expect((decodeProto(ws.sent[0] ?? new Uint8Array()).payload as Hello).token).toBe('dev-1');

    ws.emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-1' })));
    expect(received).toContainEqual(expect.objectContaining({ state: 'connected' }));
  });

  it('routes follower traffic through a synthetic port and fans replies back to that window', () => {
    const { host, toWindows } = bootHost();
    host.deliverFrom('w2', { type: 'start', url: 'ws://x/swp', devToken: 'dev-2' });
    const ws = socket();
    ws.open();
    ws.emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-1' })));

    host.deliverFrom('w2', { type: 'subscribe', subId: 7, spec: { tableRef: 'prices' } });
    expect(sentTypes(ws)).toContain(MsgType.SUBSCRIBE);

    ws.emit(serverFrame(2, MsgType.SUBSCRIBED, 7, create(SubscribedSchema, { totalRows: 3n })));
    const subscribed = toWindows.find((m) => (m.msg as { kind?: string }).kind === 'subscribed');
    expect(subscribed?.to).toBe('w2');
  });

  it('a follower’s portClosing detaches it fully: UNSUBSCRIBE sent, port forgotten', () => {
    const { host, toWindows } = bootHost();
    host.deliverFrom('w2', { type: 'start', url: 'ws://x/swp', devToken: 'dev-2' });
    const ws = socket();
    ws.open();
    ws.emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-1' })));
    host.deliverFrom('w2', { type: 'subscribe', subId: 7, spec: { tableRef: 'prices' } });

    const fanned = toWindows.length;
    host.deliverFrom('w2', { type: 'portClosing' });
    expect(sentTypes(ws)).toContain(MsgType.UNSUBSCRIBE);

    // The synthetic port is gone: nothing more reaches w2 (e.g. no further status fan-out) until
    // a fresh message re-creates it — which re-attaches and gets the status/auth greeting again.
    host.deliverFrom('w2', { type: 'start', url: 'ws://x/swp', devToken: 'dev-2' });
    expect(toWindows.length).toBeGreaterThan(fanned); // fresh onconnect greeting proves re-creation
  });

  it('TTL-detaches a follower whose liveness pings stopped; a pinging one survives', () => {
    const { host, advance } = bootHost();
    host.deliverFrom('w2', { type: 'start', url: 'ws://x/swp', devToken: 'dev-2' });
    host.deliverFrom('w3', { type: 'start', url: 'ws://x/swp', devToken: 'dev-2' });
    const ws = socket();
    ws.open();
    ws.emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-1' })));
    host.deliverFrom('w2', { type: 'subscribe', subId: 7, spec: { tableRef: 'prices' } });
    host.deliverFrom('w3', { type: 'subscribe', subId: 8, spec: { tableRef: 'prices' } });

    // w3 keeps pinging; w2 goes silent past the TTL.
    advance(FOLLOWER_PING_INTERVAL_MS * FOLLOWER_TTL_INTERVALS + 1);
    host.recordPing('w3');
    host.sweepIdleFollowers();

    const unsubscribed = ws.sent
      .map((b) => decodeProto(b))
      .filter((f) => f.type === MsgType.UNSUBSCRIBE)
      .map((f) => f.subId);
    expect(unsubscribed).toEqual([7]); // w2's stream only — w3 survived
  });

  it('a ping alone does not materialize a follower port (no greeting, nothing to sweep)', () => {
    const { host, toWindows, advance } = bootHost();
    host.recordPing('ghost'); // liveness from a window that never sent real traffic
    expect(toWindows).toEqual([]); // no onconnect greeting fanned to it

    advance(FOLLOWER_PING_INTERVAL_MS * FOLLOWER_TTL_INTERVALS + 1);
    host.sweepIdleFollowers();
    expect(toWindows).toEqual([]); // and nothing existed to detach
    expect(FakeWebSocket.instances).toHaveLength(0);
  });

  it('a stopped host ignores late traffic', () => {
    const { host, toWindows } = bootHost();
    host.stop();
    host.deliverFrom('w2', { type: 'start', url: 'ws://x/swp', devToken: 'dev-2' });
    expect(FakeWebSocket.instances).toHaveLength(0);
    expect(toWindows).toEqual([]);
  });
});
