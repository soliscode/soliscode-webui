/**
 * Cross-window panel move v1 (layout-manager.md §Cross-window move v1; #58 item 1, #34 partial):
 * the adoption protocol payloads riding the connection's point-to-point `windowSend` seam, and
 * the `#swpWindow` URL directives an adopted window boots with. Pure data + parsing — the
 * source/target orchestration lives in the shell (capture → `window.open` → handshake), and the
 * transport is opaque to the connection host.
 */

/** The moved panel's captured state — everything the target needs to re-open it from ITS catalog. */
export interface MoveCapture {
  /** The catalog panel id (the target resolves the definition from its own metadata). */
  panelId: string;
  /** The panel's per-view state entries, keyed `${panelId}/${viewId}` (the viewState map slice). */
  viewState: Record<string, unknown>;
  /** Framework-owned link membership (ADR-0016) — the channel the target re-joins (the #58 AC). */
  linkChannel?: string;
  /**
   * Panel-scope setting overrides (ADR-0028). Carried explicitly: this capture is three NAMED fields,
   * not the panel's framework fragment, so settings do not ride along unless listed here. Optional and
   * therefore backward-compatible — a capture from a window running older code simply omits it.
   */
  panelSettings?: Record<string, unknown>;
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
  | { swpMove: 'panelAdopted'; adoptId: string };

/** Parse a windowMessage payload as a {@link MovePayload}; null for anything else (opaque seam). */
export function parseMovePayload(payload: unknown): MovePayload | null {
  if (typeof payload !== 'object' || payload === null) {
    return null;
  }
  const record = payload as Partial<MovePayload> & { capture?: unknown };
  if (typeof record.adoptId !== 'string') {
    return null;
  }
  if (record.swpMove === 'adoptReady' || record.swpMove === 'panelAdopted') {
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
      (capture.linkChannel !== undefined && typeof capture.linkChannel !== 'string') ||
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
        linkChannel: capture.linkChannel,
        panelSettings: panelSettingsValue as Record<string, unknown> | undefined,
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
