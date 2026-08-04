import { describe, expect, it } from 'vitest';

import { parseMovePayload, readWindowDirectives, windowDirectivesHash } from './window-move.js';

describe('cross-window move protocol (layout-manager.md v1; #58 item 1)', () => {
  it('round-trips the adoption URL directives through the hash', () => {
    const directives = { windowId: 'w-target', opener: 'w-source', adoptId: 'a-1' };
    expect(readWindowDirectives(windowDirectivesHash(directives))).toEqual(directives);
  });

  it('boots a NORMAL window on a partial/mangled directive set (fail-open)', () => {
    expect(readWindowDirectives('')).toBeNull();
    expect(readWindowDirectives('#swpWindow=w-1')).toBeNull(); // opener + adoptId missing
    expect(readWindowDirectives('#swpWindow=w-1&swpOpener=w-2')).toBeNull(); // adoptId missing
    expect(readWindowDirectives('#unrelated=1')).toBeNull();
  });

  it('parses only well-formed move payloads (the seam is opaque — anything else is ignored)', () => {
    expect(parseMovePayload({ swpMove: 'adoptReady', adoptId: 'a-1' })).toEqual({
      swpMove: 'adoptReady',
      adoptId: 'a-1',
    });
    expect(parseMovePayload({ swpMove: 'panelAdopted', adoptId: 'a-1' })).toEqual({
      swpMove: 'panelAdopted',
      adoptId: 'a-1',
    });
    const capture = {
      panelId: 'panel.watchlist',
      viewState: { 'panel.watchlist/v1': { sort: 'x' } },
      linkChannel: 'red',
    };
    expect(parseMovePayload({ swpMove: 'panelOpen', adoptId: 'a-1', capture })).toEqual({
      swpMove: 'panelOpen',
      adoptId: 'a-1',
      capture,
    });

    // Malformed: not move traffic, missing nonce, bad capture shapes — all null, never a throw.
    expect(parseMovePayload(null)).toBeNull();
    expect(parseMovePayload('adoptReady')).toBeNull();
    expect(parseMovePayload({ swpMove: 'adoptReady' })).toBeNull();
    expect(parseMovePayload({ swpMove: 'panelOpen', adoptId: 'a-1' })).toBeNull();
    expect(
      parseMovePayload({ swpMove: 'panelOpen', adoptId: 'a-1', capture: { panelId: 7 } })
    ).toBeNull();
    expect(
      parseMovePayload({
        swpMove: 'panelOpen',
        adoptId: 'a-1',
        capture: { panelId: 'p', viewState: null },
      })
    ).toBeNull();
    expect(parseMovePayload({ swpMove: 'other', adoptId: 'a-1' })).toBeNull();
  });
});
