// @vitest-environment node
// (the shim is evaluated as Node evaluates a file:// module; jsdom's environment cannot import one)
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';

import { afterEach, describe, expect, it, vi } from 'vitest';

import { SHARED_MODULES, SHARED_MODULES_GLOBAL, sharedShim } from '../vite.mjs';

const g = globalThis as Record<string, unknown>;

/** Evaluate a shim as the browser would: an ES module, reading the registry on evaluation. */
async function evaluate(code: string): Promise<Record<string, unknown>> {
  const dir = mkdtempSync(join(tmpdir(), 'sc-shim-'));
  const file = join(dir, `shim-${String(Math.random()).slice(2)}.mjs`);
  writeFileSync(file, code);
  // eslint-disable-next-line no-unsanitized/method -- a test importing the shim it just wrote
  return (await import(/* @vite-ignore */ pathToFileURL(file).href)) as Record<string, unknown>;
}

afterEach(() => {
  g[SHARED_MODULES_GLOBAL] = undefined;
  vi.restoreAllMocks();
});

describe('@soliscode/panel-sdk/vite: the shared-module shim (#275)', () => {
  it('re-exports the SHELL’s module, by name and as default', async () => {
    const useState = (): void => undefined;
    g[SHARED_MODULES_GLOBAL] = { react: { useState, default: { useState } } };
    const shim = await evaluate(sharedShim('react', ['useState']));
    expect(shim['useState']).toBe(useState);
    expect(shim['default']).toEqual({ useState });
  });

  it('says once which names the shell’s copy lacks, instead of a silent undefined', async () => {
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    g[SHARED_MODULES_GLOBAL] = { antd: { Button: 'b' } };
    const shim = await evaluate(sharedShim('antd', ['Button', 'NewWidget']));
    expect(shim['NewWidget']).toBeUndefined();
    expect(warn).toHaveBeenCalledOnce();
    expect(String(warn.mock.calls[0]?.[1])).toBe('NewWidget');
  });

  it('a shell that shares nothing fails the pack at evaluation, naming the module', async () => {
    await expect(evaluate(sharedShim('echarts/core', ['init']))).rejects.toThrow(
      "the shell has not shared 'echarts/core'"
    );
  });

  it('the shared set is contract 1’s, and react-dom/client is not in it (a pack never createRoots)', () => {
    expect(SHARED_MODULES).toEqual([
      'react',
      'react/jsx-runtime',
      'react-dom',
      'antd',
      'echarts/core',
      'echarts/charts',
      'echarts/components',
      'echarts/renderers',
      '@soliscode/panel-sdk',
    ]);
  });
});
