import { type APIRequestContext, test as base, expect } from '@playwright/test';

// The suite runs one worker sharing a single monolith server AND one owner-scoped `default` workspace
// (see playwright.config header). A spec that opens panels autosaves that layout server-side, so without
// isolation the NEXT spec restores it and sees extra grids (the shared-workspace flake). Reset the
// workspace to the app's first-run layout around EVERY test via the dev-only endpoint, so each test starts
// clean regardless of what a prior one left. `auto: true` runs it without any per-spec wiring.
async function resetWorkspace(request: APIRequestContext): Promise<void> {
  const res = await request.post('http://localhost:8080/dev/workspace/reset');
  if (!res.ok()) {
    throw new Error(`workspace reset failed: ${String(res.status())}`);
  }
}

export const test = base.extend<{
  // A valueless auto-fixture: `void` is the Playwright idiom for "provides no fixture value, runs for
  // its side effect (the reset)". The lint rule dislikes `void` as a property type, but it's correct here.
  // eslint-disable-next-line @typescript-eslint/no-invalid-void-type
  workspaceReset: void;
}>({
  workspaceReset: [
    async ({ request }, use) => {
      // Reset before the test (clean start) AND after (clear this test's own autosaves before the page's
      // WebSocket is fully torn down), so an in-flight fire-and-forget autosave can never leak forward.
      await resetWorkspace(request);
      await use();
      await resetWorkspace(request);
    },
    { auto: true },
  ],
});

export { expect };
