import { expect, test, openPanels } from './fixtures';

// ADR-0029 §5 (#148 slice 3), in the real shell. The unit tests cover the ordering rule and the
// vectors cover it cross-language; neither can see that the three surfaces actually became menus —
// `menuLocation` was parsed and never read for the whole life of the framework before this slice, so
// "it is wired" and "it renders" have been different claims here more than once.

test('the app menu bar nests a multi-segment path and invokes through the submenu', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // `Market` is declared by `menus[]` AND named by three globals' `menuLocation` — the merge case.
  await page.locator('[data-menu-trigger="Market"]').click();
  const menu = page.locator('[role="menu"][data-menu-level="0"]');
  await expect(menu).toBeVisible();

  // Lowered `menus[]` items first, then a separator, then the authored actions.
  await expect(menu.locator('[data-builtin="notifications"]')).toBeVisible();
  await expect(menu.locator('[role="separator"]')).toHaveCount(2);

  // `Market/Open/Watchlist` nests one level below the bar.
  await menu.locator('[data-submenu="Open"]').click();
  const submenu = page.locator('[role="menu"][data-menu-level="1"]');
  await expect(submenu).toBeVisible();
  await submenu.locator('[data-action="open-watchlist"]').click();

  // The action ran: its panel opened (the dock renders a tab for it), and the menu dismissed itself.
  await expect(page.locator('.dv-tab', { hasText: 'Watchlist' })).toBeVisible({ timeout: 10_000 });
  await expect(page.locator('[role="menu"]')).toHaveCount(0);
});

test('the menu bar is keyboard-operable — arrows move, and a submenu opens with ArrowRight', async ({
  page,
}) => {
  // "It renders" is not the bar this ADR sets; a menu reachable only by mouse is the shape §9's
  // accessibility note exists to refuse.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-menu-trigger="Market"]').click();
  const menu = page.locator('[role="menu"][data-menu-level="0"]');
  await expect(menu).toBeVisible();

  await page.keyboard.press('ArrowDown');
  await expect(menu.locator('[data-menu-item]').first()).toBeFocused();
  await page.keyboard.press('End');
  await expect(menu.locator('[data-menu-item]').last()).toBeFocused();

  // The last item is the `Open` submenu's parent (authored actions sort after the lowered item);
  // ArrowRight opens it and focus lands inside.
  await page.keyboard.press('Home');
  await menu.locator('[data-submenu="Open"]').focus();
  await page.keyboard.press('ArrowRight');
  await expect(
    page.locator('[role="menu"][data-menu-level="1"] [data-menu-item]').first()
  ).toBeFocused();
  await page.keyboard.press('Escape');
});

test('the row context menu groups its actions with separators', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  await page.locator('.sc-row[data-key="SIM00000"]').click({ button: 'right' });
  const menu = page.locator('[data-row-menu] [role="menu"]');
  await expect(menu).toBeVisible();
  // Two groups (`1_row`, `2_cmd`) → exactly one separator between them, which is what a flat row
  // menu gets instead of nesting.
  await expect(menu.locator('[role="separator"]')).toHaveCount(1);
  await expect(menu.locator('[data-action="row-open-watchlist"]')).toBeVisible();
  await page.keyboard.press('Escape');
});

test('the view toolbar overflow is the surface menu, holding every member', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();

  const toolbar = page.locator('.sc-view-toolbar[data-view-toolbar="panel.prices/view0"]');
  await toolbar.locator('[data-action="view-toolbar-overflow"]').click();
  const menu = page.locator('[data-action-overflow] [role="menu"]');
  await expect(menu).toBeVisible();

  // The menu is the COMPLETE list — a pinned action appears inline AND here. Before this slice the
  // overflow held only what the strip had pushed out.
  await expect(menu.locator('[data-action="prices-detail"]')).toBeVisible();
  await expect(toolbar.locator('[data-action="prices-detail"]')).toBeVisible();
  // …and `Order/Bulk` nests, because a view path is a path like any other.
  await expect(menu.locator('[data-submenu="Order"]')).toBeVisible();
  await page.keyboard.press('Escape');
});
