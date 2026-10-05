import { expect, test, openPanels } from './fixtures';

// #225: nothing set a document `font-family`, so every surface that did not declare its own rendered
// in the UA serif — measured: the dockview tabs and titles, the tab bar, the group view, the panel
// header and the view toolbar all computed to `Times`, while the grid computed to `system-ui` because
// it hardcoded it. The ThemeEngine now writes the one UI font to the document root.
//
// E2E rather than unit, because the claim is about the CASCADE: a unit test can prove the engine
// writes the property, but only a real document proves it reaches dockview chrome the framework never
// styles, and that no AntD reset or dockview rule overrides it on the way down.

/** The one stack, as `ui-font.ts` defines it — computed values come back with double quotes. */
const UI_FONT =
  'system-ui, -apple-system, "Segoe UI", Roboto, "Helvetica Neue", Arial, ' +
  '"Noto Sans", sans-serif, "Apple Color Emoji", "Segoe UI Emoji", "Segoe UI Symbol", ' +
  '"Noto Color Emoji"';

test('every surface shares one font, including the dock chrome the framework never styles', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();

  const fonts = await page.evaluate(() => {
    const ff = (sel: string): string => {
      const el = document.querySelector(sel);
      return el === null ? '(absent)' : getComputedStyle(el).fontFamily;
    };
    return {
      body: getComputedStyle(document.body).fontFamily,
      // Dockview chrome: `dockview.css` declares no font-family at all, so these are pure inheritance.
      tab: ff('.sc-panel-tab'),
      tabTitle: ff('.dv-default-tab-content'),
      tabBar: ff('.dv-tabs-and-actions-container'),
      groupView: ff('.dv-groupview'),
      // Framework chrome that was ALSO serif — this is the half the bug report did not mention.
      panelHeader: ff('.sc-panel-header'),
      viewToolbar: ff('.sc-view-toolbar'),
      // The grid asserts its own family (standalone contract) — it must be the SAME one.
      grid: ff('.sc-grid'),
      cell: ff('.sc-cell'),
    };
  });

  // Asserted by EQUALITY against every surface at once: "they all match each other" would also hold
  // if the engine wrote the wrong value, and "not Times" would hold for any sans-serif at all.
  expect(fonts).toEqual({
    body: UI_FONT,
    tab: UI_FONT,
    tabTitle: UI_FONT,
    tabBar: UI_FONT,
    groupView: UI_FONT,
    panelHeader: UI_FONT,
    viewToolbar: UI_FONT,
    grid: UI_FONT,
    cell: UI_FONT,
  });
});

/**
 * FORM CONTROLS are the surface the root declaration cannot reach: `<button>`, `<input>`, `<select>`
 * and `<textarea>` do not inherit `font-family`, they fall back to the UA's own control font — measured
 * as `Arial` before the reset. So a page that establishes the font still has to make its own controls
 * inherit it, and the framework's raw controls each set `font: inherit` for the same reason.
 *
 * This case exists because that gap survived the first implementation: the unit tests were green, the
 * cascade test above was green, and a `<button>` was still in a different font. Only reading computed
 * values off real controls found it.
 */
test('form controls inherit it too — they do not by default', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();

  // Open the grid's search box so its input and close button exist.
  const search = page.locator('.sc-view-toolbar [data-action="chrome.search"]').first();
  await search.click();
  await expect(page.locator('.sc-search-input')).toBeVisible();

  // EVERY raw control in the document, deduped — not a list of selectors. A named list goes stale the
  // moment a control is added, and the property that actually matters is "no control is different".
  const controls = await page.evaluate(() => {
    const els = [...document.querySelectorAll('button, input, select, textarea')];
    return {
      count: els.length,
      distinct: [...new Set(els.map((el) => getComputedStyle(el).fontFamily))],
      // The strip itself used to carry a SECOND stack (`system-ui, sans-serif`) in a `font:` shorthand,
      // which resolved differently from everywhere else and which no test saw.
      statusbar: getComputedStyle(document.querySelector('.sc-statusbar') as Element).fontFamily,
      // The reset must actually be installed, not merely harmless.
      baseSheet: document.getElementById('sc-base-styles') !== null,
    };
  });

  expect(controls.count).toBeGreaterThan(3); // a floor, so "no control differs" cannot pass vacuously
  expect(controls.distinct).toEqual([UI_FONT]);
  expect(controls.statusbar).toBe(UI_FONT);
  expect(controls.baseSheet).toBe(true);
});

test('an AntD control in a panel shares it too, so the three surfaces agree exactly', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');

  // Any AntD control rendered by the shell: its fontFamily is fed from the same constant, so AntD's
  // own default (which quotes "system-ui", making it a family NAME rather than the generic) is gone.
  const antd = page.locator('.ant-btn').first();
  await expect(antd).toBeVisible();
  expect(await antd.evaluate((el) => getComputedStyle(el).fontFamily)).toBe(UI_FONT);
});
