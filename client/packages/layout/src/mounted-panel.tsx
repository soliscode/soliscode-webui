/**
 * MountedPanel: the single Dockview React component every Soliscode panel is rendered through. It is
 * a thin shell — a container `<div>` plus an effect that hands that DOM element to the panel's
 * imperative `mount` function. This is the doc 05 boundary in code: React owns the panel *frame*
 * (the dock tab, splits, drag/dock), while the panel's *content* (a SolisGrid, a chart) lives in
 * plain DOM updated outside React reconciliation. `mount` returns a disposer (e.g. `grid.destroy()` +
 * `channel.unsubscribe()`) run when the panel is closed, moved, or the host unmounts.
 *
 * The live `mount` closure is resolved at mount time from {@link MountResolverContext} keyed by panel
 * id — it is deliberately *not* stored in the Dockview panel's params, so the params stay JSON-
 * serializable and the workspace serializer (a later task) can round-trip `api.toJSON()` safely.
 */
import type { IDockviewPanelProps } from 'dockview';
import { createContext, useContext, useEffect, useRef, type ReactElement } from 'react';

/**
 * A panel's live visibility (layout-manager.md `PanelHostProps.visibility`): `visible` reflects whether
 * the panel's tab/group is currently shown, and `onChange` fires on each transition. High-rate content
 * (e.g. a chart) uses it to pause painting while hidden (charts.md).
 */
export interface PanelVisibility {
  readonly visible: boolean;
  onChange(listener: (visible: boolean) => void): () => void;
}

/** Paints a panel's imperative (vanilla-DOM) content into its container; returns a disposer. */
export type PanelMount = (container: HTMLElement, visibility?: PanelVisibility) => () => void;

/** The slice of Dockview's panel API {@link createPanelVisibility} needs (so it's testable in isolation). */
export interface VisibilitySource {
  readonly isVisible: boolean;
  onDidVisibilityChange(listener: (event: { readonly isVisible: boolean }) => void): {
    dispose(): void;
  };
}

/**
 * Adapt a Dockview panel API into a {@link PanelVisibility}: seed `visible` from `isVisible`, then track
 * `onDidVisibilityChange` and fan transitions out to listeners. Returns the visibility handle plus a
 * `dispose` that detaches the Dockview subscription.
 */
export function createPanelVisibility(source: VisibilitySource): {
  visibility: PanelVisibility;
  dispose: () => void;
} {
  let current = source.isVisible;
  const listeners = new Set<(visible: boolean) => void>();
  const sub = source.onDidVisibilityChange((event) => {
    if (event.isVisible === current) {
      return;
    }
    current = event.isVisible;
    for (const listener of listeners) {
      listener(current);
    }
  });
  const visibility: PanelVisibility = {
    get visible(): boolean {
      return current;
    },
    onChange(listener): () => void {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
  };
  return {
    visibility,
    dispose: () => {
      sub.dispose();
    },
  };
}

/** Resolves the live {@link PanelMount} for a panel id, or undefined if none is registered. */
export type MountResolver = (panelId: string) => PanelMount | undefined;

/** Supplied by {@link LayoutHost} so panels can resolve their mount without it riding in Dockview params. */
export const MountResolverContext = createContext<MountResolver>(() => undefined);

/** The serializable params Dockview stores for a Soliscode panel — content identity only, no closures. */
export interface MountedPanelParams {
  /** Identifies the hosted content (e.g. a view id). */
  contentId: string;
}

export function MountedPanel(props: IDockviewPanelProps<MountedPanelParams>): ReactElement {
  const resolveMount = useContext(MountResolverContext);
  const api = props.api;
  const panelId = api.id;
  const ref = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const el = ref.current;
    if (!el) {
      return undefined;
    }
    const mount = resolveMount(panelId);
    // No registered mount means a panel materialized without one — e.g. a future workspace restore
    // that recreates the dock tree before its content factories are wired. Render empty, don't crash.
    if (!mount) {
      return undefined;
    }
    // Bridge Dockview's per-panel visibility into the layout-manager `visibility` contract so high-rate
    // content can pause while its tab/group is hidden (charts.md). All views in this panel share it.
    const { visibility, dispose } = createPanelVisibility(api);
    const disposer = mount(el, visibility);
    return () => {
      disposer();
      dispose();
    };
  }, [resolveMount, panelId, api]);

  return (
    <div ref={ref} className="sc-panel-content" style={{ height: '100%', overflow: 'hidden' }} />
  );
}
