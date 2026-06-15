// SharedWorker entry for the dev-harness. Owned by the app so Vite bundles the worker; the
// reusable connection logic lives in @soliscode/connection.
import { runConnectionWorker } from '@soliscode/connection';

// Build-time trusted config (NOT window-supplied): in OIDC mode the worker only sends the access
// token to these origins. The SWP gateway is the monolith on :8080, same host as the page.
const host = self.location.hostname;

runConnectionWorker(self as unknown as { onconnect: ((e: MessageEvent) => void) | null }, {
  allowedWsOrigins: [`ws://${host}:8080`, `wss://${host}:8080`],
});
