import { MONOLITH_BASE } from './gateway.js';

import { type APIRequestContext, test as base, expect } from '@playwright/test';

// One worker shares the single monolith server and one owner-scoped workspace document, so any
// autosaved layout leaks into the next test. DevWorkspaceController deliberately stays enabled
// under the demo-system profile (demo-system-app.md) precisely so this suite gets the per-test
// reset the demo suite lacks — every spec starts from the first-run default layout.
async function resetWorkspace(request: APIRequestContext): Promise<void> {
  const res = await request.post(`${MONOLITH_BASE}/dev/workspace/reset`);
  if (!res.ok()) {
    throw new Error(`workspace reset failed: ${String(res.status())}`);
  }
}

export const test = base.extend<{
  // A valueless auto-fixture: runs for its side effect (the reset) without per-spec wiring.
  // eslint-disable-next-line @typescript-eslint/no-invalid-void-type
  workspaceReset: void;
}>({
  workspaceReset: [
    async ({ request }, use) => {
      await resetWorkspace(request);
      await use();
      await resetWorkspace(request);
    },
    { auto: true },
  ],
});

export { expect };
