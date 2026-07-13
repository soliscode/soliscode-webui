/**
 * The shell chrome: the menu bar built from the metadata menus and the panel catalog listing every
 * panel. Both are pure React (low rate) — they render structure and emit an "open this panel" intent;
 * the panel that opens hosts the data plane outside React (doc 05). Buttons carry `data-panel` so the
 * host's menu/catalog wiring is addressable in tests and by panel-linking later.
 */
import type { ReactElement } from 'react';

import type { MenuModel } from './interpreter.js';

interface ChromeProps {
  onOpenPanel: (panelId: string) => void;
}

export interface MenuBarProps extends ChromeProps {
  menus: MenuModel[];
  /** Resolves a panel id to its display title (menu items reference a panel, not a label). */
  panelTitle: (panelId: string) => string;
}

const MENU_BAR_STYLE = {
  display: 'flex',
  gap: '16px',
  alignItems: 'center',
  padding: '4px 12px',
  borderBottom: '1px solid var(--sc-color-border)',
  font: '13px/1.5 system-ui, sans-serif',
} as const;

// The menu/catalog buttons are plain <button>s; without explicit colours they take the browser's default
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

export function MenuBar({ menus, panelTitle, onOpenPanel }: MenuBarProps): ReactElement {
  return (
    <nav className="sc-menubar" aria-label="Application menu" style={MENU_BAR_STYLE}>
      {menus.map((menu) => (
        <div
          key={menu.id}
          className="sc-menu"
          data-menu={menu.id}
          style={{ display: 'flex', gap: '8px' }}
        >
          <span className="sc-menu-title" style={{ fontWeight: 600 }}>
            {menu.title}
          </span>
          {menu.items
            .filter((item) => item.type === 'open-panel' && item.panel !== undefined)
            .map((item) => {
              const panelId = item.panel as string;
              return (
                <button
                  key={panelId}
                  type="button"
                  className="sc-menu-item"
                  data-panel={panelId}
                  style={CHROME_BUTTON_STYLE}
                  onClick={() => {
                    onOpenPanel(panelId);
                  }}
                >
                  {panelTitle(panelId)}
                </button>
              );
            })}
        </div>
      ))}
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
