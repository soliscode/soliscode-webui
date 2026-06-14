import { describe, expect, it, vi } from 'vitest';

import { createConnectionClient } from './client.js';
import type { ConnStatus, PortRequest } from './status.js';

// Fake SharedWorker/MessagePort — the window client is pure message-passing, no browser needed.
function fakeWorker(): { worker: SharedWorker; emit: (s: ConnStatus) => void; sent: unknown[] } {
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
  const emit = (s: ConnStatus): void => onmessage?.({ data: s } as MessageEvent);
  return { worker, emit, sent };
}

describe('createConnectionClient', () => {
  it('sends a start request with the URL and reports status updates', () => {
    const { worker, emit, sent } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://localhost:8080/swp');

    expect(sent).toContainEqual<PortRequest>({ type: 'start', url: 'ws://localhost:8080/swp' });
    expect(client.status().state).toBe('connecting');

    const seen: ConnStatus[] = [];
    client.onStatus((s) => seen.push(s));
    emit({ state: 'connected', sessionId: 's-1' });

    expect(client.status()).toEqual({ state: 'connected', sessionId: 's-1' });
    expect(seen.at(-1)).toEqual({ state: 'connected', sessionId: 's-1' });
  });

  it('unsubscribes listeners', () => {
    const { worker, emit } = fakeWorker();
    const client = createConnectionClient(worker, 'ws://x/swp');
    const seen: ConnStatus[] = [];
    const off = client.onStatus((s) => seen.push(s));
    off();
    emit({ state: 'disconnected' });
    // only the immediate replay on subscribe; no update after unsubscribe
    expect(seen).toHaveLength(1);
  });
});
