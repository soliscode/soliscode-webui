/**
 * LayoutHost: the React wrapper around Dockview's dock tree (doc 05 §Layout and windowing). It is the
 * single place the layout package touches Dockview's React bindings — the rest of the app drives the
 * dock tree through the package-owned {@link LayoutController} handed to {@link LayoutHostProps.onReady},
 * never against Dockview directly (doc 12: `@soliscode/layout` is *the* Dockview integration point).
 * The high-rate data plane never re-renders through here: panels host imperative content (grids,
 * charts) mounted into their DOM, outside React reconciliation.
 *
 * v1 renders an empty dock tree; opening panels with mounted vanilla content and workspace
 * serialize/restore land in the following steps.
 */
import {
  DockviewReact,
  type DockviewReadyEvent,
  type IDockviewPanelProps,
} from 'dockview';
import { useCallback, type FunctionComponent, type ReactElement } from 'react';

import { createLayoutController, type LayoutController } from './layout-controller.js';

export interface LayoutHostProps {
  /** Receives the {@link LayoutController} once the dock tree is ready (panel open/close, serialize). */
  onReady?: (controller: LayoutController) => void;
  /** Theme/layout class applied to the dock container; defaults to the base host class. */
  className?: string;
}

// No registered panel components yet — panels arrive in the next step. A stable empty map keeps
// DockviewReact from re-initializing on every render.
const NO_COMPONENTS: Record<string, FunctionComponent<IDockviewPanelProps>> = {};

export function LayoutHost({ onReady, className }: LayoutHostProps): ReactElement {
  const handleReady = useCallback(
    (event: DockviewReadyEvent): void => {
      onReady?.(createLayoutController(event.api));
    },
    [onReady]
  );

  return (
    <DockviewReact
      className={className ?? 'sc-layout-host'}
      onReady={handleReady}
      components={NO_COMPONENTS}
    />
  );
}
