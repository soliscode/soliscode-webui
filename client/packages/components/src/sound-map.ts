/**
 * Sound mapping (notification-center.md sound engine; features/notifications-and-sounds.md). A pure
 * resolver from an {@code event_class} to the asset that should play, combining metadata `sounds`
 * declarations (the defaults) with per-user override settings and a global mute — React- and
 * audio-free so the mapping/settings logic is fully unit-testable. The {@link SoundEngine} feeds its
 * decisions to the actual audio backend.
 *
 * Override precedence for an event class: a user override of a concrete asset wins; `'none'` silences
 * it; `'default'`/absent falls back to the metadata declaration (or silent if none).
 */

/** A metadata `sounds[]` entry: the default asset for an event class, and whether users may override it. */
export interface SoundDeclaration {
  eventClass: string;
  asset: string;
  userCustomizable?: boolean;
}

/** A user override: a concrete asset ref, `'none'` (silence), or `'default'` (use the declaration). */
export type SoundOverride = string;

export interface SoundMap {
  /** The asset to play for an event class, or null when silent (muted / unmapped / overridden to none). */
  resolve(eventClass: string): string | null;
  setMuted(muted: boolean): void;
  isMuted(): boolean;
  /** Set (or clear, with `'default'`/undefined) a user override for an event class. */
  setOverride(eventClass: string, override: SoundOverride | undefined): void;
  /** Replace the metadata declarations (e.g. on a metadata update). */
  configure(declarations: SoundDeclaration[]): void;
}

export interface SoundMapOptions {
  declarations?: SoundDeclaration[];
  overrides?: Record<string, SoundOverride>;
  muted?: boolean;
}

const NONE = 'none';
const DEFAULT = 'default';

export function createSoundMap(options: SoundMapOptions = {}): SoundMap {
  const defaults = new Map<string, string>();
  const overrides = new Map<string, SoundOverride>();
  let muted = options.muted ?? false;

  const loadDeclarations = (declarations: SoundDeclaration[]): void => {
    defaults.clear();
    for (const declaration of declarations) {
      if (declaration.eventClass && declaration.asset) {
        defaults.set(declaration.eventClass, declaration.asset);
      }
    }
  };

  loadDeclarations(options.declarations ?? []);
  for (const [eventClass, override] of Object.entries(options.overrides ?? {})) {
    if (override !== DEFAULT) {
      overrides.set(eventClass, override);
    }
  }

  return {
    resolve(eventClass) {
      if (muted) {
        return null;
      }
      const override = overrides.get(eventClass);
      if (override !== undefined) {
        return override === NONE ? null : override;
      }
      return defaults.get(eventClass) ?? null;
    },

    setMuted(value) {
      muted = value;
    },

    isMuted() {
      return muted;
    },

    setOverride(eventClass, override) {
      if (override === undefined || override === DEFAULT) {
        overrides.delete(eventClass);
      } else {
        overrides.set(eventClass, override);
      }
    },

    configure(declarations) {
      loadDeclarations(declarations);
    },
  };
}
