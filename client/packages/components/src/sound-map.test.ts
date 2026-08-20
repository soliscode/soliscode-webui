import { describe, expect, it } from 'vitest';

import { createSoundMap } from './sound-map.js';

const DECLARATIONS = [
  { eventClass: 'notification.fill', asset: 'fill.mp3', userCustomizable: true },
  { eventClass: 'client.update', asset: 'update.mp3' },
];

describe('sound map (metadata defaults + user overrides)', () => {
  it('resolves an event class to its metadata default', () => {
    const map = createSoundMap({ declarations: DECLARATIONS });
    expect(map.resolve('notification.fill')).toBe('fill.mp3');
    expect(map.resolve('client.update')).toBe('update.mp3');
  });

  it('returns null (silent) for an unmapped event class', () => {
    const map = createSoundMap({ declarations: DECLARATIONS });
    expect(map.resolve('unknown.event')).toBeNull();
  });

  it("honors a 'none' override (silence) and an alternative-asset override", () => {
    const map = createSoundMap({
      declarations: DECLARATIONS,
      overrides: { 'notification.fill': 'none', 'client.update': 'custom.mp3' },
    });
    expect(map.resolve('notification.fill')).toBeNull(); // silenced
    expect(map.resolve('client.update')).toBe('custom.mp3'); // overridden asset
  });

  it("falls back to the default when an override is cleared (undefined/'default')", () => {
    const map = createSoundMap({
      declarations: DECLARATIONS,
      overrides: { 'notification.fill': 'x.mp3' },
    });
    expect(map.resolve('notification.fill')).toBe('x.mp3');
    map.setOverride('notification.fill', 'default');
    expect(map.resolve('notification.fill')).toBe('fill.mp3');
    map.setOverride('notification.fill', 'y.mp3');
    map.setOverride('notification.fill', undefined);
    expect(map.resolve('notification.fill')).toBe('fill.mp3');
  });

  it('locks a non-customizable declaration to its default, ignoring overrides', () => {
    const map = createSoundMap({
      declarations: [{ eventClass: 'system.alert', asset: 'alert.mp3', userCustomizable: false }],
      overrides: { 'system.alert': 'custom.mp3' },
    });
    expect(map.resolve('system.alert')).toBe('alert.mp3'); // override inert on a locked sound
  });

  it('ignores an override for an undeclared event class (overrides overlay declarations)', () => {
    const map = createSoundMap({
      declarations: DECLARATIONS,
      overrides: { 'ghost.event': 'x.mp3' },
    });
    expect(map.resolve('ghost.event')).toBeNull();
  });

  it('global mute silences everything and restores on unmute', () => {
    const map = createSoundMap({ declarations: DECLARATIONS });
    map.setMuted(true);
    expect(map.resolve('notification.fill')).toBeNull();
    expect(map.isMuted()).toBe(true);
    map.setMuted(false);
    expect(map.resolve('notification.fill')).toBe('fill.mp3');
  });

  it('reconfigure replaces the declarations (metadata update)', () => {
    const map = createSoundMap({ declarations: DECLARATIONS });
    map.configure([{ eventClass: 'notification.fill', asset: 'v2.mp3' }]);
    expect(map.resolve('notification.fill')).toBe('v2.mp3');
    expect(map.resolve('client.update')).toBeNull(); // dropped by the new declarations
  });
});

describe('sound map: an unsafe declaration asset is dropped (ADR-0026, #141)', () => {
  // A declaration's asset is METADATA-supplied and ends up in fetch() and new Audio(), so it is
  // bounded by the same rule as an icon {asset}. The vectors pin the rule; this pins that the map
  // applies it — and that a dropped declaration reads as "unmapped", not as a broken sound.
  it.each([
    ['cross-origin', 'https://evil.example/a.mp3'],
    ['protocol-relative', '//evil.example/a.mp3'],
    ['javascript scheme', 'javascript:alert(1)'],
    ['data url', 'data:audio/mp3,AAAA'],
    ['tab-smuggled protocol-relative', '/\t/evil.example/a.mp3'],
  ])('drops %s', (_why: string, asset: string) => {
    const map = createSoundMap({ declarations: [{ eventClass: 'notification.fill', asset }] });
    expect(map.resolve('notification.fill')).toBeNull();
  });

  it('drops an unsafe asset arriving through configure(), not just the constructor', () => {
    // configure() is the metadata-update path, so it is the one that runs in a live session.
    const map = createSoundMap({ declarations: DECLARATIONS });
    expect(map.resolve('notification.fill')).toBe('fill.mp3');
    map.configure([{ eventClass: 'notification.fill', asset: 'https://evil.example/a.mp3' }]);
    expect(map.resolve('notification.fill')).toBeNull();
  });

  it('a safe relative asset is unaffected', () => {
    const map = createSoundMap({
      declarations: [{ eventClass: 'notification.fill', asset: '../sounds/fill.mp3' }],
    });
    expect(map.resolve('notification.fill')).toBe('../sounds/fill.mp3');
  });

  it('an unsafe declaration cannot be revived by a user override', () => {
    // The override path only reaches DECLARED classes, so dropping the declaration closes it too.
    const map = createSoundMap({
      declarations: [{ eventClass: 'notification.fill', asset: 'https://evil.example/a.mp3' }],
      overrides: { 'notification.fill': 'sounds/ok.mp3' },
    });
    expect(map.resolve('notification.fill')).toBeNull();
  });
});
