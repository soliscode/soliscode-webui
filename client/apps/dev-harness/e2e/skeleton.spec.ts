import { expect, test } from '@playwright/test';

// M0.3 acceptance: two top-level windows share ONE connection via the SharedWorker.
// Same browser context ⇒ shared SharedWorker ⇒ one WebSocket/session. Both windows reach
// 'connected' and report the SAME server session id (proving a single shared socket).
test('two windows share one SWP connection', async ({ browser }) => {
  const context = await browser.newContext();
  const a = await context.newPage();
  const b = await context.newPage();

  await a.goto('/');
  await b.goto('/');

  await expect(a.getByTestId('state')).toHaveText('connected');
  await expect(b.getByTestId('state')).toHaveText('connected');

  const sessionA = await a.getByTestId('session').textContent();
  const sessionB = await b.getByTestId('session').textContent();

  expect(sessionA).toBeTruthy();
  expect(sessionA).toBe(sessionB);

  await context.close();
});
