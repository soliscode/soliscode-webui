import { createConnectionClient } from '@soliscode/connection';

const stateEl = document.querySelector('[data-testid="state"]');
const sessionEl = document.querySelector('[data-testid="session"]');

const worker = new SharedWorker(new URL('./swp.worker.ts', import.meta.url), {
  type: 'module',
  name: 'swp',
});

// The monolith terminates the WebSocket on port 8080 (M0 skeleton); the page is served
// separately (Vite). Cross-origin WS is fine — the skeleton server does not gate Origin yet.
const wsUrl = `ws://${location.hostname}:8080/swp`;
const client = createConnectionClient(worker, wsUrl);

client.onStatus((status) => {
  if (stateEl) {
    stateEl.textContent = status.state;
  }
  if (sessionEl) {
    sessionEl.textContent = status.sessionId ?? '';
  }
});
