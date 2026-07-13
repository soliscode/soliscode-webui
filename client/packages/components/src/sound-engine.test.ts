import { describe, expect, it } from 'vitest';

import { createSoundEngine } from './sound-engine.js';

const DECLARATIONS = [
  { eventClass: 'notification.fill', asset: 'fill.mp3' },
  { eventClass: 'client.update', asset: 'update.mp3' },
];

function fakePlayer(): { play: (ref: string) => void; played: string[] } {
  const played: string[] = [];
  return { play: (ref) => played.push(ref), played };
}

describe('sound engine (throttle + resolve)', () => {
  it('plays the resolved asset for a mapped event class', () => {
    const player = fakePlayer();
    const engine = createSoundEngine({
      player,
      mapOptions: { declarations: DECLARATIONS },
      now: () => 0,
    });
    engine.play('notification.fill');
    expect(player.played).toEqual(['fill.mp3']);
  });

  it('throttles repeated plays of the same class within the window, then allows after it', () => {
    const player = fakePlayer();
    let t = 0;
    const engine = createSoundEngine({
      player,
      mapOptions: { declarations: DECLARATIONS },
      now: () => t,
      throttleMs: 1000,
    });
    engine.play('notification.fill'); // t=0 → plays
    t = 500;
    engine.play('notification.fill'); // within 1s → dropped
    t = 1000;
    engine.play('notification.fill'); // 1s elapsed → plays
    expect(player.played).toEqual(['fill.mp3', 'fill.mp3']);
  });

  it('throttles per class — different classes do not throttle each other', () => {
    const player = fakePlayer();
    const engine = createSoundEngine({
      player,
      mapOptions: { declarations: DECLARATIONS },
      now: () => 0,
    });
    engine.play('notification.fill');
    engine.play('client.update');
    expect(player.played).toEqual(['fill.mp3', 'update.mp3']);
  });

  it('does not play when muted or unmapped (no-op)', () => {
    const player = fakePlayer();
    const engine = createSoundEngine({
      player,
      mapOptions: { declarations: DECLARATIONS },
      now: () => 0,
    });
    engine.play('unknown.event'); // unmapped
    engine.setMuted(true);
    engine.play('notification.fill'); // muted
    expect(player.played).toEqual([]);
  });

  it('applies a per-class override through the engine', () => {
    const player = fakePlayer();
    const engine = createSoundEngine({
      player,
      mapOptions: { declarations: DECLARATIONS },
      now: () => 0,
    });
    engine.setOverride('notification.fill', 'none');
    engine.play('notification.fill'); // silenced
    expect(player.played).toEqual([]);
  });
});
