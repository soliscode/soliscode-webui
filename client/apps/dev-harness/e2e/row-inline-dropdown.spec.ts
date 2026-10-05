import { expect, test, openPanels } from './fixtures';

// #227: a row-inline DROPDOWN — `rowActions` with `control: "dropdown"` + `placement: "row-inline"` —
// is the only declaration shape that reaches `openChoicePopup`, and no bundled application had one.
// demo-system's row-inline action is a button; dev-harness's dropdown was view-toolbar pinned, which
// is an AntD `Select` on a React surface and a different code path entirely.
//
// So the popup's server-resolved options, busy row, truncation note, disabled rows, roving focus and
// focus-restore contract had only ever been exercised by unit tests — and #226 found it had no CSS at
// all, rendering off-anchor and transparent, for as long as it had existed. This spec is the metadata
// path: declared in a document, rendered by the grid's synthetic action column, operated by a user,
// and arriving at the command with the value that was picked.

test('a row-inline dropdown renders in the action column and opens the choice popup', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  // The framework-owned synthetic column (ADR-0029 §3) — NUL-prefixed so it can never collide with a
  // declared column id. Its appearance is the half of this that no bundled app had ever caused.
  const header = page.locator('.sc-grid-header .sc-cell');
  expect(
    await header.evaluateAll((cells) => cells.map((c) => (c as HTMLElement).dataset['col']))
  ).toContain('\u0000sc-row-actions');

  const row = page.locator('.sc-row[data-key="SIM00000"]');
  const affordance = row.locator('.sc-inline-affordance');
  await expect(affordance).toHaveCount(1);

  await affordance.click();

  // The declared enum of the command's unbound param, which is what ADR-0029 §3 requires a dropdown to
  // leave exactly one of. Asserted as the full ordered list: "some options" would pass on a list that
  // dropped or reordered them.
  const popup = page.locator('.sc-choice-popup');
  await expect(popup).toBeVisible();
  expect(
    await page.locator('.sc-choice-option').evaluateAll((os) => os.map((o) => o.textContent))
  ).toEqual(['BUY', 'SELL', 'SHORT', 'COVER']);
});

test('picking a value submits the command WITH it — the round trip', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // A dropdown SUBMITS its pick — it never reaches the command modal — and a successful submit is
  // silent by design (submit-confirm.spec says so in its own words). So the only place the picked value
  // is observable is the blotter the simulator writes every order into, which is why this MR gives that
  // table a panel: a command-fed table nothing could display.
  //
  // BASELINE FIRST, because that blotter is in-process state shared by the whole suite run and the
  // per-test fixture reset clears workspaces, themes and settings — not the book (MR review). Without
  // a baseline this asserts "a SHORT row exists", which a CI retry of a half-failed attempt, or any
  // future spec that picks SHORT, would satisfy without this click submitting anything. Counting
  // before and after makes the assertion about THIS pick.
  const blotter = page.locator('[data-sc-panel="panel.blotter"]');
  const shortOrders = (): ReturnType<typeof blotter.locator> =>
    blotter
      .locator('.sc-row')
      .filter({ has: page.locator('.sc-cell[data-col="symbol"]', { hasText: 'SIM00000' }) })
      .filter({ has: page.locator('.sc-cell[data-col="side"]', { hasText: 'SHORT' }) });

  await openPanels(page, 'panel.blotter');
  await expect(blotter.locator('.sc-grid')).toBeVisible();
  const before = await shortOrders().count();

  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });
  await page.locator('.sc-row[data-key="SIM00000"] .sc-inline-affordance').click();
  await page.locator('.sc-choice-option[data-value="SHORT"]').click();
  await expect(page.locator('.sc-choice-popup')).toHaveCount(0);

  // Back to the blotter and counted under the SAME conditions the baseline was taken in: panels are
  // dock tabs, so the rows leave the DOM while another tab is in front, and a count taken from a
  // hidden panel is not the same measurement.
  await openPanels(page, 'panel.blotter');
  await expect(blotter.locator('.sc-grid')).toBeVisible();

  // SHORT deliberately, not BUY: BUY is the first option and the popup's initial focus, so a pick that
  // silently sent the default rather than the selection would still produce rows — just BUY ones — and
  // leave this count unchanged. The panel sorts by time descending, so a new order is at the top of the
  // virtualised window rather than somewhere off it.
  await expect.poll(async () => shortOrders().count(), { timeout: 15_000 }).toBeGreaterThan(before);
});
