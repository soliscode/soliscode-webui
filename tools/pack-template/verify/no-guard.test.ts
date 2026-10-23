// verify.sh only: run under no-guard.config.mjs. The kit must refuse to report a check it cannot make.
import { checkPack } from '@soliscode/panel-sdk/testing';
import { expect, it } from 'vitest';

import declaration from '../pack.json';

it('without panelPackTest() the kit fails, naming it', async () => {
  const report = await checkPack(await import('../src/index.js'), declaration);
  expect(report.ok).toBe(false);
  expect(report.failures[0]).toContain('not running under panelPackTest()');
});
