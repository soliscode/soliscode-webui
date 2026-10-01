// SharedWorker entry for the demo app. Owned by the app so Vite bundles the worker; the reusable
// connection logic lives in @soliscode/connection. The gateway address comes from build-time
// VITE_SWP_URL (#219) so an app whose own services use 8080 can move the monolith.
import { runConnectionWorker, type HostScope } from '@soliscode/connection';

import { readOidcConfig } from './oidc-env.js';
import { readSwpGateway } from './swp-env.js';

runConnectionWorker(self as unknown as HostScope, {
  oidc: readOidcConfig(),
  allowedWsOrigins: [...readSwpGateway().allowedOrigins],
});
