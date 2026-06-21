// SharedWorker entry for the demo app. Owned by the app so Vite bundles the worker; the reusable
// connection logic lives in @soliscode/connection. The SWP gateway is the monolith on :8080.
import { runConnectionWorker } from '@soliscode/connection';

import { readOidcConfig } from './oidc-env.js';

const host = self.location.hostname;

runConnectionWorker(self as unknown as { onconnect: ((e: MessageEvent) => void) | null }, {
  oidc: readOidcConfig(),
  allowedWsOrigins: [`ws://${host}:8080`, `wss://${host}:8080`],
});
