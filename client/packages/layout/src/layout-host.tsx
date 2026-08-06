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
import { injectDockTheme } from './dock-theme.js';
import {
  MountedPanel,
  MountResolverContext,
  type MountResolver,
  type PanelMount,
} from './mounted-panel.js';
import {
  LinkControlContext,
  MoveControlContext,
  PanelTab,
  type LinkMembership,
  type MoveTargets,
} from './panel-tab.js';

export interface LayoutHostProps {
  /** Receives the {@link LayoutController} once the dock tree is ready (panel open/close, serialize). */
  onReady?: (controller: LayoutController) => void;
  /** Theme/layout class applied to the dock container; defaults to the base host class. */
  className?: string;
  /**
   * Panel-linking membership accessor (ADR-0016). When provided, each panel tab renders a colored
   * channel picker wired to it; omit it and tabs render the plain default (no link control).
   */
  linkMembership?: LinkMembership;
  /**
   * Cross-window move surface (layout-manager.md §Cross-window move v1 + v2 slice 3). When
   * provided, each panel tab renders a move picker (new window + live registry targets) whose
   * actions run in the user's gesture; omit ⇒ none.
   */
  moveTargets?: MoveTargets;
}

// Every Soliscode panel renders through the one MountedPanel shell (it bridges to imperative content).
// A stable map keeps DockviewReact from re-initializing on every render.
const COMPONENTS: Record<string, FunctionComponent<IDockviewPanelProps>> = {
  [MOUNTED_COMPONENT]: MountedPanel as FunctionComponent<IDockviewPanelProps>,
};

export function LayoutHost({
  onReady,
  className,
  linkMembership,
  moveTargets,
}: LayoutHostProps): ReactElement {
  const controllerRef = useRef<LayoutControllerHandle | undefined>(undefined);
  // The live mount closures keyed by panel id. Owned here (stable across renders), written by the
  // controller's openPanel, and read by each MountedPanel through MountResolverContext — so the
  // closures never ride in Dockview's serializable panel params.
  const mountsRef = useRef<Map<string, PanelMount>>(new Map());
  const resolveMount = useCallback<MountResolver>((id) => mountsRef.current.get(id), []);

  const handleReady = useCallback(
    (event: DockviewReadyEvent): void => {
      const controller = createLayoutController(event.api, mountsRef.current);
      controllerRef.current = controller;
      onReady?.(controller);
    },
    [onReady]
  );

  // The dock-chrome theme bridge (#106): binds dockview's --dv-* chrome to the theme tokens and
  // draws the panel/tab edges stock dockview lacks. Idempotent per document.
  useEffect(() => {
    injectDockTheme();
  }, []);

  // Detach the controller's Dockview lifecycle subscriptions when the host unmounts.
  useEffect(
    () => () => {
      controllerRef.current?.dispose();
    },
    []
  );

  return (
    <MountResolverContext.Provider value={resolveMount}>
      <LinkControlContext.Provider value={linkMembership}>
        <MoveControlContext.Provider value={moveTargets}>
          <DockviewReact
            className={className ?? 'sc-layout-host'}
            onReady={handleReady}
            components={COMPONENTS}
            defaultTabComponent={PanelTab}
          />
        </MoveControlContext.Provider>
      </LinkControlContext.Provider>
    </MountResolverContext.Provider>
  );
}
