import { expect, test } from './fixtures';

// #226: `openChoicePopup` positions its list with `left`/`top` from the anchor's rect — onto an element
// that, until this change, had no `position` at all, because the package shipped no `sc-choice-*`
// rules. So the writes were inert and the list rendered in normal flow at the end of `<body>`,
// transparent, nowhere near its anchor.
//
// These assertions need a REAL LAYOUT, which is exactly why nothing caught it: jsdom computes none, so
// every unit test passed on an unpositioned popup, and no bundled app declares the row-inline dropdown
// that opens it. The component harness page mounts it bare, which is the smallest thing that can see
// where it actually lands.

test('the popup lands on its anchor, painted and above the page', async ({ page }) => {
  await page.goto('/');
  const anchor = page.getByTestId('choice-anchor');
  await anchor.click();

  const popup = page.locator('.sc-choice-popup');
  await expect(popup).toBeVisible();

  const [a, p] = await Promise.all([anchor.boundingBox(), popup.boundingBox()]);
  expect(a).not.toBeNull();
  expect(p).not.toBeNull();
  if (a === null || p === null) return;

  // ON the anchor: left-aligned with it, directly below it. The old behaviour put the list at the end
  // of the document, so both of these were off by hundreds of pixels.
  expect(Math.abs(p.x - a.x)).toBeLessThanOrEqual(1);
  expect(Math.abs(p.y - (a.y + a.height))).toBeLessThanOrEqual(1);

  // PAINTED: a transparent popup over the page is what "no rules" actually looked like, and it is not
  // something a position check would notice.
  const painted = await popup.evaluate((el) => {
    const css = getComputedStyle(el);
    return { position: css.position, bg: css.backgroundColor, z: css.zIndex };
  });
  expect(painted.position).toBe('fixed');
  expect(painted.bg).not.toBe('rgba(0, 0, 0, 0)');
  expect(Number(painted.z)).toBeGreaterThan(0);
});

test('a separator and a disabled row draw, now that the rules exist', async ({ page }) => {
  await page.goto('/');
  await page.getByTestId('choice-anchor').click();

  // The separator moved from an inline border to a rule when the premise for the inline one went away.
  const separated = page.locator('.sc-choice-option[data-separator-before="true"]');
  await expect(separated).toHaveCount(1);
  expect(await separated.evaluate((el) => getComputedStyle(el).borderTopWidth)).not.toBe('0px');

  // The disabled row's dimming was also inline for the same reason.
  const disabled = page.locator('.sc-choice-option[aria-disabled="true"]');
  await expect(disabled).toHaveCount(1);
  expect(Number(await disabled.evaluate((el) => getComputedStyle(el).opacity))).toBeLessThan(1);
});

/**
 * The case a row at the bottom of a grid hits, and the one an un-clamped popup fails: the anchor sits
 * at the viewport edge, so a list opened below it would be off-screen with its options unreachable.
 */
test('an anchor at the bottom edge flips the list above it, fully on screen', async ({ page }) => {
  await page.goto('/');
  const anchor = page.getByTestId('choice-anchor-bottom');
  await anchor.click();

  const popup = page.locator('.sc-choice-popup');
  await expect(popup).toBeVisible();

  const box = await popup.boundingBox();
  const viewport = page.viewportSize();
  expect(box).not.toBeNull();
  expect(viewport).not.toBeNull();
  if (box === null || viewport === null) return;

  expect(box.y).toBeGreaterThanOrEqual(0);
  expect(box.y + box.height).toBeLessThanOrEqual(viewport.height + 1);
  expect(box.x).toBeGreaterThanOrEqual(0);
  expect(box.x + box.width).toBeLessThanOrEqual(viewport.width + 1);
});
