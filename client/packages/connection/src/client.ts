/**
 * Window-side connection client (M0 skeleton): attaches to the app's SharedWorker, tells it the
 * WebSocket URL, and surfaces connection status to window code. The container supplies the
 * already-constructed `SharedWorker` so this package owns no worker-URL/bundling concern.
 */
import type { ConnStatus, PortRequest } from './status.js';

export interface ConnectionClient {
  onStatus(cb: (s: ConnStatus) => void): () => void;
  status(): ConnStatus;
}

export function createConnectionClient(worker: SharedWorker, url: string): ConnectionClient {
  const port = worker.port;
  let current: ConnStatus = { state: 'connecting' };
  const listeners = new Set<(s: ConnStatus) => void>();

  port.onmessage = (event: MessageEvent): void => {
    current = event.data as ConnStatus;
    for (const cb of listeners) {
      cb(current);
    }
  };
  port.start();
  const start: PortRequest = { type: 'start', url };
  port.postMessage(start);

  return {
    onStatus(cb) {
      listeners.add(cb);
      cb(current);
      return () => listeners.delete(cb);
    },
    status: () => current,
  };
}
