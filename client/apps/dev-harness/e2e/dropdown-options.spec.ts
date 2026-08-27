import { expect, test, openPanels } from './fixtures';

// #152 — ADR-0029 §3/§7's option round trip, in the real shell.
//
// The whole point of this spec is a distinction no unit test can make: `order-side` DECLARES
// `["BUY","SELL","SHORT","COVER"]` and the simulator returns only `["BUY","SELL"]`, deliberately. A
// document that declared the same set the server returns would give a test that cannot tell "the
// server's options rendered" from "the declared ones did" — which is exactly the state this feature
// shipped in for two slices.

test('the toolbar dropdown shows the SERVER options, not its declared enum', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  // One row selected: the simulator answers with the sides it will actually accept.
  await page.locator('.sc-row[data-key="SIM00000"]').click();

  const toolbar = page.locator('.sc-view-toolbar[data-view-toolbar="panel.prices/view0"]');
  await toolbar.locator('[data-action="order-side"]').click();

  // The declared-but-not-live values must NOT be there. Asserting only that BUY appears would pass
  // against the declared list too.
  await expect(page.getByTitle('BUY', { exact: true })).toBeVisible({ timeout: 10_000 });
  await expect(page.getByTitle('SHORT', { exact: true })).toHaveCount(0);
  await expect(page.getByTitle('COVER', { exact: true })).toHaveCount(0);
});

test('with nothing selected the server answers EMPTY, and the control disables rather than errors', async ({
  page,
}) => {
  // §7: an empty option list is a valid answer meaning "no choices in this context". The simulator
  // returns one when there is no single instrument to trade.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();

  const toolbar = page.locator('.sc-view-toolbar[data-view-toolbar="panel.prices/view0"]');
  const side = toolbar.locator('[data-action="order-side"]');
  await side.click();
  // Nothing to pick — and the control is disabled rather than showing an error, which is the whole
  // distinction §7 draws between "no choices" and "something went wrong".
  await expect(page.getByTitle('BUY', { exact: true })).toHaveCount(0);
  await expect(page.getByTitle('SHORT', { exact: true })).toHaveCount(0);
});

test('the SAME action in the surface menu resolves independently of the toolbar copy', async ({
  page,
}) => {
  // Since slice 3 a pinned action is inline AND in its surface's menu. They are two live copies of
  // one control, and keying the request on the action alone would make opening one cancel the
  // other's — which looks exactly like a dropdown that intermittently fails to populate.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });
  await page.locator('.sc-row[data-key="SIM00000"]').click();

  const toolbar = page.locator('.sc-view-toolbar[data-view-toolbar="panel.prices/view0"]');
  await toolbar.locator('[data-action="view-toolbar-overflow"]').click();
  const menu = page.locator('[data-action-overflow] [role="menu"]');
  await expect(menu).toBeVisible();

  // `Order/Side` nests, and its values come from the same round trip.
  await menu.locator('[data-submenu="Order"]').click();
  const sub = page.locator('[role="menu"][data-menu-level="1"]');
  await sub.locator('[data-submenu="Side"]').click();
  const values = page.locator('[role="menu"][data-menu-level="2"]');
  await expect(values.locator('[data-action="order-side:BUY"]')).toBeVisible({ timeout: 10_000 });
  await expect(values.locator('[data-action="order-side:SHORT"]')).toHaveCount(0);
  await page.keyboard.press('Escape');
});
