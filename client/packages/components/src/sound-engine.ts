import { createSoundMap, type SoundMap, type SoundMapOptions } from './sound-map.js';

/**
 * Plays a resolved sound asset. The production backend owns a single AudioContext and a decoded-buffer
 * cache (notification-center.md); injected here so the engine's resolve/throttle logic is testable
 * without a DOM AudioContext, and so a missing/failed asset degrades to silence off the data path.
 */
export interface SoundPlayer {
  play(assetRef: string): void;
  /** Release backend resources (listeners, AudioContext). Called when the runtime is disposed. */
  dispose?(): void;
}

/**
 * The sound engine (notification-center.md): resolves an event class through the {@link SoundMap} and,
 * if it maps to an asset and is not muted/throttled, plays it. A per-class throttle (default 1s, T13)
 * prevents fill-storm machine-gunning; throttled/unmapped plays are dropped (a no-op), never queued.
 */
export interface SoundEngine {
  play(eventClass: string): void;
  setMuted(muted: boolean): void;
  isMuted(): boolean;
  setOverride(eventClass: string, override: string | undefined): void;
  /** The underlying map (for metadata reconfigure + settings binding). */
  map: SoundMap;
}

export interface SoundEngineOptions {
  player: SoundPlayer;
  /** An existing map, or options to build one. */
  map?: SoundMap;
  mapOptions?: SoundMapOptions;
  now?: () => number;
  /** Minimum ms between plays of the same event class. Default 1000 (T13). */
  throttleMs?: number;
}

export function createSoundEngine(options: SoundEngineOptions): SoundEngine {
  const map = options.map ?? createSoundMap(options.mapOptions);
  // performance.now() is monotonic — unlike Date.now(), a wall-clock rollback can't suppress sounds.
  const now = options.now ?? (() => performance.now());
  const throttleMs =
    options.throttleMs !== undefined &&
    Number.isFinite(options.throttleMs) &&
    options.throttleMs >= 0
      ? options.throttleMs
      : 1000;
  const lastPlayed = new Map<string, number>();

  return {
    play(eventClass) {
      const asset = map.resolve(eventClass);
      if (asset === null) {
        return; // muted, unmapped, or overridden to none
      }
      const at = now();
      const previous = lastPlayed.get(eventClass);
      // Throttle only forward-in-time gaps; a clock rollback (at < previous) plays rather than suppresses.
      if (previous !== undefined && at >= previous && at - previous < throttleMs) {
        return; // throttled (fill-storm); dropped, not queued
      }
      lastPlayed.set(eventClass, at);
      options.player.play(asset);
    },

    setMuted(muted) {
      map.setMuted(muted);
    },

    isMuted() {
      return map.isMuted();
    },

    setOverride(eventClass, override) {
      map.setOverride(eventClass, override);
    },

    map,
  };
}
