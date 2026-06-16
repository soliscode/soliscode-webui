/**
 * LayoutController: the package-owned façade over the dock tree. It is the seam every consumer drives
 * the layout through — the app shell opens/closes panels *through this interface*, never against
 * Dockview directly. Keeping Dockview's own `DockviewApi` private to `@soliscode/layout` is what makes
 * this package the single Dockview integration point (doc 12) and lets the implementation evolve
 * without rippling into the shell.
 *
 * Panels host imperative (vanilla-DOM) content via {@link MountedPanel}: `openPanel` registers a
 * Dockview panel whose `mount` paints the container and returns a disposer, so the high-rate data
 * plane never flows through React (doc 05). The controller mirrors the live dock tree into a
 * {@link PanelRegistry} (framework-agnostic order + active panel) for the shell's view-catalog/"open
 * panels" UI; workspace serialize/restore (a later task) builds on that same registry.
 */
import type { DockviewApi, IDockviewPanel } from 'dockview';

import type { MountedPanelParams, PanelMount } from './mounted-panel.js';
import { PanelRegistry, type PanelSpec } from './panel-registry.js';

/**
 * An opaque, JSON-serializable snapshot of the dock tree (structure + each panel's content id).
 * Persist it verbatim — e.g. as a workspace document — and pass it back to {@link LayoutController.restore};
 * its shape is private to `@soliscode/layout` (it wraps Dockview's serialized form).
 */
export type WorkspaceLayout = Record<string, unknown>;

/** Builds the imperative mount for a restored panel from its content id (e.g. a view id). */
export type MountForContent = (contentId: string, panelId: string) => PanelMount | undefined;

/** A request to open a panel hosting imperative content. Re-opening an existing id focuses it. */
export interface OpenPanelSpec {
  /** Stable panel id, unique within the layout. Re-opening focuses the existing panel. */
  id: string;
  /** Tab title. */
  title: string;
  /** Identifies the hosted content (e.g. a view id); defaults to {@link id}. */
  contentId?: string;
  /** Paints the panel's imperative content into the container; returns a disposer run on close/move. */
  mount: PanelMount;
}

export interface LayoutController {
  /** Opens a panel, or focuses it if its id is already open. Returns true when a new panel was added. */
  openPanel(spec: OpenPanelSpec): boolean;
  /** Closes a panel (its content disposer runs). Returns true if it was open. */
  closePanel(id: string): boolean;
  /** True when no panels are open. */
  isEmpty(): boolean;
  /** Number of open panels across the whole dock tree. */
  panelCount(): number;
  /** Open panels in insertion order (framework-agnostic view). */
  panels(): PanelSpec[];
  /** The active panel's id, or undefined when empty. */
  activePanelId(): string | undefined;
  /** Remove every open panel (e.g. before restoring a saved workspace). */
  clear(): void;
  /** Capture the dock tree as an opaque, JSON-serializable {@link WorkspaceLayout} to persist. */
  serialize(): WorkspaceLayout;
  /**
   * Replace the dock tree with a previously {@link serialize}d snapshot, rebuilding each panel's
   * imperative content via `resolveMount` (keyed by the panel's content id). A panel whose content
   * can't be resolved (e.g. a view that no longer exists in the metadata) renders empty rather than
   * failing the whole restore.
   */
  restore(layout: WorkspaceLayout, resolveMount: MountForContent): void;
  /** Subscribe to panel open/close/active changes. Returns an unsubscribe function. */
  onChange(listener: () => void): () => void;
}

/** A {@link LayoutController} plus the teardown {@link LayoutHost} runs on unmount. Package-internal. */
export interface LayoutControllerHandle extends LayoutController {
  dispose(): void;
}

/** The component name {@link MountedPanel} is registered under in {@link LayoutHost}. */
export const MOUNTED_COMPONENT = 'mounted';

/**
 * Wraps a Dockview {@link DockviewApi} as a {@link LayoutController}. Internal to the package — only
 * {@link LayoutHost} constructs one (from its `onReady` event) and hands the controller, not the api,
 * to consumers. Subscribes to Dockview's panel lifecycle to keep the {@link PanelRegistry} in sync;
 * {@link LayoutControllerHandle.dispose} detaches those subscriptions.
 *
 * `mounts` is the registry of live mount closures keyed by panel id, owned by {@link LayoutHost} and
 * read back by {@link MountedPanel} through context. Closures live here — never in Dockview params —
 * so the params Dockview serializes stay JSON-safe (Codex review, !26).
 */
export function createLayoutController(
  api: DockviewApi,
  mounts: Map<string, PanelMount>
): LayoutControllerHandle {
  const registry = new PanelRegistry();

  const toSpec = (panel: IDockviewPanel): PanelSpec => {
    const params = panel.params as MountedPanelParams | undefined;
    return {
      id: panel.id,
      title: panel.title ?? panel.id,
      contentId: params?.contentId ?? panel.id,
    };
  };

  // Dockview is the source of truth for the live dock tree (it also owns panels created by drag/dock
  // or restore); mirror its lifecycle into the registry rather than bookkeeping in parallel.
  const subscriptions = [
    api.onDidAddPanel((panel) => {
      registry.open(toSpec(panel));
    }),
    api.onDidRemovePanel((panel) => {
      registry.close(panel.id);
      // Drop the panel's mount closure (gone for good — Dockview fires this on close, not on move).
      mounts.delete(panel.id);
    }),
    api.onDidActivePanelChange((panel) => {
      if (panel) {
        registry.setActive(panel.id);
      }
    }),
  ];

  return {
    openPanel(spec) {
      const existing = api.getPanel(spec.id);
      if (existing) {
        existing.api.setActive();
        return false;
      }
      // Register the live closure before adding the panel: addPanel renders MountedPanel, whose mount
      // effect resolves the closure by panel id from this same map.
      mounts.set(spec.id, spec.mount);
      const params: MountedPanelParams = { contentId: spec.contentId ?? spec.id };
      api.addPanel<MountedPanelParams>({
        id: spec.id,
        component: MOUNTED_COMPONENT,
        title: spec.title,
        params,
      });
      return true;
    },
    closePanel(id) {
      const panel = api.getPanel(id);
      if (!panel) {
        return false;
      }
      api.removePanel(panel);
      return true;
    },
    isEmpty: () => api.totalPanels === 0,
    panelCount: () => api.totalPanels,
    panels: () => registry.list(),
    activePanelId: () => registry.active(),
    clear: () => {
      api.clear();
    },
    serialize: () => api.toJSON() as unknown as WorkspaceLayout,
    restore: (layout, resolveMount) => {
      // Clear current panels first — onDidRemovePanel drops their stale mounts. Then register the
      // restored panels' mounts by id (from the serialized {contentId}) so each MountedPanel resolves
      // its content, and finally deserialize the dock tree. Registration must precede fromJSON so the
      // panels' (async) mount effects find their closures.
      api.clear();
      const panels = (layout as { panels?: Record<string, { params?: { contentId?: string } }> })
        .panels;
      for (const [panelId, panel] of Object.entries(panels ?? {})) {
        const contentId = panel.params?.contentId ?? panelId;
        const mount = resolveMount(contentId, panelId);
        if (mount) {
          mounts.set(panelId, mount);
        }
      }
      api.fromJSON(layout as unknown as Parameters<typeof api.fromJSON>[0]);
    },
    onChange: (listener) => registry.onChange(listener),
    dispose: () => {
      for (const subscription of subscriptions) {
        subscription.dispose();
      }
    },
  };
}
