/**
 * The persisted workspace document (doc 05 workspace persistence). v1 wraps the opaque dock-tree
 * {@link WorkspaceLayout} together with per-panel view state (sort, column layout, expansion — each
 * panel owns its own shape) in a versioned envelope, so a panel's user state survives reload and
 * round-trips through the shell's autosave/restore.
 *
 * {@link parseWorkspace} is deliberately forgiving in one direction only: it reads a legacy bare-layout
 * document (pre-envelope saves) as a layout with no view state, so an existing saved workspace still
 * restores; but it returns null for corrupt JSON or a foreign/future {@link WORKSPACE_DOCUMENT_VERSION}
 * rather than guessing, so the shell starts fresh instead of restoring something it can't interpret.
 */
import type { WorkspaceLayout } from '@soliscode/layout';

/** The envelope schema version. Bump when the envelope (not a panel's own state) changes shape. */
export const WORKSPACE_DOCUMENT_VERSION = 1;

/** Framework-owned per-panel state (ADR-0016): the panel's link channel, separate from view state. */
export interface PanelFramework {
  linkChannel?: string;
}

/**
 * A persisted workspace: the dock tree, each panel's view state, and framework-owned per-panel state
 * (the link channel), all keyed by panel id. `panelFramework` is additive — older v1 saves without it
 * still parse (the field is optional).
 */
interface WorkspaceDocument {
  version: number;
  layout: WorkspaceLayout;
  viewState: Record<string, unknown>;
  panelFramework?: Record<string, PanelFramework>;
}

/** The pieces {@link parseWorkspace} hands back: the dock tree + the per-panel view + framework maps. */
export interface ParsedWorkspace {
  layout: WorkspaceLayout;
  viewState: Record<string, unknown>;
  panelFramework: Record<string, PanelFramework>;
}

/** Serialize the current dock tree + per-panel view + framework state into a persistable JSON document. */
export function serializeWorkspace(
  layout: WorkspaceLayout,
  viewState: Record<string, unknown>,
  panelFramework: Record<string, PanelFramework> = {}
): string {
  const document: WorkspaceDocument = {
    version: WORKSPACE_DOCUMENT_VERSION,
    layout,
    viewState,
    panelFramework,
  };
  return JSON.stringify(document);
}

/**
 * Parse a persisted workspace document. Returns null for anything this version can't use — corrupt
 * JSON, a non-object, a foreign/future version, or an envelope missing its layout — so the caller
 * starts fresh. A legacy bare-layout document (no `version`) is read as its layout with empty view
 * state, preserving workspaces saved before the envelope existed.
 */
export function parseWorkspace(json: string): ParsedWorkspace | null {
  let parsed: unknown;
  try {
    parsed = JSON.parse(json);
  } catch {
    return null;
  }
  if (typeof parsed !== 'object' || parsed === null) {
    return null;
  }
  const record = parsed as Record<string, unknown>;

  if ('version' in record) {
    // Envelope form. A version we don't recognize is not ours to interpret — start fresh.
    if (record['version'] !== WORKSPACE_DOCUMENT_VERSION) {
      return null;
    }
    const layout = record['layout'];
    if (typeof layout !== 'object' || layout === null) {
      return null;
    }
    return {
      layout: layout as WorkspaceLayout,
      viewState: asRecord(record['viewState']),
      panelFramework: asPanelFramework(record['panelFramework']),
    };
  }

  // Legacy bare-layout document (pre-0b): the whole object is the dock tree; no view/framework state.
  // Its structural validity is the layout controller's restore to check.
  return { layout: record, viewState: {}, panelFramework: {} };
}

function asRecord(value: unknown): Record<string, unknown> {
  return typeof value === 'object' && value !== null ? (value as Record<string, unknown>) : {};
}

/** Read the per-panel framework map, keeping only well-formed `{ linkChannel }` string entries. */
function asPanelFramework(value: unknown): Record<string, PanelFramework> {
  const out: Record<string, PanelFramework> = {};
  for (const [panelId, entry] of Object.entries(asRecord(value))) {
    const channel = (entry as { linkChannel?: unknown } | null)?.linkChannel;
    if (typeof channel === 'string') {
      out[panelId] = { linkChannel: channel };
    }
  }
  return out;
}
