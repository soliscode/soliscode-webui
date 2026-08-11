import { describe, expect, it } from 'vitest';
import type { Scope, SettingsAccessor } from '@soliscode/settings';

import { MAX_PINS, readPins, togglePin, TOPBAR_PINS_ID } from './pin-policy.js';

function fakeAccessor(initial?: string): {
  accessor: SettingsAccessor;
  writes: { value: string; scope: Scope }[];
} {
  let stored = initial;
  const writes: { value: string; scope: Scope }[] = [];
  const accessor = {
    get: (id: string) => (id === TOPBAR_PINS_ID ? stored : undefined),
    set: (id: string, value: unknown, scope: Scope) => {
      stored = value as string;
      writes.push({ value: value as string, scope });
      return Promise.resolve();
    },
  } as unknown as SettingsAccessor;
  return { accessor, writes };
}

const DEFAULT = ['theme.color', 'theme.density', 'chrome.themes'];

describe('readPins (ADR-0023 stored-value contract)', () => {
  it('returns the parsed stored list when structurally valid', () => {
    const { accessor } = fakeAccessor('["a","b"]');
    expect(readPins(accessor, DEFAULT)).toEqual(['a', 'b']);
  });

  it('falls back to the emitted default on malformed JSON / non-array / non-string entries', () => {
    for (const bad of ['not json', '"a"', '{"a":1}', '["a",7]']) {
      const { accessor } = fakeAccessor(bad);
      expect(readPins(accessor, DEFAULT), bad).toEqual(DEFAULT);
    }
    expect(readPins(fakeAccessor(undefined).accessor, DEFAULT)).toEqual(DEFAULT);
  });

  it('normalizes on read: first-wins dedupe + the entry cap', () => {
    const { accessor } = fakeAccessor(JSON.stringify(['a', 'b', 'a']));
    expect(readPins(accessor, DEFAULT)).toEqual(['a', 'b']);
    const big = Array.from({ length: MAX_PINS + 5 }, (_, i) => `id${String(i)}`);
    const capped = fakeAccessor(JSON.stringify(big));
    expect(readPins(capped.accessor, DEFAULT)).toHaveLength(MAX_PINS);
  });
});

describe('togglePin (copy-on-write + scope-aware prune)', () => {
  const ctx = (accessor: SettingsAccessor, resolves: (id: string) => boolean) => ({
    accessor,
    defaultList: DEFAULT,
    resolvesHere: resolves,
    frameworkIds: ['theme.color', 'theme.density', 'chrome.themes'],
  });

  it('a first toggle copies the EFFECTIVE list (default) plus the change', async () => {
    const { accessor, writes } = fakeAccessor(undefined);
    await togglePin(
      'my.rate',
      'app',
      ctx(accessor, () => true)
    );
    expect(writes).toHaveLength(1);
    expect(writes[0]?.scope).toBe('app');
    expect(JSON.parse(writes[0]?.value ?? '')).toEqual([...DEFAULT, 'my.rate']);
  });

  it('unpins by removal', async () => {
    const { accessor, writes } = fakeAccessor(JSON.stringify(['theme.color', 'my.rate']));
    await togglePin(
      'my.rate',
      'global',
      ctx(accessor, () => true)
    );
    expect(JSON.parse(writes[0]?.value ?? '')).toEqual(['theme.color']);
  });

  it('an APP-scope write prunes anything that does not resolve in this app', async () => {
    const { accessor, writes } = fakeAccessor(JSON.stringify(['other.app.pin', 'theme.color']));
    await togglePin(
      'my.rate',
      'app',
      ctx(accessor, (id) => id !== 'other.app.pin')
    );
    expect(JSON.parse(writes[0]?.value ?? '')).toEqual(['theme.color', 'my.rate']);
  });

  it('a GLOBAL-scope write PRESERVES app-declared ids unknown here (valid in another app)', async () => {
    const { accessor, writes } = fakeAccessor(JSON.stringify(['other.app.pin', 'theme.color']));
    await togglePin(
      'my.rate',
      'global',
      ctx(accessor, (id) => id !== 'other.app.pin')
    );
    expect(JSON.parse(writes[0]?.value ?? '')).toEqual(['other.app.pin', 'theme.color', 'my.rate']);
  });

  it('a GLOBAL-scope write DOES prune a stale framework id', async () => {
    const { accessor, writes } = fakeAccessor(JSON.stringify(['chrome.themes', 'theme.color']));
    // Simulate chrome.themes no longer resolving (a future framework change).
    await togglePin(
      'my.rate',
      'global',
      ctx(accessor, (id) => id !== 'chrome.themes')
    );
    expect(JSON.parse(writes[0]?.value ?? '')).toEqual(['theme.color', 'my.rate']);
  });
});
