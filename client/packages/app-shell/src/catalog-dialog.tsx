/**
 * The panel-catalog dialog content (ADR-0022 slice 3; dialogs.md §Catalog specifics): one entry
 * per metadata panel (plus the framework's synthetic notifications entry), click-to-add into the
 * active group and HTML5 drag-out to a dock position (the drop side lives in the layout host).
 * Presentation-aware: a drawer stays open across adds (arranging several panels is the point);
 * `floating` closes on add. Drag-out is a DRAWER affordance only — a floating catalog is a masked
 * modal above the dock, so there is no reachable drop target and its entries are click-only. The
 * `data-panel` hook is the e2e + panel-linking contract carried over from the retired sidebar.
 */
import { Tooltip } from 'antd';
import type { ReactElement } from 'react';
import { resolveIcon } from '@soliscode/components';

import type { PanelModel } from './interpreter.js';

/** The drag payload type for catalog drag-out (consumed by the layout host's external-drop path). */
export const CATALOG_DRAG_TYPE = 'application/x-soliscode-panel';

export interface CatalogDialogProps {
  panels: PanelModel[];
  /** Click-to-add: open in the active group (the shell's openView, audit-logged panel.open). */
  onOpenPanel: (panelId: string) => void;
  /** The hosting presentation: floating closes on add, drawers stay open. */
  presentation: string;
  close: () => void;
}

export function CatalogDialog({
  panels,
  onOpenPanel,
  presentation,
  close,
}: CatalogDialogProps): ReactElement {
  const draggable = presentation !== 'floating';
  return (
    <ul
      className="sc-catalog-dialog"
      aria-label="Panel catalog"
      style={{ listStyle: 'none', margin: 0, padding: 0 }}
    >
      {panels.map((panel) => {
        const icon = resolveIcon(panel.icon);
        const item = (
          <button
            type="button"
            className="sc-catalog-item"
            data-panel={panel.id}
            draggable={draggable}
            onDragStart={
              draggable
                ? (e) => {
                    // Drag-out (net-new, ADR-0022 §6): carry the panel id; the dock host's
                    // external-drop wiring opens it at the indicated position. Same-window only.
                    e.dataTransfer.setData(CATALOG_DRAG_TYPE, panel.id);
                    e.dataTransfer.effectAllowed = 'copy';
                  }
                : undefined
            }
            onClick={() => {
              onOpenPanel(panel.id);
              if (presentation === 'floating') {
                close(); // a floating catalog is an interruption; a drawer is a working surface
              }
            }}
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: 8,
              width: '100%',
              textAlign: 'left',
              padding: '6px 8px',
              border: '1px solid var(--sc-color-border-subtle)',
              borderRadius: 4,
              background: 'none',
              cursor: 'pointer',
              marginBottom: 6,
            }}
          >
            {icon !== undefined && <span aria-hidden="true">{icon}</span>}
            <span>{panel.title}</span>
          </button>
        );
        return (
          <li key={panel.id}>
            {panel.description ? (
              <Tooltip title={panel.description} placement="left">
                {item}
              </Tooltip>
            ) : (
              item
            )}
          </li>
        );
      })}
    </ul>
  );
}
