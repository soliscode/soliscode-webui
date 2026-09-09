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
  // EXACT children, not "nothing visible". The folded slot is `display: contents`, so an unnecessary
  // one has zero width and hides from any measurement that filters on size — the first version of
  // this assertion did exactly that and could not tell the two apart.
  //
  // By IDENTITY, not by count. This assertion was `toBe(3)` and went stale the moment #173 pinned
  // the "Link to" button into every panel header: it then failed with `Expected 3, Received 4`,
  // which says a child appeared and refuses to say which — and the MR that added it did not run this
  // suite, so nobody read the number for two milestones. Naming them makes the next addition a diff
  // a reader can act on, and makes the intended-vs-accidental distinction visible in the failure.
  //
  // Every one of these is here because a panel with NO affordances of its own is exactly where the
  // framework's own affordances matter most: "Move to window…" (#119) and "Link to" (#173) inherit
  // into every header, which is why the overflow and the pinned button are present even though this
  // panel's view declares nothing. What is NOT here is the folded view-toolbar slot — which is the
  // claim this test is named for.
  // Self-OR-descendant, because an action renders inside a wrapper element that carries no marker
  // of its own — reading `dataset` off the child alone reports every one of them as the spacer,
  // which is a mapping that agrees with itself and describes nothing.
  const kids = await header.evaluate((el) =>
    [...el.children].map((child) => {
      const action = child.matches('[data-action]') ? child : child.querySelector('[data-action]');
      if (action !== null) {
        return (action as HTMLElement).dataset['action'];
      }
      const gear = child.matches('[data-panel-settings-trigger]')
        ? child
        : child.querySelector('[data-panel-settings-trigger]');
      return gear !== null ? 'settings-gear' : 'spacer';
    })
  );
  // The order is the layout, and the layout is the shell topbar's (#158): the surface MENU on the
  // left, a spacer, then the pinned actions, then the gear last. Asserting the sequence rather than a
  // set means a control that moves sides fails here too, which is the change a screenshot would catch
  // and a count never would.
  expect(kids).toEqual(['panel-header-overflow', 'spacer', 'chrome.link-panel', 'settings-gear']);

  // …and the same claim GEOMETRICALLY, because the array above reads DOM order. The header's layout
  // comment says DOM order is visual order here — "the gap is a spacer, not `row-reverse` or
  // `order`" — which is true today and is precisely the kind of thing a stylesheet changes without
  // touching this file. One measurement makes the sequence above mean what it says.
  const box = async (selector: string): Promise<{ x: number; right: number }> => {
    const rect = await header.locator(selector).boundingBox();
    return { x: rect?.x ?? 0, right: (rect?.x ?? 0) + (rect?.width ?? 0) };
  };
  const overflow = await box('[data-action="panel-header-overflow"]');
  const link = await box('[data-action="chrome.link-panel"]');
  expect(overflow.right).toBeLessThanOrEqual(link.x);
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
