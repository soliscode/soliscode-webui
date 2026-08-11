import { describe, expect, it } from 'vitest';

import {
  DIALOG_PONG_TIMEOUT_MS,
  dialogDirectiveHash,
  dialogWindowName,
  parseDialogWindowPayload,
  pickFreshOwner,
  readDialogDirective,
  windowFallback,
} from './dialog-window.js';

describe('dialog-window directives (ADR-0022 §8)', () => {
  it('round-trips the #swpDialog directive', () => {
    const hash = dialogDirectiveHash('dialog.sc-settings');
    expect(readDialogDirective(hash)).toBe('dialog.sc-settings');
    expect(readDialogDirective(hash.slice(1))).toBe('dialog.sc-settings'); // tolerates no '#'
  });

  it('returns null for an absent/empty directive and for the ADOPTION directives', () => {
    expect(readDialogDirective('')).toBeNull();
    expect(readDialogDirective('#swpDialog=')).toBeNull();
    expect(readDialogDirective('#swpWindow=w1&swpOpener=w0&swpAdopt=a1')).toBeNull();
  });

  it('scopes the stable window name by the workspace fence', () => {
    expect(dialogWindowName('dialog.sc-themes', 'app:default')).toBe(
      'sc-dialog-dialog.sc-themes:app:default'
    );
  });
});

describe('windowFallback (popup-block fallback, canonical order)', () => {
  it('picks the first non-window entry in CANONICAL order regardless of input order', () => {
    expect(windowFallback(['window', 'drawer-left', 'drawer-right'])).toBe('drawer-right');
    expect(windowFallback(['drawer-left', 'floating', 'window'])).toBe('floating');
    expect(windowFallback(['window', 'drawer-left'])).toBe('drawer-left');
  });

  it('degrades to floating for a (server-rejected) window-only set', () => {
    expect(windowFallback(['window'])).toBe('floating');
  });
});

describe('parseDialogWindowPayload', () => {
  const scope = 'app:default';

  it('parses the four payload kinds', () => {
    expect(
      parseDialogWindowPayload({ swpDialog: 'focus', scope, id: 'dialog.sc-settings' })
    ).toEqual({
      swpDialog: 'focus',
      scope,
      id: 'dialog.sc-settings',
    });
    expect(parseDialogWindowPayload({ swpDialog: 'ping', scope, id: 'd' })).toEqual({
      swpDialog: 'ping',
      scope,
      id: 'd',
    });
    expect(
      parseDialogWindowPayload({ swpDialog: 'pong', scope, owns: ['dialog.sc-settings'] })
    ).toEqual({
      swpDialog: 'pong',
      scope,
      owns: ['dialog.sc-settings'],
    });
    expect(
      parseDialogWindowPayload({ swpDialog: 'represent', scope, id: 'd', presentation: 'floating' })
    ).toEqual({ swpDialog: 'represent', scope, id: 'd', presentation: 'floating' });
  });

  it('rejects structurally-hostile payloads (cross-window boundary)', () => {
    expect(parseDialogWindowPayload(null)).toBeNull();
    expect(parseDialogWindowPayload('ping')).toBeNull();
    expect(parseDialogWindowPayload({ swpDialog: 'ping', scope })).toBeNull(); // no id
    expect(parseDialogWindowPayload({ swpDialog: 'pong', owns: [] })).toBeNull(); // no scope
    expect(parseDialogWindowPayload({ swpDialog: 'pong', scope })).toBeNull(); // no owns
    expect(parseDialogWindowPayload({ swpDialog: 'pong', scope, owns: [7] })).toBeNull(); // non-string owns
    expect(parseDialogWindowPayload({ swpDialog: 'represent', scope, id: 'd' })).toBeNull();
    expect(
      parseDialogWindowPayload({ swpDialog: 'represent', scope, id: 'd', presentation: 'popup' })
    ).toBeNull(); // not a known presentation
    expect(parseDialogWindowPayload({ swpMove: 'adoptReady', adoptId: 'x' })).toBeNull();
  });
});

describe('pickFreshOwner (represent-handoff targeting)', () => {
  it('picks the most recently seen owner', () => {
    const owners = new Map([
      ['w-A', 1_000],
      ['w-B', 5_000],
    ]);
    expect(pickFreshOwner(owners, 6_000)).toBe('w-B');
  });

  it('ignores STALE owners (their window stopped ponging — a targeted send would silently drop)', () => {
    const owners = new Map([['w-A', 0]]);
    expect(pickFreshOwner(owners, DIALOG_PONG_TIMEOUT_MS + 1)).toBeNull();
    // A stale A must not shadow a fresh B.
    owners.set('w-B', DIALOG_PONG_TIMEOUT_MS);
    expect(pickFreshOwner(owners, DIALOG_PONG_TIMEOUT_MS + 1)).toBe('w-B');
  });

  it('returns null with no owners at all', () => {
    expect(pickFreshOwner(new Map(), 1_000)).toBeNull();
  });
});
