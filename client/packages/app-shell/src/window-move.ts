/**
 * Cross-window panel move v1 (layout-manager.md §Cross-window move v1; #58 item 1, #34 partial):
 * the adoption protocol payloads riding the connection's point-to-point `windowSend` seam, and
 * the `#swpWindow` URL directives an adopted window boots with. Pure data + parsing — the
 * source/target orchestration lives in the shell (capture → `window.open` → handshake), and the
 * transport is opaque to the connection host.
 */

import { parseLinkKept, type LinkKept } from './link-kept.js';

/** The moved panel's captured state — everything the target needs to re-open it from ITS catalog. */
export interface MoveCapture {
  /** The catalog panel id (the target resolves the definition from its own metadata). */
  panelId: string;
  /** The panel's per-view state entries, keyed `${panelId}/${viewId}` (the viewState map slice). */
  viewState: Record<string, unknown>;
  /**
   * The panels this one follows (ADR-0031) — re-established by the target, so a move does not
   * silently unlink the panel from its sources (the #58 acceptance criterion, in its post-channel
   * form). Absent from a capture written by older code, which the target reads as "no sources".
   */
  linkSources?: string[];
  /**
   * The panel's link identity (ADR-0031), so a move does not change who the panel IS.
   *
   * Without it a cross-window move would mint a new identity on arrival and every panel following
   * this one would be orphaned by a drag. Optional, and therefore backward-compatible: a capture
   * from a window running older code omits it and the target mints, which is the correct behaviour
   * for a panel whose identity genuinely is unknown.
   */
  instanceId?: string;
  /**
   * Panel-scope setting overrides (ADR-0028). Carried explicitly: this capture is three NAMED fields,
   * not the panel's framework fragment, so settings do not ride along unless listed here. Optional and
   * therefore backward-compatible — a capture from a window running older code simply omits it.
   */
  panelSettings?: Record<string, unknown>;
  /**
   * The values the panel's `keep` link rules go on showing (ADR-0050 D5), so an unlinked panel keeps
   * its instrument across a move. Checked with the document's bounds, and DROPPED rather than refused
   * when bad: failing the move would cost the panel its identity and its followers over a convenience.
   */
  linkKept?: LinkKept;
}

/**
 * The adoption handshake (all correlated by the source-generated `adoptId` nonce; every message
 * is idempotent — duplicate readies re-send the same capture, duplicate opens re-ack):
 * target→source `adoptReady` (retried until answered) → source→target `panelOpen{capture}` →
 * target→source `panelAdopted` (commits the source-side removal).
 */
export type MovePayload =
  | { swpMove: 'adoptReady'; adoptId: string }
  | { swpMove: 'panelOpen'; adoptId: string; capture: MoveCapture }
  | { swpMove: 'panelAdopted'; adoptId: string }
  /**
   * The target declining the move (ADR-0031): it already hosts that panel id, or it cannot adopt
   * right now.
   *
   * Without an explicit refusal the only way to decline is to stay silent, which trips the source's
   * move timeout — and a timeout means "the target may have adopted and lost its ack", so the source
   * must RE-MINT the panel's identity to avoid two panels sharing one link channel. A refusal is the
   * target saying "I definitely did not take it", which lets the source reopen the panel with the
   * identity it had. An older source cannot parse this and falls back to the timeout: worse, but
   * safe, and the same shape as any other forward-compatible payload here.
   */
  | { swpMove: 'panelRefused'; adoptId: string };

/** Parse a windowMessage payload as a {@link MovePayload}; null for anything else (opaque seam). */
export function parseMovePayload(payload: unknown): MovePayload | null {
  if (typeof payload !== 'object' || payload === null) {
    return null;
  }
  const record = payload as Partial<MovePayload> & { capture?: unknown };
  if (typeof record.adoptId !== 'string') {
    return null;
  }
  if (
    record.swpMove === 'adoptReady' ||
    record.swpMove === 'panelAdopted' ||
    record.swpMove === 'panelRefused'
  ) {
    return { swpMove: record.swpMove, adoptId: record.adoptId };
  }
  if (record.swpMove === 'panelOpen') {
    // Validate structurally from `unknown` — the payload crossed a window boundary and every
    // field is hostile until proven (the declared types would otherwise erase the null checks).
    const captureValue: unknown = record.capture;
    if (typeof captureValue !== 'object' || captureValue === null) {
      return null;
    }
    const capture = captureValue as Partial<MoveCapture>;
    const viewStateValue: unknown = capture.viewState;
    // As with viewState: widened to `unknown` first, because the declared type would otherwise erase
    // the null/array checks a cross-window message genuinely needs.
    const panelSettingsValue: unknown = capture.panelSettings;
    if (
      typeof capture.panelId !== 'string' ||
      typeof viewStateValue !== 'object' ||
      viewStateValue === null ||
      (capture.instanceId !== undefined && typeof capture.instanceId !== 'string') ||
      (capture.linkSources !== undefined &&
        (!Array.isArray(capture.linkSources) ||
          capture.linkSources.some((id) => typeof id !== 'string'))) ||
      (panelSettingsValue !== undefined &&
        (typeof panelSettingsValue !== 'object' ||
          panelSettingsValue === null ||
          Array.isArray(panelSettingsValue)))
    ) {
      return null;
    }
    return {
      swpMove: 'panelOpen',
      adoptId: record.adoptId,
      capture: {
        panelId: capture.panelId,
        viewState: viewStateValue as Record<string, unknown>,
        instanceId: capture.instanceId,
        linkSources: capture.linkSources,
        panelSettings: panelSettingsValue as Record<string, unknown> | undefined,
        linkKept: parseLinkKept((capture as { linkKept?: unknown }).linkKept),
      },
    };
  }
  return null;
}

/**
 * The URL-hash directives an ADOPTED window boots with: its opener-generated identity, the
 * opener's own window id, and the adoption nonce. All three must be present for adoption mode —
 * a partial set (a mangled URL) boots a normal window instead (fail-open to a working app).
 */
export interface WindowDirectives {
  windowId: string;
  opener: string;
  adoptId: string;
}

/** Build the `#` fragment for the adopted window's URL. */
export function windowDirectivesHash(directives: WindowDirectives): string {
  const params = new URLSearchParams({
    swpWindow: directives.windowId,
    swpOpener: directives.opener,
    swpAdopt: directives.adoptId,
  });
  return `#${params.toString()}`;
}

/** Parse `location.hash`; null unless ALL adoption directives are present (see above). */
export function readWindowDirectives(hash: string): WindowDirectives | null {
  const params = new URLSearchParams(hash.startsWith('#') ? hash.slice(1) : hash);
  const windowId = params.get('swpWindow');
  const opener = params.get('swpOpener');
  const adoptId = params.get('swpAdopt');
  if (windowId === null || opener === null || adoptId === null) {
    return null;
  }
  return { windowId, opener, adoptId };
}

/** How often an adopted window re-announces `adoptReady` until its `panelOpen` arrives. */
export const ADOPT_READY_INTERVAL_MS = 500;
/** The adopted window stops announcing after this long (the source has its own timeout). */
export const ADOPT_READY_GIVE_UP_MS = 15_000;
/** The source reopens the panel locally when no `panelAdopted` arrives within this. */
export const MOVE_TIMEOUT_MS = 10_000;

/**
 * The restore directive (layout-manager.md §Multi-window v2 restore; OQ5): a window opened from
 * the restore prompt boots with `#swpRestoreKey=<savedKey>` — no capture handoff, it loads the
 * SHARED workspace document and restores its own fragment after claiming the key's identity
 * lock. Null when absent (and adoption directives take precedence at the boot fork).
 */
export function readRestoreDirective(hash: string): string | null {
  const params = new URLSearchParams(hash.startsWith('#') ? hash.slice(1) : hash);
  const key = params.get('swpRestoreKey');
  return key !== null && key !== '' ? key : null;
}

/** Build the `#` fragment for a restore-prompt window.open. */
export function restoreDirectiveHash(savedKey: string): string {
  return `#${new URLSearchParams({ swpRestoreKey: savedKey }).toString()}`;
}
