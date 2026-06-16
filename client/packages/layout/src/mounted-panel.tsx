/**
 * MountedPanel: the single Dockview React component every Soliscode panel is rendered through. It is
 * a thin shell — a container `<div>` plus an effect that hands that DOM element to the panel's
 * imperative `mount` function. This is the doc 05 boundary in code: React owns the panel *frame*
 * (the dock tab, splits, drag/dock), while the panel's *content* (a SolisGrid, a chart) lives in
 * plain DOM updated outside React reconciliation. `mount` returns a disposer (e.g. `grid.destroy()` +
 * `channel.unsubscribe()`) run when the panel is closed, moved, or the host unmounts.
 */
import type { IDockviewPanelProps } from 'dockview';
import { useEffect, useRef, type ReactElement } from 'react';

/** Params {@link createLayoutController} stashes in a Dockview panel: its imperative mount + identity. */
export interface MountedPanelParams {
  /** Mounts the panel's imperative content into the container; returns a disposer. */
  mount: (container: HTMLElement) => () => void;
  /** Identifies the hosted content (e.g. a view id); mirrored into the PanelRegistry. */
  contentId: string;
}

export function MountedPanel(props: IDockviewPanelProps<MountedPanelParams>): ReactElement {
  const ref = useRef<HTMLDivElement>(null);
  const { mount } = props.params;

  useEffect(() => {
    const el = ref.current;
    if (!el) {
      return undefined;
    }
    return mount(el);
  }, [mount]);

  return (
    <div ref={ref} className="sc-panel-content" style={{ height: '100%', overflow: 'hidden' }} />
  );
}
