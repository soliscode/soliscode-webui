import { MONOLITH_BASE } from './gateway.js';

import { expect, openCatalog, openPanels, test } from './fixtures';

// Always reset the server's active metadata to the baseline AFTER this test (success OR failure), so a
// shared-server suite never inherits v2 — which is additive since #164 but still carries an added column
// and an added panel that the pin/column specs do not expect. The in-test start reset only guards this
// test against a prior run.
test.afterEach(async ({ request }) => {
  await request.post(`${MONOLITH_BASE}/dev/metadata/reset`);
});

// M3 task 14 acceptance: publishing a new view appears in a running client's menu WITHOUT a reload.
// The server pushes METADATA_UPDATE; the app shell re-fetches + re-renders the menu/catalog live.
test('adopts a published metadata change live — a new view appears without reload', async ({
  page,
  request,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Wait for the shell to mount (and subscribe to METADATA_UPDATE) before triggering changes — a push
  // sent before the shell is subscribed would be missed (best-effort live push, doc 08). The panel
  // inventory lives in the catalog dialog now (ADR-0022); keep it open across the adoption so the
  // entries can be observed re-rendering live.
  const catalog = await openCatalog(page);
  await expect(catalog.locator('[data-panel="panel.prices"]').first()).toBeVisible();

  // Reset to the baseline definition first so the test is self-isolated against a reused server (a
  // prior run may have left v2 active). The shell adopts the reset live, so "Top Movers" is gone.
  expect((await request.post(`${MONOLITH_BASE}/dev/metadata/reset`)).ok()).toBeTruthy();
  await expect(catalog.locator('[data-panel="panel.top-movers"]')).toHaveCount(0, {
    timeout: 10_000,
  });

  // Plant a sentinel on the live page; a reload would wipe it, so its survival proves the new view
  // appeared via live re-render, not a page reload.
  await page.evaluate(() => {
    (globalThis as { __noReloadSentinel?: boolean }).__noReloadSentinel = true;
  });

  // Publish a new active version (adds panel.top-movers) — the server pushes METADATA_UPDATE.
  const res = await request.post(`${MONOLITH_BASE}/dev/metadata/republish`);
  expect(res.ok()).toBeTruthy();

  // The running client adopts it live: the new view shows up in the open catalog, no reload.
  await expect(catalog.locator('[data-panel="panel.top-movers"]').first()).toBeVisible({
    timeout: 10_000,
  });
  // The sentinel survived ⇒ the page never reloaded.
  expect(
    await page.evaluate(() => (globalThis as { __noReloadSentinel?: boolean }).__noReloadSentinel)
  ).toBe(true);
  await expect(catalog.locator('[data-panel="panel.top-movers"]').first()).toHaveText('Top Movers');

  // And it works: opening the newly-adopted view renders a live grid.
  await openPanels(page, 'panel.top-movers');
  await expect(page.locator('.sc-grid')).toBeVisible({ timeout: 10_000 });
  // The baseline reset for later specs happens in afterEach (so it runs even if this test fails above).
});
