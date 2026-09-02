// Demo app entry for the metadata-driven React app shell (doc 05). It owns the SharedWorker +
// connection, fetches the active Application Definition (the monolith serves `demo.json` under the
// `demo` profile), interprets it, and mounts <AppShell> with a default first-run layout so the demo
// opens with views already showing. All functionality is the framework's — only the metadata differs.
import { AppShell, interpret, readWindowDirectives } from '@soliscode/app-shell';
import { createConnectionClient, selectConnectionHost } from '@soliscode/connection';
import { createRoot, type Root } from 'react-dom/client';
import 'dockview/dist/styles/dockview.css';

import { readOidcConfig } from './oidc-env.js';

// First-run defaults are per served app (demo-system-app.md): this shell renders whatever active
// Application Definition the monolith serves, so the fresh-session layout is keyed by app id. An
// unknown app id (e.g. the dev-harness definition) gets no defaults — empty layout, panels open via
// the catalog.
//
// `demo` (the Market app): open the Market layout so the demo lands on content showing the headline
// feature — panel linking: the watchlist (the link source), the price chart and order blotter (both
// follow a selected symbol on a shared channel), and the order-entry form (whose accepted orders
// stream into the blotter). The red link group is pre-seeded (#92) so a first-run user sees linking
// immediately instead of discovering the link control; the order form is not a linking participant.
//
// `demo-system` (the OSHI host-info app): open the processes table plus the two performance charts
// (slice 2); no link seeding (nothing to link yet).
const DEFAULT_PANELS_BY_APP: Record<string, string[] | undefined> = {
  demo: ['panel.watchlist', 'panel.price-chart', 'panel.blotter', 'panel.order'],
  'demo-system': [
    'panel.processes',
    'panel.cpu',
    'panel.memory',
    'panel.gauges',
    'panel.memory-pie',
  ],
};
const DEFAULT_LINK_CHANNELS_BY_APP: Record<string, Record<string, string> | undefined> = {
  demo: {
    'panel.watchlist': 'red',
    'panel.price-chart': 'red',
    'panel.blotter': 'red',
  },
};

const stateEl = document.querySelector('[data-testid="state"]');
const authEl = document.querySelector('[data-testid="auth"]');
const loginBtn = document.querySelector<HTMLButtonElement>('[data-testid="login"]');
const logoutBtn = document.querySelector<HTMLButtonElement>('[data-testid="logout"]');
const rootEl = document.getElementById('root');

// Derive ws/wss from the page protocol so the demo works behind TLS, not just local http.
const wsScheme = location.protocol === 'https:' ? 'wss' : 'ws';
const wsUrl = `${wsScheme}://${location.hostname}:8080/swp`;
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
  clientApp: 'demo',
  windowId: directives?.windowId,
});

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
    if (!root && !booting) {
      void bootShell();
    }
  } else if (auth.state === 'unauthenticated' || auth.state === 'expired') {
    teardownShell();
  }
});

async function bootShell(): Promise<void> {
  if (!rootEl || root || booting) {
    return;
  }
  booting = true;
  try {
    const metadata = await client.getMetadata();
    if (client.authState() !== 'authenticated') {
      return;
    }
    const model = await interpret(metadata.definition);
    // Check again. `interpret` awaits the icon-set chunk (ADR-0030), so this is a SECOND suspension
    // point after the one the check above was written for — and a logout or expiry landing in it
    // runs `teardownShell()` while `root` is still unset, so teardown finds nothing to unmount and
    // this continuation then mounts the shell for a dead session, `data-ready` and all.
    if (client.authState() !== 'authenticated') {
      return;
    }
    root = createRoot(rootEl);
    root.render(
      <AppShell
        model={model}
        connection={client}
        defaultPanels={DEFAULT_PANELS_BY_APP[model.app.id]}
        defaultLinkChannels={DEFAULT_LINK_CHANNELS_BY_APP[model.app.id]}
      />
    );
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
