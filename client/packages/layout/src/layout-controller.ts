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
  /**
   * Optional placement relative to an existing panel, to TILE rather than tab (e.g. a default layout
   * that shows several views at once). Omit ⇒ a new tab in the active group. The referenced panel must
   * already be open.
   */
  position?: {
    referencePanelId: string;
    direction: 'left' | 'right' | 'above' | 'below' | 'within';
  };
  /**
   * Keep the panel's content mounted when its tab/group is hidden (Dockview `renderer: 'always'`),
   * rather than the default unmount-on-hide. Used for keep-alive content (a streaming chart that pauses
   * painting while hidden and catches up on re-show — charts.md) so it isn't torn down + re-subscribed
   * on every tab switch. Omit for content that's fine to unmount when hidden (grids, forms).
   */
  keepMounted?: boolean;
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
  /**
   * A panel tab drag is starting (Dockview's `onWillDragPanel`). The host uses it to broadcast
   * cross-window drag intent (layout-manager.md §Cross-window tab DRAG, #102); `nativeEvent` is
   * the underlying event — only a native `DragEvent` can cross windows. Returns an unsubscribe.
   */
  onWillDragPanel(
    listener: (panelId: string, nativeEvent: DragEvent | PointerEvent) => void
  ): () => void;
}

/** A {@link LayoutController} plus the teardown {@link LayoutHost} runs on unmount. Package-internal. */
export interface LayoutControllerHandle extends LayoutController {
  dispose(): void;
}

/** A panel entry in a serialized dock tree — only the fields restore reads (its content id). */
interface SerializedPanel {
  params?: { contentId?: string };
}

/**
 * Validates the minimal shape of a {@link WorkspaceLayout} (a serialized Dockview tree {grid, panels})
 * and returns its panels, throwing on anything else — so {@link LayoutController.restore} can reject a
 * malformed/incompatible snapshot before it touches the live layout.
 */
function readSerializedPanels(layout: WorkspaceLayout): Record<string, SerializedPanel> {
  // Typed as unknown so the runtime guards are honest — a caller can hand us null/garbage despite the
  // WorkspaceLayout type (it came off the wire / from persisted JSON).
  const candidate: unknown = layout;
  if (typeof candidate !== 'object' || candidate === null) {
    throw new Error('invalid workspace layout: expected a serialized dock tree { grid, panels }');
  }
  const shape = candidate as { grid?: unknown; panels?: unknown };
  if (
    typeof shape.grid !== 'object' ||
    shape.grid === null ||
    typeof shape.panels !== 'object' ||
    shape.panels === null
  ) {
    throw new Error('invalid workspace layout: expected a serialized dock tree { grid, panels }');
  }
  return shape.panels as Record<string, SerializedPanel>;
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
        // Keep-alive content stays mounted (display:none) when hidden instead of unmounting; otherwise
        // Dockview's default (onlyWhenVisible) tears it down on tab switch.
        ...(spec.keepMounted ? { renderer: 'always' as const } : {}),
        // Tile relative to an existing panel when asked; otherwise Dockview tabs it into the active group.
        ...(spec.position
          ? {
              position: {
                referencePanel: spec.position.referencePanelId,
                direction: spec.position.direction,
              },
            }
          : {}),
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
      // Validate the snapshot shape BEFORE touching the live layout — malformed/incompatible JSON must
      // never destroy the current dock tree. Build the restored mounts in a temp map (no shared-state
      // mutation yet) so a resolver that throws or a bad snapshot can't leave stale closures behind.
      const panels = readSerializedPanels(layout);
      const restoredMounts = new Map<string, PanelMount>();
      for (const [panelId, panel] of Object.entries(panels)) {
        const contentId = panel.params?.contentId ?? panelId;
        const mount = resolveMount(contentId, panelId);
        if (mount) {
          restoredMounts.set(panelId, mount);
        }
      }

      // Snapshot current state for rollback, then swap atomically: clear → install restored mounts →
      // deserialize. Mount registration must precede fromJSON so the panels' (async) mount effects find
      // their closures. If fromJSON throws on structurally-valid-but-bad input, roll the layout and the
      // mounts map back to what they were: a best-effort rollback (a rollback failure is swallowed).
      const previousLayout = api.toJSON();
      const previousMounts = new Map(mounts);
      try {
        api.clear();
        mounts.clear();
        for (const [panelId, mount] of restoredMounts) {
          mounts.set(panelId, mount);
        }
        api.fromJSON(layout as unknown as Parameters<typeof api.fromJSON>[0]);
      } catch (error) {
        mounts.clear();
        for (const [panelId, mount] of previousMounts) {
          mounts.set(panelId, mount);
        }
        try {
          api.clear();
          api.fromJSON(previousLayout);
        } catch {
          // Best-effort rollback; the original error is the actionable one.
        }
        throw error instanceof Error ? error : new Error('workspace layout restore failed');
      }
    },
    onChange: (listener) => registry.onChange(listener),
    onWillDragPanel: (listener) => {
      const disposable = api.onWillDragPanel((event) => {
        listener(event.panel.id, event.nativeEvent);
      });
      return () => {
        disposable.dispose();
      };
    },
    dispose: () => {
      for (const subscription of subscriptions) {
        subscription.dispose();
      }
    },
  };
}
