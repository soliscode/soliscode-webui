/**
 * The persisted workspace document (doc 05 workspace persistence; layout-manager.md §Multi-window
 * v2, #34). v2 is multi-window: `windows[]`, each a self-contained fragment — its opaque dock-tree
 * {@link WorkspaceLayout} plus PER-WINDOW view state and framework-owned panel state. Panel ids
 * are deliberately NOT unique workspace-wide (two windows may open the same catalog panel; the
 * link bus keys members by `(windowId, panelId)` for exactly this reason) — per-window scoping
 * means their states never collide here.
 *
 * `key` is a stable per-saved-window identity ({@link MAIN_WINDOW_KEY} for the main window; a
 * UUID minted when a secondary first persists) — NOT the runtime windowId, which is per-load.
 *
 * {@link parseWorkspace} stays forgiving in one direction only: a v1 envelope (single-window) and
 * a legacy bare-layout document both parse as a one-window v2 under `w-main`, so existing saves
 * restore; corrupt JSON or a foreign/future version parses null (the shell starts fresh).
 */
import type { WorkspaceLayout } from '@soliscode/layout';
import { parseLinkKept, type LinkKept } from './link-kept.js';

/** The envelope schema version. Bump when the envelope (not a panel's own state) changes shape. */
export const WORKSPACE_DOCUMENT_VERSION = 2;

/** The main window's stable saved-window key (layout-manager.md §Multi-window v2). */
export const MAIN_WINDOW_KEY = 'w-main';

/**
 * Framework-owned per-panel state: the panel's link identity and edges (ADR-0031) and its
 * panel-scope setting overrides (ADR-0028), separate from view state.
 *
 * `settings` is the durable home of `panel`-scope settings (ADR-0028). It lives HERE, per window,
 * because panel ids are deliberately not unique workspace-wide — the identity of "this panel" is
 * `(window key, panelId)`, and the settings resource is not addressable at panel scope anyway.
 */
export interface PanelFramework {
  /**
   * This panel's stable identity for linking (ADR-0031), minted if absent whenever the panel becomes
   * live and carried through reload, restore and a cross-window move.
   *
   * It exists because `(window key, panelId)` — the identity the rest of this file is built on —
   * cannot name a link endpoint. A link is stored on the panel that RECEIVES and names the panel it
   * receives from, so the reference outlives both endpoints' positions: a cross-window move would
   * leave every edge naming the panel's old home. The instance id is the panel itself, wherever it
   * currently lives.
   *
   * Optional in the type because a document written before ADR-0031 has none; every live panel has
   * one within a tick of being restored.
   */
  instanceId?: string;
  /**
   * The panel instances this panel receives context from (ADR-0031), oldest first.
   *
   * Stored on the SINK and naming the SOURCE, so an edge outlives both endpoints' positions: a panel
   * keeps its instance id across a cross-window move, which a `(window, panel)` reference could not.
   * An entry naming an instance that is not open is inert — the normal state mid-restore — and is
   * pruned when the source is known to be gone for good.
   */
  linkSources?: string[];
  /** Panel-scope setting overrides for THIS window's instance of this panel (ADR-0028). */
  settings?: Record<string, unknown>;
  /**
   * The values this panel's `keep` link rules go on showing when its links are cut (ADR-0050 D3):
   * view id → one entry per kept type. Bounded on read and write ({@link parseLinkKept}).
   */
  linkKept?: LinkKept;
}

/** Advisory window placement (best-effort — browsers may ignore it; never promised). */
export interface WindowBounds {
  x: number;
  y: number;
  w: number;
  h: number;
}

/** One saved window: its stable key, advisory bounds, dock tree, and per-window panel state. */
export interface WorkspaceWindow {
  key: string;
  bounds?: WindowBounds;
  layout: WorkspaceLayout;
  /** View-owned state, keyed `${panelId}/${viewId}` — scoped to THIS window's panels. */
  viewState: Record<string, unknown>;
  /** Framework-owned state (the link channel), keyed by panelId — scoped to THIS window. */
  panelFramework: Record<string, PanelFramework>;
}

interface WorkspaceDocument {
  version: number;
  windows: WorkspaceWindow[];
}

/** The parsed document: every saved window's fragment (the main window is key `w-main`). */
export interface ParsedWorkspace {
  windows: WorkspaceWindow[];
}

/** Serialize the full multi-window state into a persistable v2 JSON document. */
export function serializeWorkspace(windows: WorkspaceWindow[]): string {
  const document: WorkspaceDocument = { version: WORKSPACE_DOCUMENT_VERSION, windows };
  return JSON.stringify(document);
}

/**
 * Parse a persisted workspace document. Returns null for anything this version can't use — corrupt
 * JSON, a non-object, a foreign/future version, or an envelope missing its windows — so the caller
 * starts fresh. A v1 (single-window) envelope and a legacy bare-layout document both read as a
 * one-window v2 under {@link MAIN_WINDOW_KEY}, preserving earlier saves.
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
    if (record['version'] === 1) {
      // v1 single-window envelope → one-window v2. Its flat viewState/panelFramework were, by
      // construction, all this one window's panels.
      const layout = record['layout'];
      if (typeof layout !== 'object' || layout === null) {
        return null;
      }
      return {
        windows: [
          {
            key: MAIN_WINDOW_KEY,
            layout: layout as WorkspaceLayout,
            viewState: asRecord(record['viewState']),
            panelFramework: asPanelFramework(record['panelFramework']),
          },
        ],
      };
    }
    if (record['version'] !== WORKSPACE_DOCUMENT_VERSION) {
      return null; // a future/foreign version is not ours to interpret — start fresh
    }
    const windows = record['windows'];
    if (!Array.isArray(windows)) {
      return null;
    }
    const parsedWindows: WorkspaceWindow[] = [];
    for (const entry of windows) {
      const window = asWorkspaceWindow(entry);
      if (window === null) {
        return null; // one malformed window invalidates the envelope (don't restore half a doc)
      }
      parsedWindows.push(window);
    }
    return { windows: parsedWindows };
  }

  // Legacy bare-layout document (pre-envelope): the whole object is the dock tree; no view or
  // framework state. Its structural validity is the layout controller's restore to check.
  return {
    windows: [{ key: MAIN_WINDOW_KEY, layout: record, viewState: {}, panelFramework: {} }],
  };
}

function asWorkspaceWindow(value: unknown): WorkspaceWindow | null {
  if (typeof value !== 'object' || value === null) {
    return null;
  }
  const record = value as Record<string, unknown>;
  const key = record['key'];
  const layout = record['layout'];
  if (typeof key !== 'string' || key === '' || typeof layout !== 'object' || layout === null) {
    return null;
  }
  const window: WorkspaceWindow = {
    key,
    layout: layout as WorkspaceLayout,
    viewState: asRecord(record['viewState']),
    panelFramework: asPanelFramework(record['panelFramework']),
  };
  const bounds = asBounds(record['bounds']);
  if (bounds) {
    window.bounds = bounds;
  }
  return window;
}

function asBounds(value: unknown): WindowBounds | undefined {
  if (typeof value !== 'object' || value === null) {
    return undefined;
  }
  const record = value as Record<string, unknown>;
  const nums = [record['x'], record['y'], record['w'], record['h']];
  if (nums.some((n) => typeof n !== 'number' || !Number.isFinite(n))) {
    return undefined;
  }
  return { x: nums[0] as number, y: nums[1] as number, w: nums[2] as number, h: nums[3] as number };
}

function asRecord(value: unknown): Record<string, unknown> {
  return typeof value === 'object' && value !== null ? (value as Record<string, unknown>) : {};
}

/**
 * Read the per-panel framework map, keeping only well-formed fields.
 *
 * Field-wise rather than entry-wise (ADR-0028): the previous version kept an entry only if it had a
 * string `linkChannel`, which would have silently dropped a settings-only panel on every reload —
 * and dropped a valid `settings` map alongside a malformed channel. An entry survives if ANY field
 * is well-formed; a panel with none contributes nothing, as before.
 *
 * `instanceId` joins that rule (ADR-0031), and it is the field most easily lost here: a panel whose
 * only framework state is its identity is exactly the common case, so a guard that forgot it would
 * mint an id, save it, and drop it again on the next load — links surviving a save and vanishing on
 * reload, with nothing wrong at the linking layer. A duplicate id within one window is REFUSED
 * (first entry wins): two panels sharing an instance id would share one link channel, which is the
 * failure the identity exists to prevent, arriving through a file rather than a message.
 */
function asPanelFramework(value: unknown): Record<string, PanelFramework> {
  const out: Record<string, PanelFramework> = {};
  const seenInstanceIds = new Set<string>();
  for (const [panelId, entry] of Object.entries(asRecord(value))) {
    const raw = entry as {
      instanceId?: unknown;
      linkSources?: unknown;
      settings?: unknown;
      linkKept?: unknown;
    } | null;
    const instanceId = raw?.instanceId;
    // Well-formed entries only, and de-duped: a repeated source would join its channel twice and
    // leave once, stranding a membership the sink no longer believes it has.
    const sourcesValue: unknown = raw?.linkSources;
    const sources = Array.isArray(sourcesValue)
      ? [...new Set(sourcesValue.filter((id): id is string => typeof id === 'string' && id !== ''))]
      : undefined;
    // Values are opaque (any JSON a declaration allows), so only the MAP shape is checked here; the
    // settings service discards a value its declaration rejects at load, as it does for any scope.
    const settings =
      typeof raw?.settings === 'object' && raw.settings !== null && !Array.isArray(raw.settings)
        ? (raw.settings as Record<string, unknown>)
        : undefined;
    const kept: PanelFramework = {};
    if (typeof instanceId === 'string' && instanceId !== '' && !seenInstanceIds.has(instanceId)) {
      seenInstanceIds.add(instanceId);
      kept.instanceId = instanceId;
    }
    if (sources !== undefined && sources.length > 0) {
      kept.linkSources = sources;
    }
    if (settings !== undefined && Object.keys(settings).length > 0) {
      kept.settings = settings;
    }
    // ADR-0050 D3: all of it or none — a `linkKept` that breaks a bound is dropped, and the entry's
    // other fields stay.
    const linkKept = parseLinkKept(raw?.linkKept);
    if (linkKept !== undefined) {
      kept.linkKept = linkKept;
    }
    if (
      kept.instanceId !== undefined ||
      kept.linkSources !== undefined ||
      kept.settings !== undefined ||
      kept.linkKept !== undefined
    ) {
      out[panelId] = kept;
    }
  }
  return out;
}
