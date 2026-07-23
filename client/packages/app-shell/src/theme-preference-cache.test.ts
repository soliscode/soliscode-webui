import { afterEach, describe, expect, it, vi } from 'vitest';

import { readThemePreference, writeThemePreference } from './theme-preference-cache.js';

describe('theme-preference-cache (#89)', () => {
  afterEach(() => {
    localStorage.clear();
    vi.restoreAllMocks();
  });

  it('round-trips a written axis; an unset axis reads undefined', () => {
    expect(readThemePreference()).toEqual({ color: undefined, density: undefined });
    writeThemePreference('color', 'theme.dark');
    expect(readThemePreference()).toEqual({ color: 'theme.dark', density: undefined });
    writeThemePreference('density', 'density.compact');
    expect(readThemePreference()).toEqual({ color: 'theme.dark', density: 'density.compact' });
  });

  it('degrades to empty / no-op when localStorage is unavailable (private mode, storage disabled)', () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('storage disabled');
    });
    expect(readThemePreference()).toEqual({}); // never throws — boot must not break on a hostile storage

    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('storage disabled');
    });
    expect(() => {
      writeThemePreference('color', 'theme.dark');
    }).not.toThrow(); // best-effort — the durable server setting still persists the selection
  });
});
