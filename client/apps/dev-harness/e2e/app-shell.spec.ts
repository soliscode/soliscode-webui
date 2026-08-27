import { closeCatalog, expect, openCatalog, test } from './fixtures';

// M3.13 acceptance: the metadata-driven React app shell renders its chrome from the served
// Application Definition and opens a table view — a Dockview panel hosting the vanilla SolisGrid wired
// end to end to a live subscription (METADATA → AppShell → open view → SUBSCRIBE → DELTA → grid).
test('app shell opens the prices table view and live-updates it', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // The shell renders the catalog dialog from metadata (ADR-0022): the entry carries the view title.
  const catalog = await openCatalog(page);
  const open = catalog.locator('[data-panel="panel.prices"]').first();
  await expect(open).toBeVisible();
  await expect(open).toHaveText('Prices');
  await open.click();
  await closeCatalog(page);

  // Opening the view mounts a Dockview panel hosting the grid, wired to the prices subscription.
  await expect(page.locator('.sc-grid')).toBeVisible();

  // The 10k-instrument universe is virtualized — only a window of rows is in the DOM.
  const rows = page.locator('.sc-grid-body .sc-row');
  await expect.poll(() => rows.count(), { timeout: 15_000 }).toBeGreaterThan(5);
  await expect.poll(() => rows.count()).toBeLessThan(500);

  // Column headers come from the view config (humanized refs).
  await expect(page.locator('.sc-grid-header .sc-cell').first()).toContainText('Symbol');

  // The grid live-updates as conflated DELTAs arrive.
  const before = await page.locator('.sc-grid-body').textContent();
  await expect
    .poll(() => page.locator('.sc-grid-body').textContent(), { timeout: 10_000 })
    .not.toBe(before);

  // Re-opening the same view focuses the existing panel rather than adding a second one. The
  // catalog closed above (close unmounts its content), so open it again first.
  await (await openCatalog(page)).locator('[data-panel="panel.prices"]').first().click();
  await closeCatalog(page);
  await expect(page.locator('.sc-grid')).toHaveCount(1);
});

// Re-homed from the demo's menu-builtin spec (#110 removed the demo's menu): the dev-harness
// still declares a `type: "builtin"` notifications menu item — #50's acceptance stays covered
// end to end HERE: the item renders in the menu bar and, on click, opens the builtin panel.
test('a builtin notifications menu item renders and opens the notification panel', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  // From metadataVersion 1.9 the bar is a real menu bar (ADR-0029 §5): a `menus[]` item is an item
  // INSIDE its menu's dropdown, not a button rendered inline in the strip. Opening the menu first is
  // the behaviour change, and it is the point of the slice — the spec asserted the flat shape.
  await page.locator('[data-menu-trigger="Market"]').click();
  const notifications = page.locator('[role="menu"] [data-builtin="notifications"]');
  await expect(notifications).toBeVisible();
  await notifications.click();
  await expect(page.getByLabel('Severity filter')).toBeVisible({ timeout: 10_000 });
});
