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
      linkSources: ['i-watchlist'],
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

describe('the panel identity across a move (ADR-0031)', () => {
  it('carries the instance id in the capture, so a move does not change who the panel is', () => {
    const capture = {
      panelId: 'panel.watchlist',
      viewState: {},
      instanceId: 'i-abc',
    };

    expect(parseMovePayload({ swpMove: 'panelOpen', adoptId: 'a-1', capture })).toMatchObject({
      capture: { instanceId: 'i-abc' },
    });
  });

  it('accepts a capture from an older window that omits the id (it mints on arrival)', () => {
    // Forward-compatibility is the point: the target treats a capture with no identity as a fresh
    // open, which is the correct reading of "this panel's identity is unknown".
    const parsed = parseMovePayload({
      swpMove: 'panelOpen',
      adoptId: 'a-1',
      capture: { panelId: 'panel.watchlist', viewState: {} },
    });

    expect(parsed).not.toBeNull();
    expect(parsed && 'capture' in parsed ? parsed.capture.instanceId : 'unset').toBeUndefined();
  });

  it('rejects the whole payload when the id is not a string', () => {
    // Same as a malformed `linkSources`: the move fails to the source's timeout, where the panel is
    // reopened. Silently dropping just the field would instead mint a second identity for a panel
    // that already had one, which is the collision the identity exists to prevent.
    expect(
      parseMovePayload({
        swpMove: 'panelOpen',
        adoptId: 'a-1',
        capture: { panelId: 'p', viewState: {}, instanceId: 42 },
      })
    ).toBeNull();
  });

  it('parses the refusal, so declining is something the target can SAY', () => {
    // Without it the only way to decline is silence, which is indistinguishable from a lost ack —
    // and a lost ack forces the source to re-mint, orphaning every panel that followed this one.
    expect(parseMovePayload({ swpMove: 'panelRefused', adoptId: 'a-1' })).toEqual({
      swpMove: 'panelRefused',
      adoptId: 'a-1',
    });
    expect(parseMovePayload({ swpMove: 'panelRefused' })).toBeNull(); // adoptId is required
  });

  it('carries kept link values, and DROPS a bad linkKept without refusing the move (ADR-0050 D5)', () => {
    // Refusing would cost the panel its identity and its followers over a convenience.
    const linkKept = { view0: [{ type: 'fdc3.instrument', values: { 'id.ticker': 'SIM7' } }] };
    const base = { panelId: 'panel.ladder', viewState: {}, instanceId: 'i-ladder' };
    expect(
      parseMovePayload({ swpMove: 'panelOpen', adoptId: 'a-1', capture: { ...base, linkKept } })
    ).toMatchObject({ capture: { ...base, linkKept } });

    const parsed = parseMovePayload({
      swpMove: 'panelOpen',
      adoptId: 'a-1',
      capture: { ...base, linkKept: { view0: 'nope' } },
    });
    expect(parsed).toMatchObject({ capture: base });
    expect(parsed?.swpMove === 'panelOpen' ? parsed.capture.linkKept : 'refused').toBeUndefined();
  });
});
