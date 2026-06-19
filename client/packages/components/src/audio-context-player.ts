import type { SoundPlayer } from './sound-engine.js';

/**
 * The production {@link SoundPlayer}: one lazily-created AudioContext per window with a decoded-buffer
 * cache (notification-center.md). The context unlocks on the first user gesture (autoplay policy); a
 * play before unlock, a missing asset, or a decode failure degrades to silence (logged once) — never
 * throwing into the data path. In an environment without Web Audio (SSR/tests) it is a silent no-op.
 */
export function createAudioContextPlayer(): SoundPlayer {
  const Ctor: typeof AudioContext | undefined =
    typeof globalThis.AudioContext === 'function'
      ? globalThis.AudioContext
      : (globalThis as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
  if (!Ctor || typeof fetch !== 'function') {
    return { play: () => undefined };
  }

  let context: AudioContext | undefined;
  // assetRef → buffer; null marks a known failure so we don't refetch/log repeatedly.
  const buffers = new Map<string, AudioBuffer | null>();
  const failed = new Set<string>();

  const ctx = (): AudioContext => {
    context ??= new Ctor();
    return context;
  };

  // Unlock on the first user gesture, then stop listening.
  if (typeof globalThis.addEventListener === 'function') {
    const unlock = (): void => {
      void ctx().resume();
      globalThis.removeEventListener('pointerdown', unlock);
      globalThis.removeEventListener('keydown', unlock);
    };
    globalThis.addEventListener('pointerdown', unlock, { once: false });
    globalThis.addEventListener('keydown', unlock, { once: false });
  }

  const playBuffer = (buffer: AudioBuffer): void => {
    const source = ctx().createBufferSource();
    source.buffer = buffer;
    source.connect(ctx().destination);
    source.start();
  };

  return {
    play(assetRef) {
      const context_ = ctx();
      if (context_.state === 'suspended') {
        return; // not unlocked yet (no gesture) — drop, don't queue
      }
      const cached = buffers.get(assetRef);
      if (cached) {
        playBuffer(cached);
        return;
      }
      if (failed.has(assetRef)) {
        return;
      }
      void fetch(assetRef)
        .then((response) => response.arrayBuffer())
        .then((bytes) => context_.decodeAudioData(bytes))
        .then((buffer) => {
          buffers.set(assetRef, buffer);
          playBuffer(buffer);
        })
        .catch((error: unknown) => {
          failed.add(assetRef);
          console.warn(`[sound] asset unavailable, falling back to silent: ${assetRef}`, error);
        });
    },
  };
}
