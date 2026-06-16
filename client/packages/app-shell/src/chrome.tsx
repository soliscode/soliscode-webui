/**
 * The shell chrome: the menu bar built from the metadata menus and the view catalog listing every
 * view. Both are pure React (low rate) — they render structure and emit an "open this view" intent;
 * the panel that opens hosts the data plane outside React (doc 05). Buttons carry `data-view` so the
 * host's menu/catalog wiring is addressable in tests and by panel-linking later.
 */
import type { ReactElement } from 'react';

import type { MenuModel, ViewModel } from './interpreter.js';

interface ChromeProps {
  onOpenView: (viewId: string) => void;
}

export interface MenuBarProps extends ChromeProps {
  menus: MenuModel[];
  /** Resolves a view id to its display title (menu items reference a view, not a label). */
  viewTitle: (viewId: string) => string;
}

const MENU_BAR_STYLE = {
  display: 'flex',
  gap: '16px',
  alignItems: 'center',
  padding: '4px 12px',
  borderBottom: '1px solid #ccc',
  font: '13px/1.5 system-ui, sans-serif',
} as const;

export function MenuBar({ menus, viewTitle, onOpenView }: MenuBarProps): ReactElement {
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
            .filter((item) => item.type === 'open-view' && item.view !== undefined)
            .map((item) => {
              const viewId = item.view as string;
              return (
                <button
                  key={viewId}
                  type="button"
                  className="sc-menu-item"
                  data-view={viewId}
                  onClick={() => {
                    onOpenView(viewId);
                  }}
                >
                  {viewTitle(viewId)}
                </button>
              );
            })}
        </div>
      ))}
    </nav>
  );
}

export interface ViewCatalogProps extends ChromeProps {
  views: ViewModel[];
}

const CATALOG_STYLE = {
  flex: '0 0 200px',
  borderRight: '1px solid #ccc',
  overflow: 'auto',
  padding: '8px',
  font: '13px/1.6 system-ui, sans-serif',
} as const;

export function ViewCatalog({ views, onOpenView }: ViewCatalogProps): ReactElement {
  return (
    <aside className="sc-catalog" aria-label="View catalog" style={CATALOG_STYLE}>
      <h2
        style={{ fontSize: '12px', textTransform: 'uppercase', color: '#666', margin: '0 0 8px' }}
      >
        Views
      </h2>
      <ul style={{ listStyle: 'none', margin: 0, padding: 0 }}>
        {views.map((view) => (
          <li key={view.id} style={{ marginBottom: '4px' }}>
            <button
              type="button"
              className="sc-catalog-item"
              data-view={view.id}
              onClick={() => {
                onOpenView(view.id);
              }}
              style={{ width: '100%', textAlign: 'left', cursor: 'pointer' }}
            >
              {view.title}
            </button>
          </li>
        ))}
      </ul>
    </aside>
  );
}
