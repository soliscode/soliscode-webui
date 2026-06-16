/**
 * LayoutController: the package-owned façade over the dock tree. It is the seam every consumer drives
 * the layout through — the app shell opens/closes panels, and workspace save/restore serializes the
 * dock tree, *through this interface*, never against Dockview directly. Keeping Dockview's own
 * `DockviewApi` private to `@soliscode/layout` is what makes this package the single Dockview
 * integration point (doc 12) and lets the implementation evolve without rippling into the shell.
 *
 * v1 exposes read-only introspection over the (empty) dock tree plus `clear`. Opening panels with
 * mounted vanilla content and workspace serialize/restore — backed by {@link PanelRegistry} — land in
 * the following steps and extend this interface additively.
 */
import type { DockviewApi } from 'dockview';

export interface LayoutController {
  /** True when no panels are open. */
  isEmpty(): boolean;
  /** Number of open panels across the whole dock tree. */
  panelCount(): number;
  /** Remove every open panel (e.g. before restoring a saved workspace). */
  clear(): void;
}

/**
 * Wraps a Dockview {@link DockviewApi} as a {@link LayoutController}. Internal to the package — only
 * {@link LayoutHost} constructs one (from its `onReady` event) and hands the controller, not the api,
 * to consumers.
 */
export function createLayoutController(api: DockviewApi): LayoutController {
  return {
    isEmpty: () => api.totalPanels === 0,
    panelCount: () => api.totalPanels,
    clear: () => {
      api.clear();
    },
  };
}
