// SharedWorker entry for the dev-harness. Owned by the app so Vite bundles the worker; the
// reusable connection logic lives in @soliscode/connection (M0 skeleton).
import { runConnectionWorker } from '@soliscode/connection';

runConnectionWorker(self as unknown as { onconnect: ((e: MessageEvent) => void) | null });
