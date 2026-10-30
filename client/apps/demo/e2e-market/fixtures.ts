import { MONOLITH_BASE } from './gateway.js';

import { type APIRequestContext, test as base, expect } from '@playwright/test';

// One worker shares the single monolith server and one owner-scoped workspace document, so any
// autosaved layout leaks into the next test. The market suite runs under plain `dev`, where
// DevWorkspaceController is on: every spec starts from the app's FIRST RUN (its `defaultWorkspace`).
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
