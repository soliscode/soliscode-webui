import { createConnectionClient, PanelStore } from '@soliscode/connection';
import { SolisGrid } from '@soliscode/components';

import { readOidcConfig } from './oidc-env.js';

const stateEl = document.querySelector('[data-testid="state"]');
const sessionEl = document.querySelector('[data-testid="session"]');
const totalEl = document.querySelector('[data-testid="total"]');
const authEl = document.querySelector('[data-testid="auth"]');
const loginBtn = document.querySelector<HTMLButtonElement>('[data-testid="login"]');
const logoutBtn = document.querySelector<HTMLButtonElement>('[data-testid="logout"]');
const gridEl = document.querySelector<HTMLElement>('[data-testid="grid"]');

const worker = new SharedWorker(new URL('./swp.worker.ts', import.meta.url), {
  type: 'module',
  name: 'swp',
});

// The monolith terminates the WebSocket on port 8080 (the page is served separately by Vite).
const wsUrl = `ws://${location.hostname}:8080/swp`;

// OIDC is opt-in via VITE_OIDC_* (a real IdP); the worker entry reads the SAME config. With nothing
// configured the harness runs in dev mode against the dev-profile server (accept-all) — the default
// local experience, no login screen. The window only needs the config to build login/logout URLs;
// the token exchange happens in the worker with the worker's own copy.
const oidc = readOidcConfig();

const client = createConnectionClient(worker, { url: wsUrl, oidc, clientApp: 'dev-harness' });

// Diagnostic hook for the kill-and-resume e2e (L9): drop the worker's socket to force a
// reconnect + resume. The dev-harness is a test app, so a window hook is fine here.
(globalThis as { __forceReconnect?: () => void }).__forceReconnect = (): void => {
  worker.port.postMessage({ type: 'forceReconnect' });
};

client.onStatus((status) => {
  if (stateEl instanceof HTMLElement) {
    stateEl.textContent = status.state;
    // Surface whether a reconnect honoured resume (true) vs a fresh WELCOME ('') — the kill-and-resume
    // e2e asserts a real RESUMED, not a re-snapshot.
    stateEl.dataset['resumed'] = status.resumed === true ? 'true' : '';
  }
  if (sessionEl) {
    sessionEl.textContent = status.sessionId ?? '';
  }
});

// Auth UX (doc 09): a login button while unauthenticated, a logout button once authenticated. In
// dev mode the worker reports 'authenticated' immediately, so neither button is shown.
if (loginBtn) {
  loginBtn.onclick = (): void => {
    // NB no client-side login audit: the SERVER records `session.start` once the handshake
    // authenticates (#84). A client-reported login had no session to attribute it to and rode the
    // async telemetry lane, which the login redirect tears down before it can flush.
    void client.login();
  };
}
if (logoutBtn) {
  logoutBtn.onclick = (): void => {
    // NB no client-side logout audit — the server records `session.end` on BYE (#84).
    client.logout();
  };
}

let dataStarted = false;
client.onAuth((auth) => {
  if (authEl) {
    authEl.textContent = auth.state;
  }
  const authed = auth.state === 'authenticated';
  if (loginBtn) {
    loginBtn.hidden = !oidc || authed;
  }
  if (logoutBtn) {
    logoutBtn.hidden = !oidc || !authed;
  }
  // Subscribe once, after the session is authenticated (immediately in dev mode).
  if (authed && !dataStarted) {
    dataStarted = true;
    startData();
  }
});

function startData(): void {
  const store = new PanelStore();
  const channel = client.subscribe({
    tableRef: 'prices',
    sort: [{ column: 'symbol', dir: 'asc' }],
    first: 0,
    last: 49,
    cadenceMs: 100,
  });
  channel.onDelta((delta) => {
    store.applyDelta(delta);
  });

  store.onChange(() => {
    if (totalEl) {
      totalEl.textContent = String(store.total());
    }
  });

  if (gridEl) {
    new SolisGrid(gridEl, store, {
      columns: [
        { id: 'symbol', title: 'Symbol' },
        { id: 'price', title: 'Price', flashOnChange: true },
        { id: 'bidSize', title: 'Bid' },
        { id: 'askSize', title: 'Ask' },
      ],
      rowHeight: 24,
      overscan: 10,
      initialSort: { column: 'symbol', dir: 'asc' },
      onViewport: (first, last) => {
        channel.setViewport(first, last);
      },
      onSort: (column, dir) => {
        channel.updateSort([{ column, dir }]);
      },
    });
  }
}
