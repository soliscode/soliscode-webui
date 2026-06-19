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
  let disposed = false;
  const buffers = new Map<string, AudioBuffer>();
  const failed = new Set<string>();

  const ctx = (): AudioContext => {
    context ??= new Ctor();
    return context;
  };

  const removeUnlockListeners = (): void => {
    globalThis.removeEventListener('pointerdown', unlock);
    globalThis.removeEventListener('keydown', unlock);
  };

  // Unlock on the first user gesture; only stop listening once resume() actually succeeds, so a failed
  // attempt still retries on the next gesture (and the rejection is swallowed, never unhandled).
  function unlock(): void {
    if (disposed) {
      return;
    }
    ctx()
      .resume()
      .then(removeUnlockListeners, () => undefined);
  }

  if (typeof globalThis.addEventListener === 'function') {
    globalThis.addEventListener('pointerdown', unlock);
    globalThis.addEventListener('keydown', unlock);
  }

  const playBuffer = (buffer: AudioBuffer): void => {
    const source = ctx().createBufferSource();
    source.buffer = buffer;
    source.connect(ctx().destination);
    source.start();
  };

  return {
    play(assetRef) {
      if (disposed) {
        return;
      }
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
          if (!disposed) {
            playBuffer(buffer); // a fetch that completes after dispose is cached but not played
          }
        })
        .catch((error: unknown) => {
          failed.add(assetRef);
          console.warn(`[sound] asset unavailable, falling back to silent: ${assetRef}`, error);
        });
    },

    dispose() {
      disposed = true;
      removeUnlockListeners();
      buffers.clear();
      void context?.close().catch(() => undefined);
      context = undefined;
    },
  };
}
