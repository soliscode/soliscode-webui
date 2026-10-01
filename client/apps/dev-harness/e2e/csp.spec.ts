import { SWP_PORT } from './gateway.js';

import { expect, test } from './fixtures';
import type { Page } from '@playwright/test';

// The CSP gate (ADR-0025, #140). doc 09 §Server-side hardening has specified a strict CSP since it
// was written; this proves the one now served is real AND that the app works under it.
//
// Division of labour with `pnpm csp:test`: the POLICY is pinned at unit level, where it is
// deterministic — which directives, which sources, what the dev delta may contain. This file asserts
// only what a browser can answer: that the header is actually on the response, and that nothing the
// app genuinely needs is blocked by it.
//
// The functional assertions are the point. A `securitypolicyviolation` listener alone is not
// sufficient evidence: violations raised inside the SharedWorker realm do not surface on the page,
// and a policy that killed the worker outright would produce a suspiciously quiet event stream. So
// every case below also asserts the app reached a working state.
//
// TRAP, if you are changing the policy: `reuseExistingServer` is on outside CI, and `vite preview`
// reads vite.config.ts ONCE at startup. A preview server left running from an earlier run keeps
// serving the OLD header, so this whole file goes green against a policy you just broke — I proved
// that accidentally by deleting the SWP origin from `connect-src` and watching all five pass. Kill
// the preview (`lsof -ti:4173 | xargs kill`) before trusting a run that follows a policy edit.
//
// Mutation-tested, with the servers killed first, so the assertions are known to bite:
//   connect-src without the SWP origin -> 4 of 5 fail (nothing can connect)
//   worker-src 'none'                  -> 3 fail, and the fallback test correctly still PASSES,
//                                         because that rung deliberately uses no SharedWorker

/** Directive → sources, parsed from the real header rather than matched as a substring. */
function parseCsp(header: string): Record<string, string[]> {
  const parsed: Record<string, string[]> = {};
  for (const part of header.split(';')) {
    const [name, ...sources] = part.trim().split(/\s+/);
    if (name !== undefined && name !== '') {
      parsed[name] = sources;
    }
  }
  return parsed;
}

/**
 * Collect CSP violations. MUST be installed before navigation — `addInitScript` runs in every new
 * document before page scripts, which a `page.on('console')` filter or a post-goto listener would
 * both miss for anything violated during initial parse.
 */
async function collectViolations(page: Page): Promise<() => Promise<string[]>> {
  await page.addInitScript(() => {
    const w = window as unknown as { __cspViolations?: string[] };
    w.__cspViolations = [];
    document.addEventListener('securitypolicyviolation', (e) => {
      w.__cspViolations?.push(
        `${e.violatedDirective} blocked ${e.blockedURI || '(inline)'} @ ${e.sourceFile}`
      );
    });
  });
  return async () =>
    await page.evaluate(
      () => (window as unknown as { __cspViolations?: string[] }).__cspViolations ?? []
    );
}

test('the shell is served with the strict policy, and boots under it', async ({ page }) => {
  const violations = await collectViolations(page);

  const response = await page.goto('/shell.html');
  const header = response?.headers()['content-security-policy'];
  expect(header, 'no Content-Security-Policy header on the shell').toBeTruthy();

  const csp = parseCsp(header ?? '');

  // The directive doc 09 names explicitly. If this ever loosens, that is the whole control gone.
  expect(csp['script-src']).toEqual(["'self'"]);
  expect(csp['default-src']).toEqual(["'none'"]);
  expect(csp['frame-ancestors']).toEqual(["'none'"]);
  expect(csp['object-src']).toEqual(["'none'"]);
  expect(csp['base-uri']).toEqual(["'none'"]);
  // preview must not carry the dev-only allowance.
  expect(csp['worker-src']).toEqual(["'self'"]);
  // The socket lives on another port, so it has to be named.
  expect(csp['connect-src']).toContain(`ws://localhost:${SWP_PORT}`);

  // Companion headers.
  const headers = response?.headers() ?? {};
  expect(headers['x-content-type-options']).toBe('nosniff');
  expect(headers['x-frame-options']).toBe('DENY');
  expect(headers['referrer-policy']).toBe('no-referrer');

  // FUNCTIONAL: the SharedWorker owns the connection, so `connected` proves worker-src and
  // connect-src are both right. This is the assertion that would fail if the policy were wrong.
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  expect(await violations()).toEqual([]);
});

test('runtime-injected stylesheets are not blocked by the policy', async ({ page }) => {
  const violations = await collectViolations(page);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });

  // This is what makes style-src 'unsafe-inline' load-bearing: several modules append a <style> to
  // document.head at runtime (the dock theme, the grid, the dialog reduced-motion block, and AntD's
  // cssinjs). Assert on the INJECTED SHEET rather than on a rendered panel, so the test proves the
  // directive works without depending on which views happen to be open.
  // WAIT for the sheet rather than snapshotting: the dock mounts asynchronously after `connected`,
  // so reading the style list immediately is a race — it made this test flaky exactly once before
  // this poll was added, which is precisely how an e2e flake gets normalised (#130).
  await expect
    .poll(
      () => page.evaluate(() => document.getElementById('sc-dock-theme')?.textContent.length ?? 0),
      { timeout: 20_000 }
    )
    .toBeGreaterThan(0);

  // More than one injector should have run by now; the dock theme is just the one with a stable id.
  const injected = await page.evaluate(() =>
    [...document.querySelectorAll('style')]
      .map((el) => ({ id: el.id, length: el.textContent.length }))
      .filter((entry) => entry.length > 0)
  );
  expect(injected.length, 'no runtime <style> survived the policy').toBeGreaterThan(0);

  // Present is not the same as APPLIED — a blocked <style> still sits in the DOM, and reading a
  // computed property off a dock element mostly proves the element exists. So inject a sentinel
  // sheet the same way the app's injectors do and read back a value only that rule can produce.
  // This is the direct test of `style-src 'unsafe-inline'` for runtime injection, independent of
  // any dock/AntD internals.
  const sentinel = await page.evaluate(() => {
    const style = document.createElement('style');
    style.textContent = '#sc-csp-sentinel { outline-width: 7px; }';
    document.head.appendChild(style);
    const probe = document.createElement('div');
    probe.id = 'sc-csp-sentinel';
    document.body.appendChild(probe);
    const applied = getComputedStyle(probe).outlineWidth;
    probe.remove();
    style.remove();
    return applied;
  });
  expect(sentinel, 'a runtime-injected <style> did not take effect').toBe('7px');

  expect(await violations()).toEqual([]);
});

test('the leader-fallback rung works under the policy', async ({ page }) => {
  // ADR-0005: without a SharedWorker the socket is owned by a window, so the SAME connect-src has
  // to hold in the window realm. A policy that only happened to work for the worker would pass the
  // first test and fail here.
  const violations = await collectViolations(page);
  await page.goto('/shell.html?fallback');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  expect(await violations()).toEqual([]);
});

test('a second window opens and connects under the policy', async ({ browser }) => {
  // The multi-window design uses window.open, which frame-ancestors/frame-src do not govern —
  // this pins that they really do not, and that a second document gets the same working policy.
  const context = await browser.newContext();
  const a = await context.newPage();
  await a.goto('/shell.html');
  await expect(a.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });

  const b = await context.newPage();
  const response = await b.goto('/shell.html');
  expect(response?.headers()['content-security-policy']).toBeTruthy();
  await expect(b.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });

  await context.close();
});

test('every served document carries the policy, not just the shell', async ({ page }) => {
  // A CSP on the app page but not the landing page is the classic half-applied deployment.
  for (const path of ['/', '/index.html', '/shell.html']) {
    const response = await page.goto(path);
    expect(response?.headers()['content-security-policy'], `no CSP on ${path}`).toBeTruthy();
  }
});
