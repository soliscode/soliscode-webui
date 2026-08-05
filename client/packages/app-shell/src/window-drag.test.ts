import { describe, expect, it } from 'vitest';

import {
  DRAG_HEARTBEAT_MS,
  DRAG_OVERLAY_TTL_MS,
  DROP_FALLBACK_MS,
  DROP_GRACE_MS,
  overlayDecision,
  parseDragPayload,
  type DragPayload,
} from './window-drag.js';

describe('cross-window drag protocol (layout-manager.md §Cross-window tab DRAG; #102)', () => {
  it('parses the three verbs for the matching scope', () => {
    const start: DragPayload = {
      swpDrag: 'start',
      scope: 's-1',
      dragId: 'd-1',
      panelId: 'p-1',
      beat: false,
    };
    expect(
      parseDragPayload({ swpDrag: 'start', scope: 's-1', dragId: 'd-1', panelId: 'p-1' }, 's-1')
    ).toEqual(start);
    // The heartbeat mark: only the literal `beat: true` marks a renewal — anything else is a
    // fresh start (fail toward latest-wins, never toward an ignored real drag).
    expect(
      parseDragPayload(
        { swpDrag: 'start', scope: 's-1', dragId: 'd-1', panelId: 'p-1', beat: true },
        's-1'
      )
    ).toEqual({ ...start, beat: true });
    expect(
      parseDragPayload(
        { swpDrag: 'start', scope: 's-1', dragId: 'd-1', panelId: 'p-1', beat: 'yes' },
        's-1'
      )
    ).toEqual(start);
    expect(parseDragPayload({ swpDrag: 'end', scope: 's-1', dragId: 'd-1' }, 's-1')).toEqual({
      swpDrag: 'end',
      scope: 's-1',
      dragId: 'd-1',
    });
    expect(
      parseDragPayload({ swpDrag: 'drop', scope: 's-1', dragId: 'd-1', panelId: 'p-1' }, 's-1')
    ).toEqual({ swpDrag: 'drop', scope: 's-1', dragId: 'd-1', panelId: 'p-1' });
  });

  it('is scope-fenced: another workspace scope (or none) is not drag traffic', () => {
    expect(
      parseDragPayload({ swpDrag: 'start', scope: 'other', dragId: 'd-1', panelId: 'p-1' }, 's-1')
    ).toBeNull();
    expect(parseDragPayload({ swpDrag: 'end', dragId: 'd-1' }, 's-1')).toBeNull();
  });

  it('rejects malformed payloads (the seam is opaque — anything else is ignored, never a throw)', () => {
    expect(parseDragPayload(null, 's-1')).toBeNull();
    expect(parseDragPayload('start', 's-1')).toBeNull();
    expect(parseDragPayload({ swpDrag: 'start', scope: 's-1' }, 's-1')).toBeNull(); // no dragId
    expect(parseDragPayload({ swpDrag: 'start', scope: 's-1', dragId: 7 }, 's-1')).toBeNull();
    // start/drop carry the panel — a missing or non-string panelId is not drag traffic.
    expect(parseDragPayload({ swpDrag: 'start', scope: 's-1', dragId: 'd-1' }, 's-1')).toBeNull();
    expect(
      parseDragPayload({ swpDrag: 'drop', scope: 's-1', dragId: 'd-1', panelId: 9 }, 's-1')
    ).toBeNull();
    expect(
      parseDragPayload({ swpDrag: 'hover', scope: 's-1', dragId: 'd-1', panelId: 'p' }, 's-1')
    ).toBeNull();
    // Move traffic is a different vocabulary — never parsed as drag.
    expect(parseDragPayload({ swpMove: 'adoptReady', adoptId: 'a-1' }, 's-1')).toBeNull();
  });

  it('arbitrates the single overlay slot: renew same, replace on fresh, never on a beat', () => {
    const shown = { sourceWindowId: 'w-a', dragId: 'd-a' };
    // The drag already shown renews its lease — fresh or beat alike.
    expect(overlayDecision(shown, { ...shown, beat: false })).toBe('renew');
    expect(overlayDecision(shown, { ...shown, beat: true })).toBe('renew');
    // A fresh start replaces (latest wins): another window's drag, or a NEW drag from the
    // same source window.
    expect(overlayDecision(shown, { sourceWindowId: 'w-b', dragId: 'd-b', beat: false })).toBe(
      'install'
    );
    expect(overlayDecision(shown, { sourceWindowId: 'w-a', dragId: 'd-a2', beat: false })).toBe(
      'install'
    );
    // A beat installs only into an EMPTY slot (window opened mid-drag; superseder ended) and
    // never replaces a different drag's overlay (finding: a delayed old-drag beat must not
    // retarget the slot).
    expect(overlayDecision(null, { sourceWindowId: 'w-a', dragId: 'd-a', beat: true })).toBe(
      'install'
    );
    expect(overlayDecision(shown, { sourceWindowId: 'w-b', dragId: 'd-b', beat: true })).toBe(
      'ignore'
    );
  });

  it('orders the timing contract: fallback < grace < heartbeat, and the lease outlives 2 beats', () => {
    // The drop fallback must beat the grace (a recorded drop still executes inside it); the
    // overlay lease is the outermost safety net (a crashed source, not a routine race) and must
    // survive at least two missed heartbeats so one dropped renewal never hides a live drag.
    expect(DROP_FALLBACK_MS).toBeLessThan(DROP_GRACE_MS);
    expect(DROP_GRACE_MS).toBeLessThan(DRAG_HEARTBEAT_MS);
    expect(DRAG_HEARTBEAT_MS * 2).toBeLessThan(DRAG_OVERLAY_TTL_MS);
  });
});
