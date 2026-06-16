// Dev-harness entry for the metadata-driven React app shell (doc 05). It is the host: it owns the
// SharedWorker and connection, fetches the Application Definition through the worker, interprets it,
// and mounts <AppShell> — which renders the menus + view catalog and opens views as Dockview panels
// hosting the data plane (SolisGrid). The vanilla walking-skeleton page (index.html) is left intact.
import { AppShell, interpret } from '@soliscode/app-shell';
import { createConnectionClient } from '@soliscode/connection';
import { createRoot } from 'react-dom/client';
import 'dockview/dist/styles/dockview.css';

import { readOidcConfig } from './oidc-env.js';

const stateEl = document.querySelector('[data-testid="state"]');
const authEl = document.querySelector('[data-testid="auth"]');
const loginBtn = document.querySelector<HTMLButtonElement>('[data-testid="login"]');
const logoutBtn = document.querySelector<HTMLButtonElement>('[data-testid="logout"]');
const rootEl = document.getElementById('root');

const worker = new SharedWorker(new URL('./swp.worker.ts', import.meta.url), {
  type: 'module',
  name: 'swp',
});

const wsUrl = `ws://${location.hostname}:8080/swp`;
const oidc = readOidcConfig();
const client = createConnectionClient(worker, { url: wsUrl, oidc });

client.onStatus((status) => {
  if (stateEl) {
    stateEl.textContent = status.state;
  }
});

if (loginBtn) {
  loginBtn.onclick = (): void => void client.login();
}
if (logoutBtn) {
  logoutBtn.onclick = (): void => {
    client.logout();
  };
}

let booted = false;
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
  // Mount the shell once authenticated (immediately in dev mode). The metadata fetch and all data
  // requests go through the now-connected session.
  if (authed && !booted) {
    booted = true;
    void bootShell();
  }
});

async function bootShell(): Promise<void> {
  if (!rootEl) {
    return;
  }
  try {
    const metadata = await client.getMetadata();
    const model = interpret(metadata.definition);
    createRoot(rootEl).render(<AppShell model={model} connection={client} />);
    rootEl.dataset['ready'] = 'true';
  } catch (error) {
    rootEl.textContent = `Failed to load application definition: ${String(error)}`;
  }
}
