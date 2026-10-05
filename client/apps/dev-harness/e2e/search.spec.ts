import { expect, test, openPanels } from './fixtures';

// #223 / ADR-0040: the server-side search, reached by the framework's Search control and by Cmd/Ctrl+F.
// The dev-harness prices view declares `search` with `symbol` (a `string` column) searchable, so the
// control is offered there; the box is collapsed until something opens it.
//
// End-to-end rather than at unit level because the three things that can each be right alone and wrong
// together are the ACTION (does the shell dispatch reach the view?), the GRID (does the box open and
// filter?) and the SERVER (does the filter actually narrow the rows?). Only a real round trip sees all
// three, and the rows narrowing is the one no unit test can assert.

test('the Search control opens the box and the server narrows the rows', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  // COLLAPSED: present in the DOM, costing no height, until asked for.
  const box = page.locator('.sc-search');
  await expect(box).toBeHidden();

  const toolbar = page.locator('.sc-view-toolbar[data-view-toolbar="panel.prices/view0"]');
  const search = toolbar.locator('[data-action="chrome.search"]');
  await expect(search).toBeVisible();
  await search.click();
  await expect(box).toBeVisible();
  // Opening focuses the input, so a user can type immediately rather than click twice.
  await expect(page.locator('.sc-search-input')).toBeFocused();

  // A query the server has to answer: SIM00001 exists, and the rows that are not it must go. Asserting
  // the SURVIVOR and the absence of a sibling, because "some rows left" is true of a filter that did
  // nothing at all.
  await page.locator('.sc-search-input').fill('SIM00001');
  await expect(page.locator('.sc-row[data-key="SIM00001"]')).toHaveCount(1, { timeout: 15_000 });
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(0);

  // Escape closes AND clears, which puts the dropped rows back — the whole point of clearing on close
  // is that a hidden box must not leave the server filtered.
  await page.locator('.sc-search-input').press('Escape');
  await expect(box).toBeHidden();
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });
});

test('Cmd/Ctrl+F opens the same box with the focus inside the view', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  const box = page.locator('.sc-search');
  await expect(box).toBeHidden();

  // The chord is bound on the VIEW's container, so the focus has to be inside it — which is also what
  // makes it unambiguous with two table panels open.
  await page.locator('.sc-row[data-key="SIM00000"] .sc-cell').first().click();
  await page.keyboard.press('ControlOrMeta+f');
  await expect(box).toBeVisible();
  await expect(page.locator('.sc-search-input')).toBeFocused();
});
