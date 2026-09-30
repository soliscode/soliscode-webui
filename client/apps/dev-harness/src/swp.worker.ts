// SharedWorker entry for the dev-harness. Owned by the app so Vite bundles the worker; the
// reusable connection logic lives in @soliscode/connection.
import { runConnectionWorker, type HostScope } from '@soliscode/connection';

import { readOidcConfig } from './oidc-env.js';
import { readSwpGateway } from './swp-env.js';

// Build-time trusted config (NOT window-supplied): the OIDC endpoints used for the token exchange
// and the origins the access token may be sent to. The gateway address comes from build-time
// VITE_SWP_URL (#219), same
// host as the page.
runConnectionWorker(self as unknown as HostScope, {
  oidc: readOidcConfig(),
  allowedWsOrigins: [...readSwpGateway().allowedOrigins],
});
