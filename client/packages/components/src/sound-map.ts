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

import { isSafeAssetRef } from '@soliscode/theme/asset-ref';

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

interface DeclaredSound {
  asset: string;
  customizable: boolean;
}

export function createSoundMap(options: SoundMapOptions = {}): SoundMap {
  const declared = new Map<string, DeclaredSound>();
  const overrides = new Map<string, SoundOverride>();
  let muted = options.muted ?? false;

  const loadDeclarations = (declarations: SoundDeclaration[]): void => {
    declared.clear();
    for (const declaration of declarations) {
      // ADR-0026 (#141): a declaration's asset is metadata-supplied and ends up in `fetch()` and
      // `new Audio()`, so it is bounded by the same rule as an icon `{asset}`. An unsafe ref is
      // dropped here rather than at the player: a dropped declaration means the event class is
      // simply unmapped (silence), which is already what this map does for anything undeclared.
      if (declaration.eventClass && declaration.asset && isSafeAssetRef(declaration.asset)) {
        // userCustomizable defaults to true; a declaration locks a sound with `userCustomizable: false`.
        declared.set(declaration.eventClass, {
          asset: declaration.asset,
          customizable: declaration.userCustomizable !== false,
        });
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
      // Overrides overlay metadata declarations: an undeclared class has no sound, and a non-customizable
      // declaration is locked to its default — in both cases the user override is inert.
      const declaration = declared.get(eventClass);
      if (!declaration) {
        return null;
      }
      const override = overrides.get(eventClass);
      if (override !== undefined && declaration.customizable) {
        return override === NONE ? null : override;
      }
      return declaration.asset;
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
