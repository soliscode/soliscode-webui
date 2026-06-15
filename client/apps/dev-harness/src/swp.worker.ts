// SharedWorker entry for the dev-harness. Owned by the app so Vite bundles the worker; the
// reusable connection logic lives in @soliscode/connection.
import { runConnectionWorker } from '@soliscode/connection';

import { readOidcConfig } from './oidc-env.js';

// Build-time trusted config (NOT window-supplied): the OIDC endpoints used for the token exchange
// and the origins the access token may be sent to. The SWP gateway is the monolith on :8080, same
// host as the page.
const host = self.location.hostname;

runConnectionWorker(self as unknown as { onconnect: ((e: MessageEvent) => void) | null }, {
  oidc: readOidcConfig(),
  allowedWsOrigins: [`ws://${host}:8080`, `wss://${host}:8080`],
});
