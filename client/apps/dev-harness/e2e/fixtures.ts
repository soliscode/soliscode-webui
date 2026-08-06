import { type APIRequestContext, test as base, expect } from '@playwright/test';

// The suite runs one worker sharing a single monolith server AND one synthetic principal (see
// playwright.config header), so ANY user state a spec persists — the autosaved workspace layout, a saved
// user theme, a settings write — leaks into the next test, and (because `reuseExistingServer` keeps a
// local server across suite runs) into the next RUN: #105 was a leftover user theme breaking the theme
// editor's read-only assertion. The dev-only reset clears all three user-scoped stores (workspaces, user
// themes, settings) around EVERY test. `auto: true` runs it without any per-spec wiring.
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
