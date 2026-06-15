import { createConnectionClient, type OidcConfig, PanelStore } from '@soliscode/connection';
import { SolisGrid } from '@soliscode/components';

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

// OIDC is opt-in via VITE_OIDC_* (a real IdP). With nothing configured the harness runs in dev mode
// against the dev-profile server (accept-all) — the default local experience, no login screen.
const env = import.meta.env;
const oidc: OidcConfig | undefined =
  env.VITE_OIDC_AUTH_ENDPOINT && env.VITE_OIDC_TOKEN_ENDPOINT && env.VITE_OIDC_CLIENT_ID
    ? {
        authorizationEndpoint: env.VITE_OIDC_AUTH_ENDPOINT,
        tokenEndpoint: env.VITE_OIDC_TOKEN_ENDPOINT,
        endSessionEndpoint: env.VITE_OIDC_END_SESSION_ENDPOINT,
        clientId: env.VITE_OIDC_CLIENT_ID,
        redirectUri: env.VITE_OIDC_REDIRECT_URI ?? location.origin + location.pathname,
        postLogoutRedirectUri: location.origin + location.pathname,
      }
    : undefined;

const client = createConnectionClient(worker, { url: wsUrl, oidc });

client.onStatus((status) => {
  if (stateEl) {
    stateEl.textContent = status.state;
  }
  if (sessionEl) {
    sessionEl.textContent = status.sessionId ?? '';
  }
});

// Auth UX (doc 09): a login button while unauthenticated, a logout button once authenticated. In
// dev mode the worker reports 'authenticated' immediately, so neither button is shown.
if (loginBtn) {
  loginBtn.onclick = (): void => void client.login();
}
if (logoutBtn) {
  logoutBtn.onclick = (): void => {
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
