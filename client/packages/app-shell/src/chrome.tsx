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

/**
 * Resolves a metadata `type: 'builtin'` menu action (e.g. `notifications`, `settings`) to a display label
 * + click handler — the shell owns which builtins are supported. Returns undefined for an action the shell
 * doesn't (yet) handle, so that item is simply not rendered (issue #50; `settings` reserved for #23).
 */
export type ResolveBuiltin = (
  action: string
) => { label: string; onSelect: () => void } | undefined;

export interface MenuBarProps extends ChromeProps {
  menus: MenuModel[];
  /** Resolves a panel id to its display title (menu items reference a panel, not a label). */
  panelTitle: (panelId: string) => string;
  /** Resolves a `builtin` menu action to a label + handler; unresolved actions are skipped. */
  resolveBuiltin?: ResolveBuiltin;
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

export function MenuBar({
  menus,
  panelTitle,
  onOpenPanel,
  resolveBuiltin,
}: MenuBarProps): ReactElement {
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
          {menu.items.map((item, index) => {
            // The index disambiguates the key: metadata isn't rejected for repeating a panel/action in one
            // menu, so keying by panel/action alone could collide (Codex review).
            // An `open-panel` item opens its referenced panel, labelled by that panel's title.
            if (item.type === 'open-panel' && item.panel !== undefined) {
              const panelId = item.panel;
              return (
                <button
                  key={`open-panel.${panelId}.${String(index)}`}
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
            }
            // A `builtin` item invokes a shell action (e.g. a notifications bell). The shell resolves the
            // supported ones to a label + handler; an unresolved action is skipped (e.g. settings, #23).
            if (item.type === 'builtin' && item.action !== undefined) {
              const builtin = resolveBuiltin?.(item.action);
              if (!builtin) {
                return null;
              }
              return (
                <button
                  key={`builtin.${item.action}.${String(index)}`}
                  type="button"
                  className="sc-menu-item"
                  data-builtin={item.action}
                  style={CHROME_BUTTON_STYLE}
                  onClick={builtin.onSelect}
                >
                  {builtin.label}
                </button>
              );
            }
            return null; // unknown item type / missing target — render nothing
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
