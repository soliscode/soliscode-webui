import { describe, expect, it } from 'vitest';

import { windowPacks } from './packs.js';

describe('no pack is compiled in (ADR-0046 D1)', () => {
  it('the window registry knows no pack type before its index settles', () => {
    // vitest.setup.ts answers the index 404, but nothing has started it in this file: the registry is
    // still pending, and a compiled-in pack would already be registered.
    expect(windowPacks.indexState().state).toBe('pending');
    expect(windowPacks.viewType('finance.candlestick')).toBeUndefined();
    expect(windowPacks.settingDeclarations()).toEqual([]);
  });
});
