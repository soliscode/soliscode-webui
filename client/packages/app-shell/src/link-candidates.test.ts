/**
 * Naming the panels "Link to…" offers (ADR-0031). Every case here is about a list the user has to
 * pick from correctly on the first try — a row they cannot tell from its neighbour, or one that is
 * missing with no explanation, is worse than a slightly longer label.
 */
import { describe, expect, it } from 'vitest';

import { linkCandidates, type WindowPanels } from './link-candidates.js';

const titles: Record<string, string> = {
  'panel.prices': 'Prices',
  'panel.watchlist': 'Watchlist',
  'panel.blotter': 'Blotter',
};

const base = {
  ownInstanceId: 'i-self',
  existingSources: [] as string[],
  titleOf: (id: string): string | undefined => titles[id],
  emits: (): boolean => true,
  windowLabel: (key: string): string => (key === 'w-main' ? 'Main window' : `Window ${key}`),
};

const here = (instances: Record<string, string | undefined>): WindowPanels => ({
  savedKey: 'w-main',
  local: true,
  instances,
});
const there = (savedKey: string, instances: Record<string, string | undefined>): WindowPanels => ({
  savedKey,
  local: false,
  instances,
});

describe('linkCandidates', () => {
  it('offers the other panels, titled, sorted', () => {
    const candidates = linkCandidates(
      [here({ 'panel.watchlist': 'i-w', 'panel.blotter': 'i-b', 'panel.prices': 'i-self' })],
      base
    );
    expect(candidates.map((c) => [c.value, c.label])).toEqual([
      ['i-b', 'Blotter'],
      ['i-w', 'Watchlist'],
    ]);
  });

  it('never offers the panel itself', () => {
    // A panel following itself receives nothing (origin exclusion), so it would be a link the user
    // drew, that renders, and never does anything.
    const candidates = linkCandidates([here({ 'panel.prices': 'i-self' })], base);
    expect(candidates).toEqual([]);
  });

  it('never offers a source it already follows', () => {
    const candidates = linkCandidates([here({ 'panel.watchlist': 'i-w' })], {
      ...base,
      existingSources: ['i-w'],
    });
    expect(candidates).toEqual([]);
  });

  it('skips a panel that has no identity yet', () => {
    // Mid-open, before the mint. There is nothing an edge could name.
    const candidates = linkCandidates([here({ 'panel.watchlist': undefined })], base);
    expect(candidates).toEqual([]);
  });

  it('skips a panel whose title the app no longer declares — an id is not a name', () => {
    const candidates = linkCandidates([here({ 'panel.gone': 'i-gone' })], base);
    expect(candidates).toEqual([]);
  });

  describe('disambiguation', () => {
    it('adds the window only where a title actually repeats', () => {
      // A suffix on every row would be noise in the common case — one window, distinct titles — and
      // the collision is exactly what makes a panel title, unlike a window's panel SET, a
      // non-discriminating name.
      const candidates = linkCandidates(
        [
          here({ 'panel.watchlist': 'i-w1', 'panel.blotter': 'i-b' }),
          there('w-2', { 'panel.watchlist': 'i-w2' }),
        ],
        base
      );
      expect(candidates.map((c) => c.label)).toEqual([
        'Blotter',
        'Watchlist',
        'Watchlist — Window w-2',
      ]);
    });

    it('never suffixes a LOCAL candidate: the user is already there', () => {
      const candidates = linkCandidates(
        [here({ 'panel.watchlist': 'i-w1' }), there('w-2', { 'panel.watchlist': 'i-w2' })],
        base
      );
      const local = candidates.find((c) => c.value === 'i-w1');
      expect(local?.label).toBe('Watchlist');
    });
  });

  it('suffixes BOTH remote candidates when the collision is between two other windows', () => {
    const candidates = linkCandidates(
      [there('w-2', { 'panel.watchlist': 'i-w2' }), there('w-3', { 'panel.watchlist': 'i-w3' })],
      base
    );
    expect(candidates.map((c) => c.label).sort()).toEqual([
      'Watchlist — Window w-2',
      'Watchlist — Window w-3',
    ]);
  });

  it('leaves two LOCAL panels sharing a title undisambiguated — a known limit', () => {
    // Two distinct panel ids with the same title in one window render identically. The window
    // suffix cannot separate them (it is the same window), and the panel has no other name; a
    // positional hint would be worse than useless in a list the user reads by name. Recorded as a
    // limit rather than left to be discovered: the alternative is inventing a name.
    const candidates = linkCandidates(
      [here({ 'panel.watchlist': 'i-a', 'panel.watchlist-2': 'i-b' })],
      { ...base, titleOf: () => 'Watchlist' }
    );
    expect(candidates.map((c) => c.label)).toEqual(['Watchlist', 'Watchlist']);
    expect(candidates.map((c) => c.value)).toEqual(['i-a', 'i-b']); // still distinct picks
  });

  it('lists a candidate that emits nothing, DISABLED with the reason', () => {
    // Dropping it would make a panel the user can see unaccountably absent from the list; listing it
    // silently would offer a link that can never do anything.
    const candidates = linkCandidates([here({ 'panel.blotter': 'i-b' })], {
      ...base,
      emits: (id) => id !== 'panel.blotter',
    });
    expect(candidates).toEqual([
      { value: 'i-b', label: 'Blotter', disabledReason: 'emits nothing to follow' },
    ]);
  });
});
