import { expect, test } from '@playwright/test';

// The demo app's half of the CSP gate (ADR-0025, #140).
//
// The dev-harness suite proves the policy WORKS (the app boots, connects and renders under it) and
// `pnpm csp:test` pins what the policy contains. Neither covers this app's own Vite config: the two
// apps each call `viteSecurityHeaders()` themselves, so dropping the `preview`/`server` block here
// would leave the demo unprotected while every other gate stayed green. This is that guard.
//
// It matters more for the demo than for the harness: `pnpm demo` is what people actually look at.

test('every demo document is served with the strict policy', async ({ page }) => {
  // The landing page and the app shell are separate documents from separate HTML entry points; a
  // policy applied to one and not the other is the classic half-applied deployment.
  for (const path of ['/', '/index.html', '/shell.html']) {
    const response = await page.goto(path);
    const csp = response?.headers()['content-security-policy'];
    expect(csp, `no Content-Security-Policy on ${path}`).toBeTruthy();

    // Spot-check the directive doc 09 names explicitly rather than re-asserting the whole policy —
    // that belongs in the unit tests, where it is deterministic.
    expect(csp).toContain("script-src 'self'");
    expect(csp).toContain("default-src 'none'");
    expect(csp).not.toContain("script-src 'self' 'unsafe-inline'");

    expect(response?.headers()['x-content-type-options']).toBe('nosniff');
  }
});

test('the demo shell boots under the policy', async ({ page }) => {
  // Functional, not just header-shaped: the SharedWorker owns the connection, so reaching
  // 'connected' is what proves worker-src and connect-src are right for this app's origins too.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
});
