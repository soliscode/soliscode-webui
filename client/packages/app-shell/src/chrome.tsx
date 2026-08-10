/**
 * The shell chrome: the menu bar built from the metadata menus + global actions, and the panel catalog
 * listing every panel. Both are pure React (low rate) — they render structure and dispatch an action;
 * the panel that opens hosts the data plane outside React (doc 05). Every affordance renders through the
 * {@link LabeledAction} primitive per the menu bar's label-style, and menu items keep their `data-panel` /
 * `data-builtin` hooks so the host's wiring stays addressable in tests and by panel-linking.
 */
import { LabeledAction, type LabelStyle } from '@soliscode/components';
import type { ReactElement } from 'react';

import type { ActionModel, ActionRegistry, ActionTarget, MenuModel } from './interpreter.js';

interface ChromeProps {
  onOpenPanel: (panelId: string) => void;
}

export interface MenuBarProps {
  menus: MenuModel[];
  /** The global action catalog; menu items resolve their lowered action through it (ADR-0019). */
  actions: ActionRegistry;
  /** Metadata-declared global `actions[]` (not lowered from a menu) — rendered as a trailing group. */
  globalActions: ActionModel[];
  /** The menu bar's effective label-style (`chrome.menubar.labelStyle`: user setting → app default → framework). */
  labelStyle: LabelStyle;
  /** Invoke an action against the app/global context (openPanel/builtin, or a command modal, ADR-0019 B5a). */
  invoke: (action: ActionModel) => void;
}

const MENU_BAR_STYLE = {
  display: 'flex',
  gap: '16px',
  alignItems: 'center',
  padding: '4px 12px',
  borderBottom: '1px solid var(--sc-color-border)',
  font: '13px/1.5 system-ui, sans-serif',
} as const;

// The catalog buttons are plain <button>s; without explicit colours they take the browser's default
// light `buttonface`, which ignores the theme (a dark-mode "light island"). Paint them from `--sc-*`
// tokens so they follow the active theme in both modes (issue #64).
const CHROME_BUTTON_STYLE = {
  background: 'var(--sc-color-bg-elevated)',
  color: 'var(--sc-color-text)',
  border: '1px solid var(--sc-color-border)',
  borderRadius: '4px',
  padding: '2px 8px',
  font: 'inherit',
  cursor: 'pointer',
} as const;

/** The test/panel-linking hook a lowered menu item carries, mirroring its target (`data-panel`/`data-builtin`). */
function itemData(target: ActionTarget): Record<string, string> {
  if (target.kind === 'openPanel') {
    return { 'data-panel': target.panel };
  }
  // Menu items now lower only to builtin targets (ADR-0022); the openPanel arm stays for
  // menuLocation-placed global actions that target a panel (ADR-0019), which render here too.
  return target.kind === 'builtin' ? { 'data-builtin': target.action } : {};
}

/** Render one action through the shared primitive, invoking it (against the app context) on click. */
function renderAction(
  action: ActionModel,
  labelStyle: LabelStyle,
  invoke: (action: ActionModel) => void
): ReactElement {
  return (
    <LabeledAction
      key={action.id}
      name={action.id}
      size="small"
      labelStyle={labelStyle}
      data={itemData(action.target)}
      action={{
        label: action.label,
        icon: action.icon,
        description: action.description,
        onInvoke: () => {
          invoke(action);
        },
      }}
    />
  );
}

export function MenuBar({
  menus,
  actions,
  globalActions,
  labelStyle,
  invoke,
}: MenuBarProps): ReactElement {
  return (
    <nav className="sc-menubar" aria-label="Application menu" style={MENU_BAR_STYLE}>
      {menus.map((menu) => (
        <div
          key={menu.id}
          className="sc-menu"
          data-menu={menu.id}
          style={{ display: 'flex', gap: '8px', alignItems: 'center' }}
        >
          <span className="sc-menu-title" style={{ fontWeight: 600 }}>
            {menu.title}
          </span>
          {menu.items.map((item, index) => {
            // A separator is a layout entry with no action — render a vertical rule so menu order/grouping
            // survive the lowering (the index keys it: repeats aren't rejected by metadata).
            if (item.actionId === undefined) {
              if (item.type === 'separator') {
                return (
                  <span
                    key={`sep.${String(index)}`}
                    className="sc-menu-sep"
                    role="separator"
                    aria-orientation="vertical"
                    style={{ alignSelf: 'stretch', borderLeft: '1px solid var(--sc-color-border)' }}
                  />
                );
              }
              return null; // unknown item type — render nothing
            }
            const action = actions.get(item.actionId);
            return action ? renderAction(action, labelStyle, invoke) : null;
          })}
        </div>
      ))}
      {globalActions.length > 0 && (
        <div className="sc-menu" data-menu="__actions__" style={{ display: 'flex', gap: '8px' }}>
          {globalActions.map((action) => renderAction(action, labelStyle, invoke))}
        </div>
      )}
    </nav>
  );
}

export interface PanelCatalogProps extends ChromeProps {
  panels: { id: string; title: string }[];
}

const CATALOG_STYLE = {
  flex: '0 0 200px',
  borderRight: '1px solid var(--sc-color-border)',
  overflow: 'auto',
  padding: '8px',
  font: '13px/1.6 system-ui, sans-serif',
} as const;

export function PanelCatalog({ panels, onOpenPanel }: PanelCatalogProps): ReactElement {
  return (
    <aside className="sc-catalog" aria-label="Panel catalog" style={CATALOG_STYLE}>
      <h2
        style={{
          fontSize: '12px',
          textTransform: 'uppercase',
          color: 'var(--sc-color-text-secondary)',
          margin: '0 0 8px',
        }}
      >
        Panels
      </h2>
      <ul style={{ listStyle: 'none', margin: 0, padding: 0 }}>
        {panels.map((panel) => (
          <li key={panel.id} style={{ marginBottom: '4px' }}>
            <button
              type="button"
              className="sc-catalog-item"
              data-panel={panel.id}
              onClick={() => {
                onOpenPanel(panel.id);
              }}
              style={{ ...CHROME_BUTTON_STYLE, width: '100%', textAlign: 'left' }}
            >
              {panel.title}
            </button>
          </li>
        ))}
      </ul>
    </aside>
  );
}
