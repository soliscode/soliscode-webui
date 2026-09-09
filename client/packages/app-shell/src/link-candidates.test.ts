/**
 * Naming the panels "Link to…" offers (ADR-0031). Every case here is about a list the user has to
 * pick from correctly on the first try — a row they cannot tell from its neighbour, or one that is
 * missing with no explanation, is worse than a slightly longer label.
 */
import { describe, expect, it } from 'vitest';

import { inertReasonFor, linkCandidates, type WindowPanels } from './link-candidates.js';

const titles: Record<string, string> = {
  'panel.prices': 'Prices',
  'panel.watchlist': 'Watchlist',
  'panel.blotter': 'Blotter',
};

/** The type every panel in the fixtures speaks, so the default sink can follow every default source. */
const SHARED = 'fdc3.instrument';

const base = {
  ownInstanceId: 'i-self',
  existingSources: [] as string[],
  titleOf: (id: string): string | undefined => titles[id],
  emitsTypes: (): ReadonlySet<string> => new Set([SHARED]),
  sinkConsumes: new Set([SHARED]) as ReadonlySet<string>,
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
      emitsTypes: (id) => (id === 'panel.blotter' ? new Set<string>() : new Set([SHARED])),
    });
    expect(candidates).toEqual([
      { value: 'i-b', label: 'Blotter', disabledReason: 'emits nothing to follow' },
    ]);
  });

  it('disables a TALKATIVE source the sink does not consume — the intersection, not the emit side', () => {
    // The case the old `emits: boolean` could not see: the source emits plenty, all of it in a
    // language this sink does not speak. Offering it enabled is the link that draws, renders, and
    // never fires — the failure ADR-0032 §4 removes.
    const candidates = linkCandidates([here({ 'panel.blotter': 'i-b' })], {
      ...base,
      emitsTypes: () => new Set(['org.soliscode.account']),
    });
    expect(candidates).toEqual([
      { value: 'i-b', label: 'Blotter', disabledReason: 'emits nothing this panel consumes' },
    ]);
  });

  it('enables a source whose types OVERLAP the sink only in part', () => {
    // One shared type is enough. Requiring containment either way would disable a watchlist that
    // emits an instrument and an account into a sink that only understands instruments.
    const candidates = linkCandidates([here({ 'panel.blotter': 'i-b' })], {
      ...base,
      emitsTypes: () => new Set(['org.soliscode.account', SHARED]),
      sinkConsumes: new Set([SHARED, 'org.soliscode.order']),
    });
    expect(candidates).toEqual([{ value: 'i-b', label: 'Blotter' }]);
  });

  it('disables every source when the SINK consumes nothing', () => {
    // A fact about the sink, not the source. Reported with the same "does not consume" wording,
    // because from the user's side the pair is what does not work.
    const candidates = linkCandidates([here({ 'panel.blotter': 'i-b' })], {
      ...base,
      sinkConsumes: new Set<string>(),
    });
    expect(candidates[0]?.disabledReason).toBe('emits nothing this panel consumes');
  });
});

describe('inertReasonFor', () => {
  // Exported and tested directly because the PICK REFUSAL calls it too, and the two surfaces must
  // agree. A test that only went through `linkCandidates` would leave the shared predicate pinned
  // by one caller.
  const set = (...types: string[]): ReadonlySet<string> => new Set(types);

  it('separates "emits nothing" from "emits nothing you consume"', () => {
    // Two different problems for the user: one says the source is silent, the other says the pair
    // does not speak the same language. Collapsing them into one message loses the fix.
    expect(inertReasonFor(set(), set('a'))).toBe('emits nothing to follow');
    expect(inertReasonFor(set('b'), set('a'))).toBe('emits nothing this panel consumes');
  });

  it('is intersection, not subset, in either direction', () => {
    expect(inertReasonFor(set('a', 'b'), set('a'))).toBeUndefined();
    expect(inertReasonFor(set('a'), set('a', 'b'))).toBeUndefined();
  });

  it('matches by exact type — a prefix is not a match', () => {
    // Types are opaque identifiers. `fdc3.instrument` and `fdc3.instrumentList` are different
    // contexts with different payloads, and a startsWith would link them.
    expect(inertReasonFor(set('fdc3.instrument'), set('fdc3.instrumentList'))).toBe(
      'emits nothing this panel consumes'
    );
  });
});
