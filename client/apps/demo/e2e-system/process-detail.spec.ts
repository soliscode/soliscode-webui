import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';
import { linkPanelTo } from '../e2e/helpers';

/**
 * The process-detail panel (#180 slice 1, ADR-0033): a `record` view scoped by a view PARAMETER that
 * a `parameter` consume reaction writes.
 *
 * Authored entirely in server metadata — a `record` view, one param, one consume rule — so what this
 * suite proves is that the framework carries it end to end: publish accepts the document, the client
 * interprets it, the link writes the param, the param scopes the subscription, and the row that
 * comes back is the one that was clicked.
 *
 * It needs a browser and a server. The unit suite can pin the four states and the atomic write over a
 * fake channel, but "the row on screen is the process you clicked" spans the emit, the bus, the
 * reaction, the resubscribe and the render — every seam this slice adds, and the only place they are
 * all real at once.
 */

const DETAIL = '[data-sc-panel="panel.process-detail"]';
const PROCESSES = '[data-sc-panel="panel.processes"]';

async function boot(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator(`${PROCESSES} .sc-row`).first()).toBeVisible({ timeout: 20_000 });
}

/** Open the detail panel from the catalog — it is not in the first-run layout. */
async function openDetail(page: Page): Promise<void> {
  await page.getByRole('button', { name: /add panel/i }).click();
  await page.locator('[data-panel="panel.process-detail"]').click();
  const drawer = page.locator('.ant-drawer-content');
  if (await drawer.isVisible()) {
    await page.keyboard.press('Escape');
    await expect(drawer).toBeHidden();
  }
  await expect(page.locator(DETAIL)).toBeVisible({ timeout: 15_000 });
}

test('a record view starts UNSET, and says so rather than showing an arbitrary row', async ({
  page,
}) => {
  // Unset is a state, not a default (ADR-0033 §1). A detail panel that opened on whichever process
  // happened to sort first would be a wrong answer that looks like a right one.
  await boot(page);
  await openDetail(page);
  await expect(page.locator(`${DETAIL} [data-testid="record-view"]`)).toHaveAttribute(
    'data-state',
    'unset'
  );
});

test('linking it to Processes and clicking a row shows THAT process', async ({ page }) => {
  await boot(page);
  await openDetail(page);
  await linkPanelTo(page, 'panel.process-detail', 'Processes');

  // Bring Processes forward and click a row. The detail panel is keep-alive behind it — it declares
  // linking — so it keeps its subscription while hidden.
  await page
    .locator('.sc-panel-tab', { hasText: 'Processes' })
    .locator('.dv-default-tab-content')
    .click();
  const rows = page.locator(`${PROCESSES} .sc-grid-body .sc-row`);
  await expect.poll(() => rows.count(), { timeout: 20_000 }).toBeGreaterThan(1);

  /**
   * Click a row and read back WHAT WAS SELECTED, rather than reading a row and trusting it to still
   * be there when the click lands.
   *
   * The processes table is live and sorted by CPU%, so rows reorder between samples: an earlier
   * version of this spec read `nth(1)`'s pid, clicked `nth(1)`, and compared the detail against a
   * process that had moved in between — it failed with two real pids, neither of them wrong. The
   * selection is keyed by row, so reading it after the click is the only account of what happened.
   */
  const selectRow = async (index: number): Promise<{ pid: string; name: string }> => {
    await rows.nth(index).locator('[data-col="pid"]').click();
    const selected = page.locator(`${PROCESSES} .sc-row.sc-selected`);
    await expect(selected).toHaveCount(1);
    return {
      pid: ((await selected.locator('[data-col="pid"]').textContent()) ?? '').trim(),
      name: ((await selected.locator('[data-col="name"]').textContent()) ?? '').trim(),
    };
  };
  const showDetail = async (): Promise<void> => {
    await page
      .locator('.sc-panel-tab', { hasText: 'Process Detail' })
      .locator('.dv-default-tab-content')
      .click();
  };
  const showProcesses = async (): Promise<void> => {
    await page
      .locator('.sc-panel-tab', { hasText: 'Processes' })
      .locator('.dv-default-tab-content')
      .click();
  };

  const first = await selectRow(0);
  expect(first.pid).not.toBe('');

  await showDetail();
  const record = page.locator(`${DETAIL} [data-testid="record-view"]`);
  await expect(record).toHaveAttribute('data-state', 'found', { timeout: 20_000 });
  // The row that was clicked, by BOTH its key and a non-key field: the pid alone would also pass if
  // the view were echoing the scope it was given rather than the row the server returned.
  await expect(page.locator(`${DETAIL} [data-value="pid"]`)).toHaveText(first.pid);
  await expect(page.locator(`${DETAIL} [data-value="name"]`)).toHaveText(first.name);
  // Every column of the bound table, not just the mapped one — "all the process info" is the point.
  await expect(page.locator(`${DETAIL} [data-value="state"]`)).toBeVisible();
  await expect(page.locator(`${DETAIL} [data-value="threadCount"]`)).toBeVisible();

  // A SECOND selection re-points it — the param is a live scope, not a one-shot seed.
  await showProcesses();
  let second = await selectRow(1);
  if (second.pid === first.pid) {
    // The list reordered under the first click; take the next row rather than asserting a re-point
    // that is not one.
    second = await selectRow(2);
  }
  expect(second.pid).not.toBe(first.pid);
  await showDetail();
  await expect(page.locator(`${DETAIL} [data-value="pid"]`)).toHaveText(second.pid, {
    timeout: 20_000,
  });
  await expect(page.locator(`${DETAIL} [data-value="name"]`)).toHaveText(second.name);
});
