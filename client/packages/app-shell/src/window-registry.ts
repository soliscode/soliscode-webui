/**
 * The live window registry (layout-manager.md §Multi-window v2; #34): every window publishes its
 * FRAGMENT — saved key, epoch/seq fence, dock layout, per-window view + framework state, advisory
 * bounds — over the connection's `windowBroadcast` seam, debounced on change and in reply to an
 * `announce` request. Each window mirrors the others; the saver merges the mirror into the v2
 * workspace document, and the move control (slice 3) lists live targets from it.
 *
 * Supersession is fenced by `(windowEpoch, seq)` — the epoch is minted under the window's
 * identity lock (window-locks.ts), so a delayed fragment from a dead incarnation can never
 * replace the live one. Payloads carry a `scope` (`appId:workspaceId`): same-origin windows of a
 * DIFFERENT app/workspace share the broadcast bus but must ignore each other (Codex design gate).
 */
import type { WorkspaceLayout } from '@soliscode/layout';

import type { PanelFramework, WindowBounds } from './workspace-document.js';

/** One window's published state — everything the saver needs to persist it. */
export interface WindowFragment {
  savedKey: string;
  windowEpoch: number;
  seq: number;
  panelIds: string[];
  layout: WorkspaceLayout;
  viewState: Record<string, unknown>;
  panelFramework: Record<string, PanelFramework>;
  bounds?: WindowBounds;
}

/** The registry traffic riding `windowBroadcast` (opaque to the connection host). */
export type RegistryPayload =
  | { swpRegistry: 'fragment'; scope: string; fragment: WindowFragment }
  /** A saver accession OR a fresh main boot warming its mirror: every window replies. */
  | { swpRegistry: 'announce'; scope: string }
  /** Graceful close (pagehide): drop the sender from the LIVE mirror (its fragment persists). */
  | { swpRegistry: 'windowClosed'; scope: string; savedKey: string }
  /**
   * A restore-prompt dismissal (OQ5): the tombstone is CLUSTER state — every window records it
   * (so a future saver prunes after succession) and the CURRENT saver prunes now. A later live
   * publish for the key clears it everywhere (the window demonstrably exists).
   */
  | { swpRegistry: 'dismissWindow'; scope: string; savedKey: string };

/** Parse a windowMessage payload as registry traffic for THIS scope; null for anything else. */
export function parseRegistryPayload(payload: unknown, scope: string): RegistryPayload | null {
  if (typeof payload !== 'object' || payload === null) {
    return null;
  }
  const record = payload as Partial<RegistryPayload> & { fragment?: unknown; savedKey?: unknown };
  if (record.scope !== scope) {
    return null; // another app/workspace on the same origin — not ours
  }
  if (record.swpRegistry === 'announce') {
    return { swpRegistry: 'announce', scope };
  }
  if (record.swpRegistry === 'windowClosed' && typeof record.savedKey === 'string') {
    return { swpRegistry: 'windowClosed', scope, savedKey: record.savedKey };
  }
  if (record.swpRegistry === 'dismissWindow' && typeof record.savedKey === 'string') {
    return { swpRegistry: 'dismissWindow', scope, savedKey: record.savedKey };
  }
  if (record.swpRegistry === 'fragment') {
    const fragment = asFragment(record.fragment);
    return fragment ? { swpRegistry: 'fragment', scope, fragment } : null;
  }
  return null;
}

function asFragment(value: unknown): WindowFragment | null {
  if (typeof value !== 'object' || value === null) {
    return null;
  }
  // Validate structurally from unknowns — the payload crossed a window boundary; typed casts
  // would erase the null checks under strictTypeChecked (the window-move.ts lesson).
  const record = value as Record<string, unknown>;
  const savedKey = record['savedKey'];
  const windowEpoch = record['windowEpoch'];
  const seq = record['seq'];
  const panelIds = record['panelIds'];
  const layout: unknown = record['layout'];
  const viewState: unknown = record['viewState'];
  const panelFramework: unknown = record['panelFramework'];
  if (
    typeof savedKey !== 'string' ||
    savedKey === '' ||
    typeof windowEpoch !== 'number' ||
    typeof seq !== 'number' ||
    !Array.isArray(panelIds) ||
    typeof layout !== 'object' ||
    layout === null ||
    typeof viewState !== 'object' ||
    viewState === null ||
    typeof panelFramework !== 'object' ||
    panelFramework === null
  ) {
    return null;
  }
  const fragment: WindowFragment = {
    savedKey,
    windowEpoch,
    seq,
    panelIds: panelIds.filter((id): id is string => typeof id === 'string'),
    layout: layout as WorkspaceLayout,
    viewState: viewState as Record<string, unknown>,
    panelFramework: panelFramework as Record<string, PanelFramework>,
  };
  const bounds = record['bounds'];
  if (typeof bounds === 'object' && bounds !== null) {
    fragment.bounds = bounds as WindowFragment['bounds'];
  }
  return fragment;
}

/** A mirrored live window: its latest fragment + the HOST-STAMPED runtime id for addressing. */
export interface MirrorEntry {
  fragment: WindowFragment;
  /**
   * The sender's runtime window id as stamped by the connection host on delivery (windowMessage
   * `fromWindowId`) — used to ADDRESS the window (`windowSend`, e.g. a direct panel move), never
   * for ordering (that is the epoch/seq fence). Host-stamped ⇒ unspoofable by the payload.
   */
  runtimeWindowId: string;
}

/**
 * The mirror of OTHER windows' latest fragments, `(windowEpoch, seq)`-fenced. Pure state — the
 * shell feeds it parsed payloads and reads it at merge time.
 */
export class WindowMirror {
  private readonly entries = new Map<string, MirrorEntry>();

  /** Apply a fragment; stale (older epoch, or older seq within an epoch) ones are dropped. */
  apply(fragment: WindowFragment, runtimeWindowId: string): void {
    const current = this.entries.get(fragment.savedKey);
    if (
      current !== undefined &&
      (fragment.windowEpoch < current.fragment.windowEpoch ||
        (fragment.windowEpoch === current.fragment.windowEpoch &&
          fragment.seq <= current.fragment.seq))
    ) {
      return;
    }
    this.entries.set(fragment.savedKey, { fragment, runtimeWindowId });
  }

  /** Drop a window from the LIVE mirror (its saved fragment persists in the document). */
  remove(savedKey: string): void {
    this.entries.delete(savedKey);
  }

  /** The latest live fragment per saved key. */
  live(): WindowFragment[] {
    return [...this.entries.values()].map((entry) => entry.fragment);
  }

  /** The live windows with their addressable runtime ids (direct-adoption targets, slice 3/#118). */
  liveEntries(): MirrorEntry[] {
    return [...this.entries.values()];
  }
}
