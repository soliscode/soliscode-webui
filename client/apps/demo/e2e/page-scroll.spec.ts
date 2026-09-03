import { expect, test } from '@playwright/test';

/**
 * #169, for THIS host page. `shell.html` is per-app boilerplate — the demo and demo-system suites
 * share this one, the dev-harness has its own copy — and the rule that keeps the shell a
 * fixed-viewport app lives in each of them. The dev-harness spec of the same name guards the other
 * copy; a page that quietly loses `overflow: hidden` gets its chrome moved by any portal that lands a
 * few pixels outside the window (in Safari: a scrollbar appears, takes space, and the topbar's
 * right-justified cluster slides out from under the pointer).
 */
test('the shell page cannot be scrolled, whatever a portal renders outside it', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });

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
