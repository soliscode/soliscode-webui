import { describe, expect, it, vi } from 'vitest';

import { createConnectionClient } from './client.js';
import type { ConnStatus, DecodedDelta, PortRequest, SubMessage } from './status.js';

// Fake SharedWorker/MessagePort — the window client is pure message-passing, no browser needed.
function fakeWorker(): { worker: SharedWorker; emit: (data: unknown) => void; sent: unknown[] } {
  const sent: unknown[] = [];
  let onmessage: ((e: MessageEvent) => void) | null = null;
  const port = {
    start: vi.fn(),
    postMessage: (m: unknown) => sent.push(m),
    set onmessage(cb: ((e: MessageEvent) => void) | null) {
      onmessage = cb;
    },
    get onmessage() {
      return onmessage;
    },
  };
  const worker = { port } as unknown as SharedWorker;
  const emit = (data: unknown): void => onmessage?.({ data } as MessageEvent);
  return { worker, emit, sent };
}

function decoded(partial: Partial<DecodedDelta>): DecodedDelta {
  return { upserts: [], patches: [], deletes: [], moves: [], totalRows: 0, ...partial };
}

describe('createConnectionClient', () => {
  it('sends a start request with the URL and reports status updates', () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://localhost:8080/swp');

    expect(sent).toContainEqual<PortRequest>({ type: 'start', url: 'ws://localhost:8080/swp' });
    expect(client.status().state).toBe('connecting');

    const seen: ConnStatus[] = [];
    client.onStatus((s) => seen.push(s));
    emit({ state: 'connected', sessionId: 's-1' } satisfies ConnStatus);

    expect(client.status()).toEqual({ state: 'connected', sessionId: 's-1' });
    expect(seen.at(-1)).toEqual({ state: 'connected', sessionId: 's-1' });
  });

  it('unsubscribes status listeners', () => {
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const seen: ConnStatus[] = [];
    const off = client.onStatus((s) => seen.push(s));
    off();
    emit({ state: 'disconnected' } satisfies ConnStatus);
    expect(seen).toHaveLength(1); // only the immediate replay
  });

  it('subscribes, routes subscription frames by subId, and tears down', () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const channel = client.subscribe({
      tableRef: 'prices',
      sort: [{ column: 'symbol', dir: 'asc' }],
      first: 0,
      last: 9,
    });

    const subReq = sent.find(
      (m): m is Extract<PortRequest, { type: 'subscribe' }> =>
        (m as PortRequest).type === 'subscribe'
    );
    expect(subReq?.subId).toBe(channel.subId);
    expect(subReq?.spec.tableRef).toBe('prices');

    const deltas: DecodedDelta[] = [];
    const totals: number[] = [];
    channel.onDelta((d) => deltas.push(d));
    channel.onSubscribed((info) => totals.push(info.totalRows));

    emit({
      kind: 'subscribed',
      subId: channel.subId,
      schema: [{ id: 'symbol', type: 1 }],
      totalRows: 3,
    } satisfies SubMessage);
    emit({
      kind: 'delta',
      subId: channel.subId,
      delta: decoded({ upserts: [{ index: 0, key: 'AAPL', fields: {} }], totalRows: 3 }),
    } satisfies SubMessage);
    // A frame for an unknown subId is ignored.
    emit({ kind: 'delta', subId: 424242, delta: decoded({ totalRows: 0 }) } satisfies SubMessage);

    expect(totals).toEqual([3]);
    expect(deltas).toHaveLength(1);
    expect(deltas[0]?.upserts[0]?.key).toBe('AAPL');

    channel.setViewport(10, 19);
    expect(sent).toContainEqual<PortRequest>({
      type: 'viewport',
      subId: channel.subId,
      first: 10,
      last: 19,
    });

    channel.unsubscribe();
    expect(sent).toContainEqual<PortRequest>({ type: 'unsubscribe', subId: channel.subId });
    // After teardown, further frames are dropped.
    emit({
      kind: 'delta',
      subId: channel.subId,
      delta: decoded({ totalRows: 9 }),
    } satisfies SubMessage);
    expect(deltas).toHaveLength(1);
  });
});
