// Demo app entry for the metadata-driven React app shell (doc 05). It owns the SharedWorker +
// connection, fetches the active Application Definition (the monolith serves `demo.json` under the
// `demo` profile), interprets it, and mounts <AppShell>. Its first-run layout comes from the definition
// (ADR-0049). All functionality is the framework's — only the metadata differs.
import { AppShell, interpret, readWindowDirectives } from '@soliscode/app-shell';
import { createConnectionClient, selectConnectionHost } from '@soliscode/connection';
import { createRoot, type Root } from 'react-dom/client';
import 'dockview/dist/styles/dockview.css';

import { readOidcConfig } from './oidc-env.js';
import { readSwpGateway } from './swp-env.js';

// No app-specific code: the first-run panels and links and the event log are the served application's
// own metadata (`defaultWorkspace`, `chrome.eventLog`; ADR-0049, #282), so any Application Definition
// the monolith serves runs here unchanged (doc 16 G5: the stock shell entry).

const stateEl = document.querySelector('[data-testid="state"]');
const authEl = document.querySelector('[data-testid="auth"]');
const loginBtn = document.querySelector<HTMLButtonElement>('[data-testid="login"]');
const logoutBtn = document.querySelector<HTMLButtonElement>('[data-testid="logout"]');
const rootEl = document.getElementById('root');

// Gateway + its origin allowlist from one build-time value (#219); ws/wss still derived from the page
// protocol by default, so the demo works behind TLS as before.
const gateway = readSwpGateway();
const wsUrl = gateway.url;
const oidc = readOidcConfig();

// Connection-host selection ladder (ADR-0005): SharedWorker → leader fallback → solo. `?fallback`
// forces the fallback rung for testing on browsers that have SharedWorker.
const host = selectConnectionHost({
  createWorker: () =>
    new SharedWorker(new URL('./swp.worker.ts', import.meta.url), {
      type: 'module',
      name: 'swp-demo',
    }),
  workerOptions: {
    oidc,
    allowedWsOrigins: [...gateway.allowedOrigins],
  },
  forceFallback: new URLSearchParams(location.search).has('fallback'),
});
// An ADOPTED window (cross-window move v1) registers under its opener-generated identity so the
// opener can address it point-to-point; a normal window generates its own id.
const directives = readWindowDirectives(location.hash);
const client = createConnectionClient(host, {
  url: wsUrl,
  oidc,
  clientApp: 'demo',
  windowId: directives?.windowId,
});

client.onStatus((status) => {
  if (stateEl) {
    stateEl.textContent = status.state;
    // Why it is not connected, when known (#319): the text stays the bare state, which tests read.
    stateEl.setAttribute('title', status.failure?.message ?? '');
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
/** Bumped whenever a session ends, so an in-flight boot can tell that its own session is gone. */
let authEpoch = 0;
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
    if (!root && !booting) {
      void bootShell();
    }
  } else if (auth.state === 'unauthenticated' || auth.state === 'expired') {
    // The session is over, so anything `bootShell` has in flight belongs to a session that no
    // longer exists. Bumping the epoch is what tells it so: `authState()` alone cannot, because by
    // the time an in-flight boot resumes a NEW session may already have authenticated and it reads
    // exactly the same as never having lost one.
    authEpoch += 1;
    teardownShell();
  }
});

async function bootShell(): Promise<void> {
  if (!rootEl || root || booting) {
    return;
  }
  booting = true;
  // The session this boot belongs to. Checked after every suspension point, because a boot must
  // mount the model it fetched into the session it fetched it FOR — mounting session A's definition
  // into session B is a different principal's application, and it looks like a successful boot.
  const epoch = authEpoch;
  const superseded = (): boolean => authEpoch !== epoch || client.authState() !== 'authenticated';
  try {
    const metadata = await client.getMetadata();
    if (superseded()) {
      return;
    }
    const model = await interpret(metadata.definition);
    // And again, for the same reason at a second suspension point: `interpret` awaits the icon-set
    // chunk (ADR-0030). A session ending here runs `teardownShell()` while `root` is still unset, so
    // teardown finds nothing to unmount and this continuation is free to mount on top of it.
    if (superseded()) {
      return;
    }
    root = createRoot(rootEl);
    root.render(<AppShell model={model} connection={client} />);
    rootEl.dataset['ready'] = 'true';
  } catch (error) {
    rootEl.textContent = `Failed to load application definition: ${String(error)}`;
  } finally {
    booting = false;
    // A boot that bailed as superseded leaves nothing mounted — and the `!booting` guard in
    // `onAuth` means the new session's own boot was skipped while this one was in flight, so
    // without this the shell would simply never appear. Only on the superseded path: retrying
    // after a genuine failure would loop on the error message.
    if (!root && authEpoch !== epoch && client.authState() === 'authenticated') {
      void bootShell();
    }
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
