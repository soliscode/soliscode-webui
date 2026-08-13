import { expect, openPanels, pickTheme, test } from './fixtures';

// M6.23 acceptance: the runtime theme switcher repaints the ThemeEngine's `:root` variables and the
// dockview theme class live, with no resubscribe (theme-engine.md §Runtime switching).
test('color theme switch repaints :root tokens + the dockview theme class', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Two per-axis widgets carry the hook since ADR-0023 (the pinned color + density controls).
  const switcher = page.locator('[data-theme-switcher]');
  await expect(switcher.first()).toBeVisible();

  const bg = (): Promise<string> =>
    page.evaluate(() => document.documentElement.style.getPropertyValue('--sc-color-bg-base'));

  const scheme = (): Promise<string> =>
    page.evaluate(() => getComputedStyle(document.documentElement).colorScheme);

  // Default = built-in light theme: --sc-color-bg-base is the literal light anchor (ADR-0020);
  // dockview light; native scrollbars/controls on the light scheme (#116).
  await expect.poll(bg).toBe('#f5f5f5');
  await expect(page.locator('.dockview-theme-light')).toHaveCount(1);
  await expect.poll(scheme).toBe('light');

  // Switch to the built-in dark theme via the pinned theme dropdown (#110).
  await pickTheme(page, 'Color theme', 'dark');

  // :root re-painted to the dark anchor value; dockview switched to the dark class (no resubscribe);
  // color-scheme rides along so native scrollbars/controls go dark too (#116).
  await expect.poll(bg).toBe('#141414');
  await expect(page.locator('.dockview-theme-dark')).toHaveCount(1);
  await expect(page.locator('.dockview-theme-light')).toHaveCount(0);
  await expect.poll(scheme).toBe('dark');
});

// #56: the density switch must visibly resize the streaming grid rows live (the grid derives its row
// height from the --sc-row-height density token and re-reads it on a density change — no resubscribe).
test('density switch resizes grid rows live', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect
    .poll(() => page.locator('.sc-grid-body .sc-row').count(), { timeout: 15_000 })
    .toBeGreaterThan(0);

  const firstRow = page.locator('.sc-grid-body .sc-row').first();
  const rowH = (): Promise<number> => firstRow.evaluate((el) => el.getBoundingClientRect().height);
  const normal = await rowH();
  expect(normal).toBeGreaterThan(0);

  // Compact rows are shorter than normal…
  await pickTheme(page, 'Density', 'compact');
  await expect.poll(rowH).toBeLessThan(normal);
  // …and spacious rows are taller — proving the grid tracks the density token live (no resubscribe).
  await pickTheme(page, 'Density', 'spacious');
  await expect.poll(rowH).toBeGreaterThan(normal);
});

// #134 acceptance: the panel TABS follow density too — they used to render at dockview's flat 35px
// at every density. The principle this pins is as much about what must NOT change: compact removes
// whitespace, it does not zoom the UI out, so the controls' hit targets and the tab text hold their
// size while the strip and its padding compress.
test('density compresses the tab strip — and never the tab controls or text', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  const strip = page.locator('.dv-tabs-and-actions-container').first();
  const closeBtn = page.locator('.sc-tab-close').first();
  await expect(strip).toBeVisible();
  await expect(closeBtn).toBeVisible();

  const box = (loc: typeof strip): Promise<{ w: number; h: number }> =>
    loc.evaluate((el) => {
      const r = el.getBoundingClientRect();
      return { w: Math.round(r.width), h: Math.round(r.height) };
    });
  const fontOf = (loc: typeof strip): Promise<string> =>
    loc.evaluate((el) => getComputedStyle(el).fontSize);
  const tabText = page.locator('.dv-default-tab-content').first();

  const normalStrip = await box(strip);
  const normalControl = await box(closeBtn);
  const normalFont = await fontOf(tabText);

  // Compact: the STRIP shrinks…
  await pickTheme(page, 'Density', 'compact');
  await expect.poll(async () => (await box(strip)).h).toBeLessThan(normalStrip.h);
  // …while the control keeps its hit target and the label keeps its size (never a zoom-out).
  expect(await box(closeBtn)).toEqual(normalControl);
  expect(await fontOf(tabText)).toBe(normalFont);
  // The padding rewrite is what makes the compressed strip work, so assert IT: the strip height
  // is the whole vertical budget (zero vertical padding centres the 20px control row in it), and
  // the horizontal padding follows density. A size comparison here could not fail — the button
  // carries its own inline 20px and a bounding box never shrinks on overflow (review).
  const compactStrip = await box(strip);
  const tab = page.locator('.dv-tabs-and-actions-container .dv-tab').first();
  await expect(tab).toHaveCSS('padding-top', '0px');
  await expect(tab).toHaveCSS('padding-bottom', '0px');
  await expect(tab).toHaveCSS('padding-left', '2px');
  // The #106/#107 edge treatment survives at the smaller height.
  await expect(page.locator('.dv-tab').first()).toHaveCSS('border-bottom-style', 'solid');

  // Spacious grows it back past compact, proving the strip tracks the token in both directions.
  await pickTheme(page, 'Density', 'spacious');
  await expect.poll(async () => (await box(strip)).h).toBeGreaterThan(compactStrip.h);
  expect(await box(closeBtn)).toEqual(normalControl);
});

// #57 acceptance: the dark theme must restyle the grid *internals* (not just the AntD/dockview chrome).
// Slice 2 made the grid consume --sc-* tokens, so a dark switch repaints the grid surface AND the
// right-click column menu (a fixed-position popup that previously hardcoded a white background).
test('dark theme restyles the streaming grid surface and the column menu', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  const grid = page.locator('.sc-grid').first();
  await expect(grid).toBeVisible();
  await expect
    .poll(() => page.locator('.sc-grid-body .sc-row').count(), { timeout: 15_000 })
    .toBeGreaterThan(0);

  const gridBg = (): Promise<string> => grid.evaluate((el) => getComputedStyle(el).backgroundColor);
  // Switch to dark: the grid surface resolves --sc-grid-bg → --sc-color-bg-surface → #1f1f1f.
  await pickTheme(page, 'Color theme', 'dark');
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
  await openPanels(page, 'panel.price-chart');
  const chart = page.locator('.sc-chart').first();
  await expect(chart).toBeVisible();

  const paints = (): Promise<number> =>
    chart.evaluate((el) => Number((el as HTMLElement).dataset.scPaints ?? '0'));
  await expect.poll(paints, { timeout: 15_000 }).toBeGreaterThan(0);
  const before = await paints();

  // Switch to dark → the wrapper disposes and rebuilds the chart with the dark-derived ECharts theme.
  await pickTheme(page, 'Color theme', 'dark');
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
  await page.locator('[data-action="chrome.themes"]').click();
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
  await openPanels(page, 'panel.prices', 'panel.watchlist');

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

  await pickTheme(page, 'Color theme', 'dark');
  await expect(page.locator('.dockview-theme-dark')).toHaveCount(1);
  const darkEdge = await second.evaluate((el) => getComputedStyle(el, '::before').backgroundColor);
  expect(darkEdge).not.toBe('rgba(0, 0, 0, 0)');
  expect(darkEdge).not.toBe(lightEdge);
});
