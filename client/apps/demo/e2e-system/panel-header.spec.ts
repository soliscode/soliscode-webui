import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';

// #158: the panel header lays out like the shell topbar — menu left, actions right, settings gear
// farthest right — and a ONE-VIEW panel folds its view toolbar into that same row instead of
// stacking a second strip beneath it.
//
// These assertions are geometric, so they belong here and nowhere else: jsdom has no layout, and the
// unit suite can only check that the spacer element exists. "Is it actually on the right" is a
// question only a browser can answer.

const PANEL = '[data-sc-panel="panel.processes"]';
const HEADER = '[data-panel-header="panel.processes"]';

async function boot(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator(`${PANEL} .sc-row`).first()).toBeVisible({ timeout: 20_000 });
}

test('a one-view panel has ONE bar: the view toolbar is inside the panel header', async ({
  page,
}) => {
  await boot(page);
  // The toolbar still exists — it moved, it was not deleted.
  await expect(page.locator(`${HEADER} .sc-view-toolbar`)).toHaveCount(1);
  // ...and there is no second strip below the header inside the view.
  await expect(page.locator(`${PANEL} .sc-panel-view .sc-view-toolbar`)).toHaveCount(0);
});

test('the actions sit on the RIGHT, with the settings gear farthest right', async ({ page }) => {
  await boot(page);
  const box = async (sel: string) => {
    const b = await page.locator(sel).first().boundingBox();
    if (!b) {
      throw new Error(`no box for ${sel}`);
    }
    return b;
  };
  const header = await box(HEADER);
  const kill = await box(`${HEADER} [data-action="kill-process"]`);
  const gear = await box(`${HEADER} [data-panel-settings-trigger="panel.processes"]`);

  // Right-justified: the first action starts past the middle of the bar. Asserting merely "the gear
  // is right of the actions" would pass with everything packed on the left, which is the layout
  // this replaced.
  expect(kill.x).toBeGreaterThan(header.x + header.width / 2);
  // The gear is last, and by a real margin — not merely tied.
  expect(gear.x).toBeGreaterThan(kill.x + kill.width);
  // Nothing sticks out past it.
  const rightmost = await page
    .locator(`${HEADER} button`)
    .evaluateAll((els) => Math.max(...els.map((e) => e.getBoundingClientRect().right)));
  expect(gear.x + gear.width).toBeCloseTo(rightmost, 0);
});

test('a panel whose view has NO toolbar actions folds nothing — and shows no empty row', async ({
  page,
}) => {
  // The fold is decided by whether the view actually has toolbar-slot actions, not merely by the
  // panel having one view. Creating the slot unconditionally made its presence mean "there is
  // content", so a panel like this one rendered an empty padded row with a border — folding a strip
  // that was never going to draw anything.
  //
  // This is the case the unit suite cannot reach: it needs the real `ActionToolbar` deciding it has
  // nothing to render, and a stand-in host with text in it proves the opposite of the point.
  await boot(page);
  const header = page.locator('[data-panel-header="panel.memory"]');
  await expect(header).toHaveCount(1); // it still has its gear
  await expect(header.locator('.sc-view-toolbar')).toHaveCount(0);
  await expect(header.locator('[data-panel-settings-trigger="panel.memory"]')).toHaveCount(1);
  // EXACT child count, not "nothing visible". The folded slot is `display: contents`, so an
  // unnecessary one has zero width and hides from any measurement that filters on size — the first
  // version of this assertion did exactly that and could not tell the two apart.
  //
  // THREE children since #119: the spacer, the overflow, and the gear. Every panel header now has at
  // least one action — the framework's "Move to window…", which inherits into every one of them —
  // so the overflow is present even on a panel whose own view declares nothing. That is the point of
  // it rather than a side effect: a panel with no affordances of its own is exactly where being
  // unable to move it without a drag would hurt most.
  const kids = await header.evaluate((el) => el.children.length);
  expect(kids).toBe(3);
  await expect(header.locator('[data-action="panel-header-overflow"]')).toHaveCount(1);
});

test('a MULTI-view panel keeps its per-view strips', async ({ page }) => {
  // The Gauges panel hosts two views. Their actions act on a specific view, so a panel-level bar
  // could not say which — folding must not apply. Without this the fold would look correct in the
  // only panel anyone checked.
  await boot(page);
  const views = page.locator('[data-sc-panel="panel.gauges"] .sc-panel-view');
  await expect(views).toHaveCount(2);
  await expect(page.locator('[data-panel-header="panel.gauges"] .sc-view-toolbar')).toHaveCount(0);
});
