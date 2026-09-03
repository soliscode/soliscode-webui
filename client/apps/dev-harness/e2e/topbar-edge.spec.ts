import { expect, test } from './fixtures';

/**
 * #169: chrome at the window's edge, and what a three-pixel popup can do to it.
 *
 * The topbar's right cluster is right-justified with a 12px gutter, so its last control sits against
 * the window edge — and that control's TOOLTIP used to render 3px past it. Three pixels of a
 * decorative popup made the whole document horizontally scrollable, and in Safari that cascades: the
 * horizontal scrollbar takes height, the 100%-height page then overflows vertically, the vertical
 * scrollbar takes width, and the right-justified cluster moves out from under the pointer that was
 * reaching for it. The report was "the Settings button moves when I try to click it".
 *
 * Two independent guards, because there are two independent fixes: the popup must fit inside the
 * window, and the page must not be scrollable even when something does not fit.
 */

const SETTINGS = '[data-action="settings"]';

test('a tooltip on the last topbar control fits inside the window, and the chrome does not move', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  const settings = page.locator(SETTINGS);
  await expect(settings).toBeVisible();

  const before = await page.evaluate(
    (sel) => document.querySelector(sel)?.getBoundingClientRect().right ?? null,
    SETTINGS
  );

  await settings.hover();
  await expect(page.locator('.ant-tooltip')).toBeVisible();

  const measured = await page.evaluate((sel) => {
    const de = document.documentElement;
    const tip = document.querySelector('.ant-tooltip')?.getBoundingClientRect();
    return {
      viewport: de.clientWidth,
      tooltipRight: tip?.right ?? null,
      // The consequence that actually bit: a popup outside the viewport extends the SCROLLABLE area.
      documentOverflowX: de.scrollWidth - de.clientWidth,
      settingsRight: document.querySelector(sel)?.getBoundingClientRect().right ?? null,
    };
  }, SETTINGS);

  if (measured.tooltipRight === null) {
    throw new Error('expected the tooltip to be laid out');
  }
  // Fully inside — asserted in pixels, because "visible" is true of a tooltip hanging off the edge.
  expect(measured.tooltipRight).toBeLessThanOrEqual(measured.viewport);
  expect(measured.documentOverflowX).toBe(0);
  // And the button is exactly where it was when the pointer set off towards it.
  expect(measured.settingsRight).toBe(before);
});

test('the shell page cannot be scrolled, whatever a portal renders outside it', async ({
  page,
}) => {
  // The other half, and the one that makes the first non-critical: a fixed-viewport app has no page
  // scroll to give away. Every scroll region inside it (grids, panels, a detached dialog's body) owns
  // its own overflow, so a portal landing outside the window must be clipped, not turned into
  // scrollbars that resize the layout around it.
  //
  // Asserted by SCROLLING it, not by measuring a scrollbar gutter. The first version of this test
  // compared `innerWidth - clientWidth` to 0 and passed with the fix reverted: the test browser draws
  // overlay scrollbars, which take no width, so it was a check that could not fail. `scrollTo()` is no
  // good either — `overflow: hidden` stops the USER scrolling a box, not a script. A real wheel event
  // over the topbar is the thing the report was about.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.evaluate(() => {
    const overflowing = document.createElement('div');
    overflowing.id = 'sc-overflow-probe';
    overflowing.style.cssText = 'position:absolute;left:0;top:0;width:4000px;height:4000px';
    document.body.appendChild(overflowing);
  });
  await page.mouse.move(640, 6); // over the topbar, which scrolls nothing of its own
  await page.mouse.wheel(0, 600);
  await page.mouse.wheel(600, 0);
  const scrolled = await page.evaluate(() => {
    const at = { x: window.scrollX, y: window.scrollY };
    document.querySelector('#sc-overflow-probe')?.remove();
    return at;
  });

  expect(scrolled).toEqual({ x: 0, y: 0 });
});
