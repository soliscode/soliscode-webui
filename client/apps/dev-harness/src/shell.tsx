// Dev-harness entry for the metadata-driven React app shell (doc 05). It is the host: it owns the
// SharedWorker and connection, fetches the Application Definition through the worker, interprets it,
// and mounts <AppShell> — which renders the menus + view catalog and opens views as Dockview panels
// hosting the data plane (SolisGrid). The vanilla walking-skeleton page (index.html) is left intact.
import { AppShell, interpret, readWindowDirectives } from '@soliscode/app-shell';
import { createConnectionClient, selectConnectionHost } from '@soliscode/connection';
import { createRoot, type Root } from 'react-dom/client';
import 'dockview/dist/styles/dockview.css';

import { readOidcConfig } from './oidc-env.js';

const stateEl = document.querySelector('[data-testid="state"]');
const authEl = document.querySelector('[data-testid="auth"]');
const loginBtn = document.querySelector<HTMLButtonElement>('[data-testid="login"]');
const logoutBtn = document.querySelector<HTMLButtonElement>('[data-testid="logout"]');
const rootEl = document.getElementById('root');

const wsUrl = `ws://${location.hostname}:8080/swp`;
const oidc = readOidcConfig();

// Connection-host selection ladder (ADR-0005): SharedWorker → leader fallback → solo. `?fallback`
// forces the fallback rung so the multi-tab leader-takeover e2e can exercise it.
const host = selectConnectionHost({
  createWorker: () =>
    new SharedWorker(new URL('./swp.worker.ts', import.meta.url), { type: 'module', name: 'swp' }),
  workerOptions: {
    oidc,
    allowedWsOrigins: [`ws://${location.hostname}:8080`, `wss://${location.hostname}:8080`],
  },
  forceFallback: new URLSearchParams(location.search).has('fallback'),
});
// An ADOPTED window (cross-window move v1) registers under its opener-generated identity so the
// opener can address it point-to-point; a normal window generates its own id.
const directives = readWindowDirectives(location.hash);
const client = createConnectionClient(host, {
  url: wsUrl,
  oidc,
  clientApp: 'dev-harness',
  windowId: directives?.windowId,
});

// Diagnostic for the fallback multi-tab e2e: the ladder rung + election role.
(globalThis as { __swpHost?: { mode: string; role: () => string } }).__swpHost = {
  mode: host.mode,
  role: () => host.role(),
};

client.onStatus((status) => {
  if (stateEl) {
    stateEl.textContent = status.state;
  }
});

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

let root: Root | undefined;
let booting = false;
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
  if (authed) {
    // Mount the shell once authenticated (immediately in dev mode). The metadata fetch and all data
    // requests go through the now-connected session.
    if (!root && !booting) {
      void bootShell();
    }
  } else if (auth.state === 'unauthenticated' || auth.state === 'expired') {
    // Session gone: the worker stops routing this session's data, so tear the shell down rather than
    // leave panels showing stale data. Unmounting closes every panel (disposers unsubscribe + destroy
    // the grids), and clearing `root` lets a later re-auth boot a fresh shell on the new session.
    teardownShell();
  }
  // 'authenticating' is transient — leave the current shell in place.
});

async function bootShell(): Promise<void> {
  if (!rootEl || root || booting) {
    return;
  }
  booting = true;
  try {
    const metadata = await client.getMetadata();
    // The session may have ended (logout/expiry) while the metadata fetch was in flight — don't mount
    // a shell for a dead session; the re-auth path will boot a fresh one.
    if (client.authState() !== 'authenticated') {
      return;
    }
    const model = await interpret(metadata.definition);
    // And again. `interpret` awaits the icon-set chunk (ADR-0030), so it is a SECOND suspension
    // point after the one above — and a logout landing in it runs `teardownShell()` while `root` is
    // still unset, leaving teardown nothing to unmount and this continuation free to mount the shell
    // for a dead session.
    if (client.authState() !== 'authenticated') {
      return;
    }
    root = createRoot(rootEl);
    root.render(<AppShell model={model} connection={client} />);
    rootEl.dataset['ready'] = 'true';
  } catch (error) {
    rootEl.textContent = `Failed to load application definition: ${String(error)}`;
  } finally {
    booting = false;
  }
}

function teardownShell(): void {
  if (root) {
    root.unmount();
    root = undefined;
  }
  if (rootEl) {
    delete rootEl.dataset['ready'];
    rootEl.replaceChildren();
  }
}
