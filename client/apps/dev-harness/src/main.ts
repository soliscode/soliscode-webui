import { createConnectionClient, PanelStore, selectConnectionHost } from '@soliscode/connection';
import { openChoicePopup, SolisGrid } from '@soliscode/components';

import { readOidcConfig } from './oidc-env.js';
import { readSwpGateway } from './swp-env.js';

const stateEl = document.querySelector('[data-testid="state"]');
const sessionEl = document.querySelector('[data-testid="session"]');
const totalEl = document.querySelector('[data-testid="total"]');
const authEl = document.querySelector('[data-testid="auth"]');
const loginBtn = document.querySelector<HTMLButtonElement>('[data-testid="login"]');
const logoutBtn = document.querySelector<HTMLButtonElement>('[data-testid="logout"]');
const gridEl = document.querySelector<HTMLElement>('[data-testid="grid"]');

// The monolith terminates the WebSocket on the gateway address (the page is served separately by Vite);
// build-time VITE_SWP_URL moves it, default :8080 (#219).
const gateway = readSwpGateway();
const wsUrl = gateway.url;

// OIDC is opt-in via VITE_OIDC_* (a real IdP); the worker entry reads the SAME config. With nothing
// configured the harness runs in dev mode against the dev-profile server (accept-all) — the default
// local experience, no login screen. The window only needs the config to build login/logout URLs;
// the token exchange happens in the worker with the worker's own copy.
const oidc = readOidcConfig();

// Connection-host selection ladder (ADR-0005): SharedWorker → leader fallback → solo. `?fallback`
// forces the fallback rung so the multi-tab leader-takeover e2e (and manual testing) can exercise
// it on browsers that have SharedWorker.
const host = selectConnectionHost({
  createWorker: () =>
    new SharedWorker(new URL('./swp.worker.ts', import.meta.url), { type: 'module', name: 'swp' }),
  workerOptions: {
    oidc,
    allowedWsOrigins: [...gateway.allowedOrigins],
  },
  forceFallback: new URLSearchParams(location.search).has('fallback'),
});

const client = createConnectionClient(host, { url: wsUrl, oidc, clientApp: 'dev-harness' });

// Diagnostic hooks for the e2e suites (the dev-harness is a test app, so window hooks are fine):
// __forceReconnect drops the host's socket to force reconnect + resume (L9 kill-and-resume);
// __swpHost surfaces the selection ladder rung + election role (the fallback multi-tab e2e).
(globalThis as { __forceReconnect?: () => void }).__forceReconnect = (): void => {
  host.port.postMessage({ type: 'forceReconnect' });
};
(globalThis as { __swpHost?: { mode: string; role: () => string } }).__swpHost = {
  mode: host.mode,
  role: () => host.role(),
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

// A bare `openChoicePopup` against a plain anchor (#226) — the component with no app around it. The
// second anchor is pinned to the bottom of the viewport, which is the case that matters: a row near
// the bottom of a grid is where a dropdown most often opens, and before #226 the list had no
// `position` to place it with at all.
for (const testId of ['choice-anchor', 'choice-anchor-bottom']) {
  const anchorEl = document.querySelector<HTMLElement>(`[data-testid="${testId}"]`);
  anchorEl?.addEventListener('click', () => {
    openChoicePopup(anchorEl, {
      values: [
        { value: 'BUY', label: 'Buy' },
        { value: 'SELL', label: 'Sell' },
        { value: 'SHORT', label: 'Short', disabled: true },
        { value: 'COVER', label: 'Cover', separatorBefore: true },
      ],
      value: 'BUY',
      onSelect: (value) => {
        anchorEl.dataset['picked'] = value;
      },
    });
  });
}
