import type { Page, Route } from '@playwright/test';

import { MONOLITH_BASE } from './gateway.js';

import { expect, test, openPanels } from './fixtures';

// Operator panel packs loaded at startup from /packs (ADR-0045 D10, §S5; #275).
//
// tools/e2e-monolith.sh installs two packs into the monolith's webui.packs.dir for this suite: the
// `probe`, built with @soliscode/panel-sdk/vite exactly as a third party's pack would be, and the static
// `stale` fixture, whose install the server itself refuses to serve. Their panels reach the document
// through the dev-only extend endpoint: the bundled dev-harness.json never names them, so a server
// started WITHOUT the packs directory still boots.

const panel = (id: string, type: string): Record<string, unknown> => ({
  id,
  title: id,
  view: { type, table: 'prices', bind: { label: 'symbol' } },
});
const PANELS = [
  panel('panel.probe-widget', 'probe.widget'),
  panel('panel.probe-boom', 'probe.boom'),
  panel('panel.stale-list', 'stale.list'),
];

test.beforeEach(async ({ request }) => {
  const published = await request.post(`${MONOLITH_BASE}/dev/metadata/extend`, {
    data: { panels: PANELS },
  });
  expect(published.status(), await published.text()).toBe(200);
});
test.afterEach(async ({ request }) => {
  await request.post(`${MONOLITH_BASE}/dev/metadata/reset`);
});

async function boot(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
}

const problemTitles = (page: Page) => page.locator('.sc-panel-problem__title:visible');

test('an operator pack renders through /packs, on the shell’s ONE React and ONE antd', async ({
  page,
}) => {
  const bundle = page.waitForResponse((r) => /\/packs\/probe\/probe-[^/]+\.js$/.test(r.url()));
  await boot(page);
  await openPanels(page, 'panel.probe-widget');

  // Loaded same-origin from the UI server, as a module that must not be sniffed.
  const response = await bundle;
  expect(response.status()).toBe(200);
  expect(response.headers()['content-type']).toContain('text/javascript');
  expect(response.headers()['x-content-type-options']).toBe('nosniff');

  const widget = page.getByTestId('probe-widget');
  await expect(widget).toBeVisible({ timeout: 15_000 });
  // The pack's React UI renders and runs hooks (a second React would throw an invalid-hook error), and
  // it receives live rows from the shell's feed.
  await expect
    .poll(async () => Number(await page.getByTestId('probe-rows').textContent()), {
      timeout: 15_000,
    })
    .toBeGreaterThan(0);

  // ONE antd: the shell sets antd's font to its own UI font (#225), which antd's default cannot
  // produce. The pack's useToken reads it, and its Button is styled with it, exactly as a core antd
  // control is. A pack with its own antd would read antd's default stack (-apple-system, …) and fail both.
  await expect(page.getByTestId('probe-font')).toHaveText(/^system-ui/);
  const fontOf = (selector: string) =>
    page
      .locator(selector)
      .first()
      .evaluate((el) => getComputedStyle(el).fontFamily);
  const coreFont = await fontOf('[data-topbar-pins] .ant-select');
  expect(await fontOf('[data-testid="probe-button"]')).toBe(coreFont);

  // And the shared ECharts draws on the element it was given.
  await expect(page.getByTestId('probe-chart').locator('canvas').first()).toBeVisible();
  await expect(problemTitles(page)).toHaveCount(0);
});

test('a pack that throws while rendering blanks only its own panel', async ({ page }) => {
  await boot(page);
  await openPanels(page, 'panel.prices', 'panel.probe-widget', 'panel.probe-boom');

  await expect(problemTitles(page)).toHaveText(['This panel stopped working.'], {
    timeout: 15_000,
  });
  await expect(page.locator('.sc-panel-problem__detail:visible')).toHaveText(
    'probe.boom throws while rendering'
  );
  // Its neighbours keep rendering: the pack beside it, and a core panel.
  await openPanels(page, 'panel.probe-widget');
  await expect(page.getByTestId('probe-widget')).toBeVisible();
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid-body:visible')).toBeVisible();
});

test('a pack the SERVER cannot serve shows the reason the server gave', async ({ page }) => {
  await boot(page);
  await openPanels(page, 'panel.stale-list');
  await expect(problemTitles(page)).toHaveText(["The panel pack 'stale' cannot be loaded."], {
    timeout: 15_000,
  });
  await expect(page.locator('.sc-panel-problem__detail:visible')).toContainText(
    'built from version 0.9.0'
  );
});

/** Hold the index until `release()`, then answer it with `edit` applied to the server's real one. */
function holdIndex(
  page: Page,
  edit: (index: { firstParty: { id: string; version: string }[] }) => void = () => undefined
): Promise<{ release: () => void }> {
  let release: () => void = () => undefined;
  const released = new Promise<void>((resolve) => {
    release = resolve;
  });
  return page
    .route('**/packs/index.json', async (route: Route) => {
      await released;
      const real = await route.fetch();
      const index = (await real.json()) as { firstParty: { id: string; version: string }[] };
      edit(index);
      await route.fulfill({ response: real, json: index });
    })
    .then(() => ({ release }));
}

const skewFinance = (index: { firstParty: { id: string; version: string }[] }): void => {
  for (const p of index.firstParty) {
    if (p.id === 'finance') {
      p.version = '0.0.1';
    }
  }
};

test('an operator panel says it is loading while the index is held, and mounts on release', async ({
  page,
}) => {
  const { release } = await holdIndex(page);
  await boot(page);
  await openPanels(page, 'panel.probe-widget');
  await expect(page.locator('.sc-panel-loading:visible')).toHaveText('Loading panel pack…');
  await expect(page.getByTestId('probe-widget')).toHaveCount(0);
  release();
  await expect(page.getByTestId('probe-widget')).toBeVisible({ timeout: 15_000 });
});

test('a MOUNTED first-party panel switches to the problem when a skewed index arrives after it', async ({
  page,
}) => {
  const { release } = await holdIndex(page, skewFinance);
  await boot(page);
  await openPanels(page, 'panel.candle-chart');
  // First-party panels never wait for the index: it renders while the index is still held.
  await expect(page.locator('.sc-pack-view:visible canvas').first()).toBeVisible({
    timeout: 15_000,
  });
  release();
  await expect(problemTitles(page)).toHaveText(
    ["The panel pack 'finance' differs between the server and this shell."],
    { timeout: 15_000 }
  );
  await expect(page.locator('.sc-panel-problem__detail:visible')).toContainText('finance@0.0.1');
});

test('a first-party panel opened after a skewed index mounts straight into the problem', async ({
  page,
}) => {
  const { release } = await holdIndex(page, skewFinance);
  release();
  const answered = page.waitForResponse(/\/packs\/index\.json$/);
  await boot(page);
  await answered; // the index has settled before the panel opens
  await openPanels(page, 'panel.candle-chart');
  await expect(problemTitles(page)).toHaveText(
    ["The panel pack 'finance' differs between the server and this shell."],
    { timeout: 15_000 }
  );
  await expect(page.locator('.sc-pack-view:visible canvas')).toHaveCount(0);
});

test('an index that is an HTML page: operator panels name the /packs route', async ({ page }) => {
  await page.route('**/packs/index.json', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'text/html',
      body: '<!doctype html><title>app</title>',
    })
  );
  await boot(page);
  await openPanels(page, 'panel.probe-widget');
  await expect(problemTitles(page)).toHaveText(
    ['The panel pack index is unavailable (check the /packs route).'],
    { timeout: 15_000 }
  );
});

for (const [name, answer, title] of [
  ['a missing bundle', { status: 404, body: '' }, "The panel pack 'probe' did not load."],
  [
    'a bundle for another contract',
    {
      status: 200,
      body: "export default { id: 'probe', version: '1.0.0', contract: 2, views: {} };",
    },
    "The panel pack 'probe' is built for contract 2.",
  ],
  [
    'a bundle of another version (a rolling deploy)',
    {
      status: 200,
      body: "export default { id: 'probe', version: '9.9.9', contract: 1, views: {} };",
    },
    "The panel pack 'probe' does not match its declaration.",
  ],
] as const) {
  test(`${name} is the pack panel's problem, never a broken shell`, async ({ page }) => {
    await page.route(/\/packs\/probe\/probe-[^/]+\.js$/, (route) =>
      route.fulfill({ status: answer.status, contentType: 'text/javascript', body: answer.body })
    );
    await boot(page);
    await openPanels(page, 'panel.prices', 'panel.probe-widget');
    await expect(problemTitles(page)).toHaveText([title], { timeout: 15_000 });
    await openPanels(page, 'panel.prices');
    await expect(page.locator('.sc-grid-body:visible')).toBeVisible();
  });
}
