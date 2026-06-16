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

/** Paints a panel's imperative (vanilla-DOM) content into its container; returns a disposer. */
export type PanelMount = (container: HTMLElement) => () => void;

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
  const panelId = props.api.id;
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
    return mount(el);
  }, [resolveMount, panelId]);

  return (
    <div ref={ref} className="sc-panel-content" style={{ height: '100%', overflow: 'hidden' }} />
  );
}
