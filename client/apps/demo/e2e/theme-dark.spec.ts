import { expect, test } from '@playwright/test';

// Dark-mode theming guard (issue #64). A **differential DOM** check: snapshot every visible surface's
// computed background in LIGHT mode, switch to the built-in dark theme, then re-read the SAME nodes — a
// theme switch is a `:root` var repaint (no remount), so the element refs persist. A "light island" is a
// surface still painting an opaque LIGHT background in dark mode: a component that never adopted the theme
// (e.g. an unstyled native control, or an AntD root outside the shell's ConfigProvider). Deterministic and
// self-describing — the failure names the offending selector(s), unlike a screenshot diff.

// Shared browser-side helpers (parse a CSS colour, relative luminance, a short readable selector).
const HELPERS = `
  const parse = (c) => {
    const m = /rgba?\\(([^)]+)\\)/.exec(c);
    if (!m) return null;
    const p = m[1].split(',').map((s) => Number(s.trim()));
    return { r: p[0], g: p[1], b: p[2], a: p[3] === undefined ? 1 : p[3] };
  };
  const luminance = (r, g, b) => (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255;
  const selector = (el) => {
    const cls = typeof el.className === 'string' && el.className.trim()
      ? '.' + el.className.trim().split(/\\s+/).slice(0, 3).join('.') : '';
    return el.tagName.toLowerCase() + cls;
  };
  // A visible element painting its own opaque background (not transparent/inherited).
  const surfaceBg = (el) => {
    const r = el.getBoundingClientRect();
    if (r.width < 12 || r.height < 12) return null;
    const cs = getComputedStyle(el);
    if (cs.visibility === 'hidden' || cs.display === 'none' || Number(cs.opacity) === 0) return null;
    const bg = parse(cs.backgroundColor);
    return bg && bg.a >= 0.5 ? { bg, css: cs.backgroundColor } : null;
  };
`;

// Collect visible opaque surfaces and stash the element refs on `window` so the post-switch pass can
// re-measure the very same nodes for the differential.
const SNAPSHOT_LIGHT = `(() => {
  ${HELPERS}
  const surfaces = [];
  for (const el of Array.from(document.querySelectorAll('body *'))) {
    const s = surfaceBg(el);
    if (s) surfaces.push({ el, sel: selector(el), bgLight: s.css });
  }
  window.__scThemeProbe = surfaces;
  return surfaces.length;
})()`;

// Re-measure the stashed nodes now the theme is dark; return the light islands, aggregated by selector. An
// UNTHEMED island is light AND identical in both modes (it ignored the switch). A surface whose colour
// CHANGED is either themed (now dark, skipped) or a data-driven accent (e.g. a green/red price-flash cell)
// — intentional, not a theming bug.
const FIND_ISLANDS_DIFFERENTIAL = `(() => {
  ${HELPERS}
  const agg = new Map();
  for (const s of window.__scThemeProbe ?? []) {
    if (!s.el.isConnected) continue;
    const cur = surfaceBg(s.el);
    if (!cur) continue;
    if (luminance(cur.bg.r, cur.bg.g, cur.bg.b) <= 0.5) continue; // dark enough
    if (cur.css !== s.bgLight) continue; // changed with the theme ⇒ themed or data accent, not an island
    const rec = agg.get(s.sel) ?? { sel: s.sel, count: 0, bg: cur.css };
    rec.count += 1;
    agg.set(s.sel, rec);
  }
  return [...agg.values()].sort((a, b) => b.count - a.count);
})()`;

// Dark-only scan (no light baseline) for surfaces opened AFTER the differential snapshot, e.g. the
// notification panel. In dark mode any opaque LIGHT surface is a theming bug; skip transient data flashes.
const FIND_ISLANDS_DARK_ONLY = `(() => {
  ${HELPERS}
  const agg = new Map();
  for (const el of Array.from(document.querySelectorAll('body *'))) {
    const s = surfaceBg(el);
    if (!s) continue;
    if (luminance(s.bg.r, s.bg.g, s.bg.b) <= 0.5) continue;
    const sel = selector(el);
    if (/flash|selected/.test(sel)) continue; // transient / selection data highlights are intentional
    const rec = agg.get(sel) ?? { sel, count: 0, bg: s.css };
    rec.count += 1;
    agg.set(sel, rec);
  }
  return [...agg.values()].sort((a, b) => b.count - a.count);
})()`;

test('dark mode applies to every surface — no light islands', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  // The demo opens the Market layout by default (watchlist, chart, blotter, and the order-entry FORM
  // visible — the form's AntD inputs are the reported bug). Wait for both a grid and the form input.
  await expect(page.locator('.sc-grid').first()).toBeVisible({ timeout: 20_000 });
  // Bring the Order Entry form to front (robust against a restored workspace / tab state) so its AntD
  // inputs — the reported bug — are in the snapshot.
  await page.locator('.sc-catalog-item', { hasText: 'Order Entry' }).click();
  await expect(page.locator('.ant-input-number').first()).toBeVisible({ timeout: 20_000 });

  // Snapshot every light-mode surface (chrome menu/catalog, grids, and the order form).
  const surfaceCount = await page.evaluate(SNAPSHOT_LIGHT);
  expect(surfaceCount, 'expected to find opaque surfaces to check').toBeGreaterThan(10);

  // Switch to the built-in dark theme; wait for the :root repaint.
  await page.locator('[data-theme-switcher]').getByText('dark', { exact: true }).click();
  await expect
    .poll(() =>
      page.evaluate(() => document.documentElement.style.getPropertyValue('--sc-color-bg-base'))
    )
    .toBe('#141414');

  // The :root vars switch synchronously, but AntD in the main tree re-themes on the NEXT React render
  // (shell onChange → setThemeTick → ConfigProvider re-derive). Wait for that to settle — poll a main-tree
  // AntD control (the switcher's Segmented) until it is dark — else we'd catch a transient light flash.
  await expect
    .poll(() =>
      page.evaluate(() => {
        const seg = document.querySelector('.ant-segmented');
        const m = seg ? /rgba?\(([^)]+)\)/.exec(getComputedStyle(seg).backgroundColor) : null;
        const p = m?.[1]?.split(',').map((s) => Number(s.trim())) ?? [];
        const r = p[0] ?? 255;
        const g = p[1] ?? 255;
        const b = p[2] ?? 255;
        return (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255;
      })
    )
    .toBeLessThan(0.5);

  // (1) Differential: the default layout's surfaces (chrome + grids + order form) must all be dark now.
  const islands = await page.evaluate(FIND_ISLANDS_DIFFERENTIAL);
  expect(
    islands,
    `dark-mode light islands in the default layout (should be none):\n${JSON.stringify(islands, null, 2)}`
  ).toEqual([]);

  // (2) Also exercise the builtin Notifications panel — another separately-mounted AntD root. Open it (it
  // tabs over the order form) and dark-scan: its severity Select / buttons must be dark too.
  await page.locator('.sc-catalog-item', { hasText: 'Notifications' }).click();
  await expect(page.getByText('All severities')).toBeVisible({ timeout: 10_000 });
  // Open the severity Select so its dropdown — an AntD overlay portalled to document.body — is scanned
  // too; the popup inherits the panel's ConfigProvider, so it must be dark as well.
  await page.locator('.ant-select', { hasText: 'All severities' }).click();
  await expect(page.locator('.ant-select-dropdown').first()).toBeVisible({ timeout: 5_000 });
  const notifIslands = await page.evaluate(FIND_ISLANDS_DARK_ONLY);
  expect(
    notifIslands,
    `dark-mode light islands with the notifications panel open (should be none):\n${JSON.stringify(notifIslands, null, 2)}`
  ).toEqual([]);
});
