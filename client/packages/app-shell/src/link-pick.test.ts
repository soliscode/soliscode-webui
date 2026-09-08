import { describe, expect, it } from 'vitest';

import {
  PICK_HEARTBEAT_MS,
  PICK_ON_SCREEN_VALUE,
  PICK_OVERLAY_TTL_MS,
  parsePickPayload,
  pickOverlayDecision,
  pickTargetAt,
} from './link-pick.js';

const SCOPE = 'app:demo';

describe('parsePickPayload', () => {
  it('accepts the three message shapes for THIS scope', () => {
    expect(
      parsePickPayload(
        { swpPick: 'start', scope: SCOPE, pickId: 'p1', panelId: 'panel.prices', beat: false },
        SCOPE
      )
    ).toEqual({
      swpPick: 'start',
      scope: SCOPE,
      pickId: 'p1',
      panelId: 'panel.prices',
      beat: false,
    });
    expect(parsePickPayload({ swpPick: 'end', scope: SCOPE, pickId: 'p1' }, SCOPE)).toEqual({
      swpPick: 'end',
      scope: SCOPE,
      pickId: 'p1',
    });
    expect(
      parsePickPayload({ swpPick: 'picked', scope: SCOPE, pickId: 'p1', instanceId: 'i-9' }, SCOPE)
    ).toEqual({ swpPick: 'picked', scope: SCOPE, pickId: 'p1', instanceId: 'i-9' });
    expect(
      parsePickPayload({ swpPick: 'ack', scope: SCOPE, pickId: 'p1', outcome: 'linked' }, SCOPE)
    ).toEqual({ swpPick: 'ack', scope: SCOPE, pickId: 'p1', outcome: 'linked' });
    expect(
      parsePickPayload(
        { swpPick: 'ack', scope: SCOPE, pickId: 'p1', outcome: 'refused', reason: 'no' },
        SCOPE
      )
    ).toEqual({ swpPick: 'ack', scope: SCOPE, pickId: 'p1', outcome: 'refused', reason: 'no' });
  });

  it('refuses an ack with an unknown outcome rather than defaulting it', () => {
    // The clicking window shows the user what happened. Defaulting either way would tell them the
    // opposite of the truth half the time, which is worse than the silence the ack exists to fix.
    expect(
      parsePickPayload({ swpPick: 'ack', scope: SCOPE, pickId: 'p1', outcome: 'ok' }, SCOPE)
    ).toBeNull();
    expect(parsePickPayload({ swpPick: 'ack', scope: SCOPE, pickId: 'p1' }, SCOPE)).toBeNull();
  });

  it('drops an empty ack reason rather than surfacing a blank explanation', () => {
    expect(
      parsePickPayload(
        { swpPick: 'ack', scope: SCOPE, pickId: 'p1', outcome: 'refused', reason: '' },
        SCOPE
      )
    ).toEqual({ swpPick: 'ack', scope: SCOPE, pickId: 'p1', outcome: 'refused' });
  });

  it('refuses another scope, so two apps sharing a worker never see each other picks', () => {
    const start = { swpPick: 'start', scope: 'app:other', pickId: 'p1', panelId: 'panel.x' };
    expect(parsePickPayload(start, SCOPE)).toBeNull();
  });

  it('refuses a message with no pickId — the nonce is what makes a late reply refusable', () => {
    // Without this the shell would have to invent a correlation, and a `picked` arriving after a
    // cancelled pick would create an edge the user never asked for.
    expect(parsePickPayload({ swpPick: 'start', scope: SCOPE, panelId: 'p' }, SCOPE)).toBeNull();
    expect(
      parsePickPayload({ swpPick: 'start', scope: SCOPE, pickId: '', panelId: 'p' }, SCOPE)
    ).toBeNull();
    expect(
      parsePickPayload({ swpPick: 'picked', scope: SCOPE, pickId: '', instanceId: 'i-9' }, SCOPE)
    ).toBeNull();
  });

  it('refuses a `picked` with no instance id, rather than treating it as a cancel', () => {
    // A `picked` IS the answer — it carries the id only the chosen panel's window can resolve. A
    // malformed one must not fall through to some other branch: dropping the pick is recoverable,
    // an edge naming the wrong panel is not.
    expect(parsePickPayload({ swpPick: 'picked', scope: SCOPE, pickId: 'p1' }, SCOPE)).toBeNull();
    expect(
      parsePickPayload({ swpPick: 'picked', scope: SCOPE, pickId: 'p1', instanceId: '' }, SCOPE)
    ).toBeNull();
  });

  it('refuses a `start` with no panelId, and every non-pick payload', () => {
    expect(parsePickPayload({ swpPick: 'start', scope: SCOPE, pickId: 'p1' }, SCOPE)).toBeNull();
    expect(parsePickPayload({ swpPick: 'nope', scope: SCOPE, pickId: 'p1' }, SCOPE)).toBeNull();
    // The other cross-window vocabularies share the transport; each must decline the others'.
    expect(parsePickPayload({ swpDrag: 'start', scope: SCOPE, pickId: 'p1' }, SCOPE)).toBeNull();
    expect(
      parsePickPayload({ swpMove: 'panelOpen', scope: SCOPE, pickId: 'p1' }, SCOPE)
    ).toBeNull();
    expect(parsePickPayload(null, SCOPE)).toBeNull();
    expect(parsePickPayload('start', SCOPE)).toBeNull();
    expect(parsePickPayload(42, SCOPE)).toBeNull();
  });

  it('defaults `beat` to false, so a malformed beat flag cannot make a fresh start unable to install', () => {
    const parsed = parsePickPayload(
      { swpPick: 'start', scope: SCOPE, pickId: 'p1', panelId: 'panel.x', beat: 'yes' },
      SCOPE
    );
    expect(parsed).toEqual({
      swpPick: 'start',
      scope: SCOPE,
      pickId: 'p1',
      panelId: 'panel.x',
      beat: false,
    });
  });
});

describe('pickOverlayDecision', () => {
  const w1 = { sourceWindowId: 'w1', pickId: 'p1' };

  it('installs into an empty slot', () => {
    expect(pickOverlayDecision(null, { ...w1, beat: false })).toBe('install');
  });

  it('renews the lease for the pick already shown, rather than reinstalling it', () => {
    expect(pickOverlayDecision(w1, { ...w1, beat: false })).toBe('renew');
    expect(pickOverlayDecision(w1, { ...w1, beat: true })).toBe('renew');
  });

  it('lets a FRESH start replace whatever is shown — latest wins', () => {
    // The same rule the drag uses. It is also how an abandoned pick is superseded: the window that
    // owned the old overlay may be gone, so waiting for its `end` would wedge the mode.
    expect(pickOverlayDecision(w1, { sourceWindowId: 'w2', pickId: 'p2', beat: false })).toBe(
      'install'
    );
    // Same window, new pick — the requester started over.
    expect(pickOverlayDecision(w1, { sourceWindowId: 'w1', pickId: 'p2', beat: false })).toBe(
      'install'
    );
  });

  it('lets a HEARTBEAT fill an empty slot, so a window opened mid-pick joins the mode', () => {
    expect(pickOverlayDecision(null, { sourceWindowId: 'w2', pickId: 'p2', beat: true })).toBe(
      'install'
    );
  });

  it('never lets a delayed heartbeat from an OLDER pick retarget a newer one', () => {
    // The load-bearing case, and the reason `beat` is on the wire at all: broadcast ordering is not
    // guaranteed, so w1's beat can land after w2's start. Without this the user would be told to
    // pick a panel for a request that is no longer live, and the newer requester would wait out its
    // full lease for a reply that goes to the wrong window.
    const showing = { sourceWindowId: 'w2', pickId: 'p2' };
    expect(pickOverlayDecision(showing, { sourceWindowId: 'w1', pickId: 'p1', beat: true })).toBe(
      'ignore'
    );
  });
});

describe('pickTargetAt', () => {
  const at = (
    panelId: string,
    left: number,
    top: number,
    right: number,
    bottom: number
  ): { panelId: string; rect: { left: number; top: number; right: number; bottom: number } } => ({
    panelId,
    rect: { left, top, right, bottom },
  });

  it('resolves the panel whose rectangle contains the point', () => {
    expect(pickTargetAt(50, 50, [at('panel.prices', 0, 0, 100, 100)])).toBe('panel.prices');
  });

  it('takes the SMALLEST containing rectangle — a tab over its group, a nested panel over its parent', () => {
    // "Smallest" is "most specific": a tab sits within its group's bounds, and a nested dock's panel
    // within its parent's. Taking the first match instead would resolve a click on a tab to the
    // whole group underneath it.
    const group = at('panel.outer', 0, 0, 400, 400);
    const tab = at('panel.blotter', 10, 0, 90, 24);
    expect(pickTargetAt(50, 12, [group, tab])).toBe('panel.blotter');
    expect(pickTargetAt(50, 12, [tab, group])).toBe('panel.blotter'); // order must not matter
  });

  it('ignores a ZERO-AREA rect, which would otherwise win every comparison it entered', () => {
    // `getBoundingClientRect` reports 0×0 for a `display:none` element. Note this does NOT cover a
    // keep-mounted background panel: dockview hides those with `visibility: hidden`, which preserves
    // the layout box, so their rects are full-size and equal to the visible panel's. Only the
    // caller's visibility filter separates those — see `pickCandidates` in the shell.
    const hidden = at('panel.hidden', 0, 0, 0, 0);
    const visible = at('panel.prices', 0, 0, 100, 100);
    expect(pickTargetAt(0, 0, [hidden, visible])).toBe('panel.prices');
    expect(pickTargetAt(50, 50, [hidden, visible])).toBe('panel.prices');
  });

  it('returns null for a point in no panel — empty dock space is not a cancel', () => {
    // Load-bearing: null must mean "keep picking". If it meant "cancel", a mis-aimed click into the
    // tab strip's void would silently end the mode and the user would press the control again.
    expect(pickTargetAt(500, 500, [at('panel.prices', 0, 0, 100, 100)])).toBeNull();
    expect(pickTargetAt(0, 0, [])).toBeNull();
  });

  it('resolves an EXACT tie to the last candidate — defined, but not meaningful', () => {
    // Pinned so the behaviour is defined rather than incidental. It carries no stacking meaning:
    // the caller passes DOM order, which is panel OPEN order. Two candidates the user would tell
    // apart must not reach here with identical rects — that is the caller's filtering job.
    const a = at('panel.a', 0, 0, 100, 100);
    const b = at('panel.b', 0, 0, 100, 100);
    expect(pickTargetAt(50, 50, [a, b])).toBe('panel.b');
    expect(pickTargetAt(50, 50, [b, a])).toBe('panel.a');
  });

  it('treats the rectangle as inclusive of its edges', () => {
    const panel = at('panel.prices', 10, 10, 100, 100);
    expect(pickTargetAt(10, 10, [panel])).toBe('panel.prices');
    expect(pickTargetAt(100, 100, [panel])).toBe('panel.prices');
    expect(pickTargetAt(9, 10, [panel])).toBeNull();
  });
});

describe('pick constants', () => {
  it('leases the overlay for three missed heartbeats', () => {
    // Expiry must mean "the requester is gone or stuck", never "the user took their time choosing" —
    // a TTL at or below the beat interval would drop the overlay under a user who is still deciding.
    expect(PICK_OVERLAY_TTL_MS).toBe(PICK_HEARTBEAT_MS * 3);
    expect(PICK_OVERLAY_TTL_MS).toBeGreaterThan(PICK_HEARTBEAT_MS);
  });

  it('uses a sentinel no instance id can collide with', () => {
    // The pick is dispatched BY VALUE off the same list as the real candidates, so a source whose
    // id equalled the sentinel would start a pick instead of being followed. Instance ids are
    // minted by `mintInstanceId`, which never emits a leading NUL.
    expect(PICK_ON_SCREEN_VALUE.startsWith('\0')).toBe(true);
  });
});
