import { expect, test } from './fixtures';

// #278 acceptance: the CPU Load panel is a `kpi` view (features/kpi-tile.md) over `cpu-total-history`,
// declared in metadata alone and rendered by the declared core type on the public panel contract
// (ADR-0052). Only host-independent facts are asserted: the value's FORM (one decimal and the suffix),
// and that the trend draws once the window holds two sweeps.

const PANEL = 'panel.cpu-load';

test('the CPU Load tile shows the total load and draws its trend', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  // Not in the first-run layout, so open it the way a user does.
  await page.getByRole('button', { name: /add panel/i }).click();
  await page.locator(`[data-panel="${PANEL}"]`).click();
  const tile = page.locator(`[data-sc-panel="${PANEL}"] .sc-kpi`);
  await expect(tile).toBeVisible({ timeout: 15_000 });
  await expect(page.locator(`[data-sc-panel="${PANEL}"] .sc-panel-problem`)).toHaveCount(0);

  // The label and its accessible name come from `config.label`.
  await expect(tile.locator('.sc-kpi-label')).toHaveText('CPU, all cores');
  await expect(tile).toHaveAttribute('aria-label', 'CPU, all cores');
  // A percent with exactly one fraction digit (the value itself depends on the host).
  await expect(tile.locator('.sc-kpi-value')).toHaveText(/^\d{1,3}(,\d{3})*\.\d%$/, {
    timeout: 20_000,
  });
  // `change: none`: no change line.
  await expect(tile.locator('.sc-kpi-change')).toBeHidden();
  // Two sweeps (1 Hz) make a line: the polyline gains at least two points.
  await expect
    .poll(
      async () =>
        ((await tile.locator('.sc-kpi-trend polyline').getAttribute('points')) ?? '')
          .split(' ')
          .filter((p) => p !== '').length,
      { timeout: 30_000 }
    )
    .toBeGreaterThanOrEqual(2);
  await expect(tile.locator('.sc-kpi-trend')).toBeVisible();
});
