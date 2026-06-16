/**
 * LayoutHost: the React wrapper around Dockview's dock tree (doc 05 §Layout and windowing). It is the
 * single place the layout package touches Dockview's React bindings — the rest of the app drives the
 * dock tree through the package-owned {@link LayoutController} handed to {@link LayoutHostProps.onReady},
 * never against Dockview directly (doc 12: `@soliscode/layout` is *the* Dockview integration point).
 * The high-rate data plane never re-renders through here: panels host imperative content (grids,
 * charts) mounted into their DOM via {@link MountedPanel}, outside React reconciliation.
 */
import { DockviewReact, type DockviewReadyEvent, type IDockviewPanelProps } from 'dockview';
import { useCallback, useEffect, useRef, type FunctionComponent, type ReactElement } from 'react';

import {
  createLayoutController,
  MOUNTED_COMPONENT,
  type LayoutController,
  type LayoutControllerHandle,
} from './layout-controller.js';
import { MountedPanel } from './mounted-panel.js';

export interface LayoutHostProps {
  /** Receives the {@link LayoutController} once the dock tree is ready (panel open/close, serialize). */
  onReady?: (controller: LayoutController) => void;
  /** Theme/layout class applied to the dock container; defaults to the base host class. */
  className?: string;
}

// Every Soliscode panel renders through the one MountedPanel shell (it bridges to imperative content).
// A stable map keeps DockviewReact from re-initializing on every render.
const COMPONENTS: Record<string, FunctionComponent<IDockviewPanelProps>> = {
  [MOUNTED_COMPONENT]: MountedPanel as FunctionComponent<IDockviewPanelProps>,
};

export function LayoutHost({ onReady, className }: LayoutHostProps): ReactElement {
  const controllerRef = useRef<LayoutControllerHandle | undefined>(undefined);

  const handleReady = useCallback(
    (event: DockviewReadyEvent): void => {
      const controller = createLayoutController(event.api);
      controllerRef.current = controller;
      onReady?.(controller);
    },
    [onReady]
  );

  // Detach the controller's Dockview lifecycle subscriptions when the host unmounts.
  useEffect(
    () => () => {
      controllerRef.current?.dispose();
    },
    []
  );

  return (
    <DockviewReact
      className={className ?? 'sc-layout-host'}
      onReady={handleReady}
      components={COMPONENTS}
    />
  );
}
