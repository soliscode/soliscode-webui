import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { MenuBar } from './chrome.js';
import type { MenuItem, MenuModel } from './interpreter.js';

const menus = (items: MenuItem[]): MenuModel[] => [{ id: 'menu.main', title: 'Main', items }];

describe('MenuBar', () => {
  it('renders open-panel items labelled by their panel title and opens them on click', () => {
    const onOpenPanel = vi.fn();
    render(
      <MenuBar
        menus={menus([{ type: 'open-panel', panel: 'panel.prices' }])}
        panelTitle={(id) => (id === 'panel.prices' ? 'Prices' : id)}
        onOpenPanel={onOpenPanel}
      />
    );
    const button = screen.getByRole('button', { name: 'Prices' });
    expect(button).toHaveAttribute('data-panel', 'panel.prices');
    fireEvent.click(button);
    expect(onOpenPanel).toHaveBeenCalledWith('panel.prices');
  });

  it('renders a builtin item via resolveBuiltin and runs its handler on click (issue #50)', () => {
    const onSelect = vi.fn();
    render(
      <MenuBar
        menus={menus([{ type: 'builtin', action: 'notifications' }])}
        panelTitle={(id) => id}
        onOpenPanel={vi.fn()}
        resolveBuiltin={(action) =>
          action === 'notifications' ? { label: 'Notifications', onSelect } : undefined
        }
      />
    );
    const button = screen.getByRole('button', { name: 'Notifications' });
    expect(button).toHaveAttribute('data-builtin', 'notifications');
    fireEvent.click(button);
    expect(onSelect).toHaveBeenCalledTimes(1);
  });

  it('skips a builtin action the shell does not resolve (e.g. settings, reserved for #23)', () => {
    render(
      <MenuBar
        menus={menus([
          { type: 'builtin', action: 'settings' },
          { type: 'builtin', action: 'notifications' },
        ])}
        panelTitle={(id) => id}
        onOpenPanel={vi.fn()}
        resolveBuiltin={(action) =>
          action === 'notifications' ? { label: 'Notifications', onSelect: vi.fn() } : undefined
        }
      />
    );
    // Only the resolved builtin renders; the unresolved one (settings) is dropped, not shown broken.
    expect(screen.getAllByRole('button')).toHaveLength(1);
    expect(screen.getByRole('button', { name: 'Notifications' })).toBeInTheDocument();
  });

  it('skips builtin items entirely when no resolveBuiltin is provided', () => {
    render(
      <MenuBar
        menus={menus([{ type: 'builtin', action: 'notifications' }])}
        panelTitle={(id) => id}
        onOpenPanel={vi.fn()}
      />
    );
    expect(screen.queryByRole('button')).toBeNull();
  });
});
