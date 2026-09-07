/**
 * LayoutHost: the React wrapper around Dockview's dock tree (doc 05 §Layout and windowing). It is the
 * single place the layout package touches Dockview's React bindings — the rest of the app drives the
 * dock tree through the package-owned {@link LayoutController} handed to {@link LayoutHostProps.onReady},
 * never against Dockview directly (doc 12: `@soliscode/layout` is *the* Dockview integration point).
 * The high-rate data plane never re-renders through here: panels host imperative content (grids,
 * charts) mounted into their DOM via {@link MountedPanel}, outside React reconciliation.
 */
import {
  DockviewReact,
  type DockviewDidDropEvent,
  type DockviewReadyEvent,
  type IDockviewPanelProps,
} from 'dockview';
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
  LinkIndicatorContext,
  MoveControlContext,
  PanelTab,
  type PanelLinkIndicator,
  type MoveTargets,
} from './panel-tab.js';

export interface LayoutHostProps {
  /** Receives the {@link LayoutController} once the dock tree is ready (panel open/close, serialize). */
  onReady?: (controller: LayoutController) => void;
  /** Theme/layout class applied to the dock container; defaults to the base host class. */
  className?: string;
  /**
   * What each tab shows about its panel's links (ADR-0031): the titles of the panels it follows.
   * Non-interactive — the controls are framework actions in the panel header. Undefined ⇒ no
   * indicator is rendered at all.
   */
  linkIndicator?: PanelLinkIndicator;
  /**
   * Cross-window move surface (layout-manager.md §Cross-window move v1 + v2 slice 3). When
   * provided, each panel tab renders an icon-only pop-out button (#118: move to a NEW window;
   * existing-window moves are the cross-window tab drag) whose
   * actions run in the user's gesture; omit ⇒ none.
   */
  moveTargets?: MoveTargets;
  /**
   * External drag-and-drop (ADR-0022 §6, the catalog dialog's drag-out): the dataTransfer type to
   * accept, and the callback receiving the dropped panel id + dock position. Same-window HTML5
   * drags only — the #102 cross-window machinery is keyed to Dockview tab drags and is unrelated.
   */
  externalDragType?: string;
  onExternalDrop?: (panelId: string, position?: ExternalDropPosition) => void;
}

/** Where an external drop landed, in the layout controller's position vocabulary. */
interface ExternalDropPosition {
  referencePanelId: string;
  direction: 'left' | 'right' | 'above' | 'below' | 'within';
}

const DROP_DIRECTIONS: Record<string, ExternalDropPosition['direction']> = {
  top: 'above',
  bottom: 'below',
  left: 'left',
  right: 'right',
  center: 'within',
};

// Every Soliscode panel renders through the one MountedPanel shell (it bridges to imperative content).
// A stable map keeps DockviewReact from re-initializing on every render.
const COMPONENTS: Record<string, FunctionComponent<IDockviewPanelProps>> = {
  [MOUNTED_COMPONENT]: MountedPanel as FunctionComponent<IDockviewPanelProps>,
};

export function LayoutHost({
  onReady,
  className,
  linkIndicator,
  moveTargets,
  externalDragType,
  onExternalDrop,
}: LayoutHostProps): ReactElement {
  const controllerRef = useRef<LayoutControllerHandle | undefined>(undefined);
  // The live mount closures keyed by panel id. Owned here (stable across renders), written by the
  // controller's openPanel, and read by each MountedPanel through MountResolverContext — so the
  // closures never ride in Dockview's serializable panel params.
  const mountsRef = useRef<Map<string, PanelMount>>(new Map());
  const resolveMount = useCallback<MountResolver>((id) => mountsRef.current.get(id), []);

  const dragTypeRef = useRef(externalDragType);
  useEffect(() => {
    dragTypeRef.current = externalDragType;
  }, [externalDragType]);
  const dragOverDisposeRef = useRef<(() => void) | undefined>(undefined);
  const handleReady = useCallback(
    (event: DockviewReadyEvent): void => {
      const controller = createLayoutController(event.api, mountsRef.current);
      controllerRef.current = controller;
      // External drag acceptance (the catalog drag-out) is an API event, not a react prop: accept
      // only our payload type so foreign drags never light the dock's drop overlays.
      const sub = event.api.onUnhandledDragOverEvent((e) => {
        const type = dragTypeRef.current;
        if (
          type !== undefined &&
          e.nativeEvent instanceof DragEvent &&
          (e.nativeEvent.dataTransfer?.types.includes(type) ?? false)
        ) {
          e.accept();
        }
      });
      dragOverDisposeRef.current = () => {
        sub.dispose();
      };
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
      dragOverDisposeRef.current?.();
      controllerRef.current?.dispose();
    },
    []
  );

  // External drag-out (the catalog dialog): map an accepted drop back to a controller position
  // (group edge splits + center = tab into the reference panel's group).
  const handleDidDrop = useCallback(
    (event: DockviewDidDropEvent): void => {
      if (externalDragType === undefined || onExternalDrop === undefined) {
        return;
      }
      const native = event.nativeEvent;
      if (!(native instanceof DragEvent)) {
        return;
      }
      const panelId = native.dataTransfer?.getData(externalDragType);
      if (panelId === undefined || panelId === '') {
        return;
      }
      const reference = event.group?.activePanel?.id;
      const direction = DROP_DIRECTIONS[event.position];
      onExternalDrop(
        panelId,
        reference !== undefined && direction !== undefined
          ? { referencePanelId: reference, direction }
          : undefined
      );
    },
    [externalDragType, onExternalDrop]
  );

  return (
    <MountResolverContext.Provider value={resolveMount}>
      <LinkIndicatorContext.Provider value={linkIndicator}>
        <MoveControlContext.Provider value={moveTargets}>
          <DockviewReact
            className={className ?? 'sc-layout-host'}
            onReady={handleReady}
            components={COMPONENTS}
            defaultTabComponent={PanelTab}
            onDidDrop={handleDidDrop}
          />
        </MoveControlContext.Provider>
      </LinkIndicatorContext.Provider>
    </MountResolverContext.Provider>
  );
}
