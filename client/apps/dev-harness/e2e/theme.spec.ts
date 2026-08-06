import { expect, test } from './fixtures';

// M6.23 acceptance: the runtime theme switcher repaints the ThemeEngine's `:root` variables and the
// dockview theme class live, with no resubscribe (theme-engine.md §Runtime switching).
test('color theme switch repaints :root tokens + the dockview theme class', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  const switcher = page.locator('[data-theme-switcher]');
  await expect(switcher).toBeVisible();

  const bg = (): Promise<string> =>
    page.evaluate(() => document.documentElement.style.getPropertyValue('--sc-color-bg-base'));

  // Default = built-in light theme: --sc-color-bg-base is the literal light anchor (ADR-0020);
  // dockview light.
  await expect.poll(bg).toBe('#f5f5f5');
  await expect(page.locator('.dockview-theme-light')).toHaveCount(1);

  // Switch to the built-in dark theme via the segmented control (a visible label, no portal).
  await switcher.getByText('dark', { exact: true }).click();

  // :root re-painted to the dark anchor value; dockview switched to the dark class (no resubscribe).
  await expect.poll(bg).toBe('#141414');
  await expect(page.locator('.dockview-theme-dark')).toHaveCount(1);
  await expect(page.locator('.dockview-theme-light')).toHaveCount(0);
});

// #56: the density switch must visibly resize the streaming grid rows live (the grid derives its row
// height from the --sc-row-height density token and re-reads it on a density change — no resubscribe).
test('density switch resizes grid rows live', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect
    .poll(() => page.locator('.sc-grid-body .sc-row').count(), { timeout: 15_000 })
    .toBeGreaterThan(0);

  const firstRow = page.locator('.sc-grid-body .sc-row').first();
  const rowH = (): Promise<number> => firstRow.evaluate((el) => el.getBoundingClientRect().height);
  const normal = await rowH();
  expect(normal).toBeGreaterThan(0);

  const density = page.locator('[data-theme-switcher]');
  // Compact rows are shorter than normal…
  await density.getByText('compact', { exact: true }).click();
  await expect.poll(rowH).toBeLessThan(normal);
  // …and spacious rows are taller — proving the grid tracks the density token live (no resubscribe).
  await density.getByText('spacious', { exact: true }).click();
  await expect.poll(rowH).toBeGreaterThan(normal);
});

// #57 acceptance: the dark theme must restyle the grid *internals* (not just the AntD/dockview chrome).
// Slice 2 made the grid consume --sc-* tokens, so a dark switch repaints the grid surface AND the
// right-click column menu (a fixed-position popup that previously hardcoded a white background).
test('dark theme restyles the streaming grid surface and the column menu', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await page.locator('[data-panel="panel.prices"]').first().click();
  const grid = page.locator('.sc-grid').first();
  await expect(grid).toBeVisible();
  await expect
    .poll(() => page.locator('.sc-grid-body .sc-row').count(), { timeout: 15_000 })
    .toBeGreaterThan(0);

  const gridBg = (): Promise<string> => grid.evaluate((el) => getComputedStyle(el).backgroundColor);
  // Switch to dark: the grid surface resolves --sc-grid-bg → --sc-color-bg-surface → #1f1f1f.
  await page.locator('[data-theme-switcher]').getByText('dark', { exact: true }).click();
  await expect.poll(gridBg).toBe('rgb(31, 31, 31)');

  // The column menu (right-click a header cell) is a fixed popup; it must also paint dark
  // (--sc-color-bg-elevated → #262626), not the old hardcoded white.
  await page.locator('.sc-grid-header .sc-cell').first().click({ button: 'right' });
  const menu = page.locator('.sc-col-menu');
  await expect(menu).toBeVisible();
  await expect
    .poll(() => menu.evaluate((el) => getComputedStyle(el).backgroundColor))
    .toBe('rgb(38, 38, 38)');
});

// #57 acceptance: ECharts can't read CSS vars, so the chart wrapper re-derives its theme and re-inits
// on a theme switch (charts.md; solis-chart re-init). Proven by the paint counter advancing after the
// switch — the chart disposed + rebuilt with the dark-derived theme (not a stale light canvas).
test('chart re-themes (re-inits) on a theme switch', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await page.locator('[data-panel="panel.price-chart"]').first().click();
  const chart = page.locator('.sc-chart').first();
  await expect(chart).toBeVisible();

  const paints = (): Promise<number> =>
    chart.evaluate((el) => Number((el as HTMLElement).dataset.scPaints ?? '0'));
  await expect.poll(paints, { timeout: 15_000 }).toBeGreaterThan(0);
  const before = await paints();

  // Switch to dark → the wrapper disposes and rebuilds the chart with the dark-derived ECharts theme.
  await page.locator('[data-theme-switcher]').getByText('dark', { exact: true }).click();
  await expect.poll(paints).toBeGreaterThan(before);
});

// M6.31 acceptance: copy a built-in → edit → save an owned user theme (persisted over WS_* → the server
// ThemeRepository) → it live-switches; built-in/app themes are read-only (copy-only, no delete).
test('theme editor: copy a built-in, save a user theme (live-switch), built-ins read-only', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await expect(page.locator('.dockview-theme-light')).toHaveCount(1); // default = light

  // Open the theme editor.
  await page.locator('[data-action="themes"]').click();
  const editor = page.locator('[data-theme-editor]');
  await expect(editor).toBeVisible();

  // Built-in themes are read-only: each row offers Copy but never Delete.
  const darkRow = editor.locator('.ant-list-item', { hasText: 'theme.dark' });
  await expect(darkRow.getByRole('button', { name: 'Copy' })).toBeVisible();
  await expect(editor.getByRole('button', { name: 'Delete' })).toHaveCount(0);

  // Copy the dark built-in → an owned draft; rename it.
  await darkRow.getByRole('button', { name: 'Copy' }).click();
  const nameInput = page.getByLabel('Theme name');
  await expect(nameInput).toBeVisible();
  await nameInput.fill('My Dark');

  // Save → WS_PUT theme to the real server ThemeRepository, then live-switch to the owned theme.
  await editor.getByRole('button', { name: 'Save' }).click();

  // Live-switch applied: the saved copy of the dark theme is active (dockview dark).
  await expect(page.locator('.dockview-theme-dark')).toHaveCount(1);
  await expect(page.locator('.dockview-theme-light')).toHaveCount(0);

  // The owned theme is now listed with a Delete action (only owned themes are deletable).
  const mineRow = editor.locator('.ant-list-item', { hasText: 'My Dark' });
  await expect(mineRow.getByRole('button', { name: 'Delete' })).toBeVisible();
});

// #106: the dock chrome follows the theme. Stock dockview separated tabs by background contrast
// alone and ignored our tokens entirely; the layout package's dock-theme bridge binds the --dv-*
// chrome to the --sc-dock-* tokens and draws real edges off the strong border anchor. This pins
// both halves: the edges EXIST (non-transparent, 1px) and they FOLLOW the theme (light and dark
// resolve different colors through the same var chain).
test('the dock chrome has visible, theme-following edges in both modes', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await page.locator('[data-panel="panel.prices"]').first().click();
  await page.locator('[data-panel="panel.watchlist"]').first().click();

  // Adjacent-tab separation is EXACTLY 1px (Codex !291: a blanket tab border would double
  // dockview's own ::before divider to 2px): the internal edge is the second tab's divider
  // alone — the first tab carries no physical border — and only the LAST tab has the real
  // trailing border.
  const first = page.locator('.dv-tab').first();
  const second = page.locator('.dv-tab').nth(1);
  expect(await first.evaluate((el) => getComputedStyle(el).borderRightWidth)).toBe('0px');
  expect(await second.evaluate((el) => getComputedStyle(el, '::before').width)).toBe('1px');
  expect(await second.evaluate((el) => getComputedStyle(el).borderRightWidth)).toBe('1px');
  // The connected-tab treatment (#107): the boundary line lives on the INACTIVE tabs and the
  // empty bar space; the ACTIVE tab's bottom border is transparent, merging it with its panel.
  // (The last-opened panel is the active one — here `second`.)
  const firstBottom = await first.evaluate((el) => getComputedStyle(el).borderBottomColor);
  expect(await first.evaluate((el) => getComputedStyle(el).borderBottomWidth)).toBe('1px');
  expect(firstBottom).not.toBe('rgba(0, 0, 0, 0)');
  expect(await second.evaluate((el) => getComputedStyle(el).borderBottomColor)).toBe(
    'rgba(0, 0, 0, 0)'
  );
  const voidBar = page.locator('.dv-void-container').first();
  await expect
    .poll(() => voidBar.evaluate((el) => getComputedStyle(el).borderBottomWidth))
    .toBe('1px');
  const lightEdge = await second.evaluate((el) => getComputedStyle(el, '::before').backgroundColor);
  expect(lightEdge).not.toBe('rgba(0, 0, 0, 0)');

  await page.getByText('dark', { exact: true }).click();
  await expect(page.locator('.dockview-theme-dark')).toHaveCount(1);
  const darkEdge = await second.evaluate((el) => getComputedStyle(el, '::before').backgroundColor);
  expect(darkEdge).not.toBe('rgba(0, 0, 0, 0)');
  expect(darkEdge).not.toBe(lightEdge);
});
