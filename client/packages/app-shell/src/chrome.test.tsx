import { act, fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { SettingsService } from '@soliscode/settings';

import { MenuBar } from './chrome.js';
import { ActionRegistry, type ActionModel, type MenuItem, type MenuModel } from './interpreter.js';

const openPrices: ActionModel = {
  id: 'legacy-menu:menu.main:0',
  label: 'Prices',
  target: { kind: 'openPanel', panel: 'panel.prices' },
};
const bell: ActionModel = {
  id: 'legacy-menu:menu.main:1',
  label: 'Notifications',
  icon: 'bell',
  target: { kind: 'builtin', action: 'notifications' },
};

function registry(...actions: ActionModel[]): ActionRegistry {
  const reg = new ActionRegistry();
  for (const action of actions) {
    // Menu-lowered actions live at the internal `menu` scope; a global metadata action at `global`.
    // `get(id)` resolves both (their id namespaces are disjoint).
    reg.register(
      action.id.startsWith('legacy-menu:') ? { kind: 'menu' } : { kind: 'global' },
      action
    );
  }
  return reg;
}
const menu = (items: MenuItem[]): MenuModel[] => [{ id: 'menu.main', title: 'Main', items }];

describe('MenuBar', () => {
  it('renders an openPanel-target action item (menuLocation path, ADR-0019) and dispatches on click', () => {
    const invoke = vi.fn();
    render(
      <MenuBar
        menus={menu([{ type: 'action', actionId: openPrices.id }])}
        actions={registry(openPrices)}
        globalActions={[]}
        labelStyle="both"
        invoke={invoke}
      />
    );
    const button = screen.getByRole('button', { name: 'Prices' });
    expect(button).toHaveAttribute('data-panel', 'panel.prices');
    fireEvent.click(button);
    expect(invoke).toHaveBeenCalledWith(
      expect.objectContaining({ target: { kind: 'openPanel', panel: 'panel.prices' } })
    );
  });

  it('renders a lowered builtin item with its data-builtin hook and dispatches on click (issue #50)', () => {
    const invoke = vi.fn();
    render(
      <MenuBar
        menus={menu([{ type: 'builtin', actionId: bell.id }])}
        actions={registry(bell)}
        globalActions={[]}
        labelStyle="both"
        invoke={invoke}
      />
    );
    const button = screen.getByRole('button', { name: 'Notifications' });
    expect(button).toHaveAttribute('data-builtin', 'notifications');
    fireEvent.click(button);
    expect(invoke).toHaveBeenCalledWith(
      expect.objectContaining({ target: { kind: 'builtin', action: 'notifications' } })
    );
  });

  it('renders a separator as a role=separator divider so menu layout survives the lowering', () => {
    render(
      <MenuBar
        menus={menu([{ type: 'separator' }, { type: 'action', actionId: openPrices.id }])}
        actions={registry(openPrices)}
        globalActions={[]}
        labelStyle="both"
        invoke={vi.fn()}
      />
    );
    expect(screen.getByRole('separator')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Prices' })).toBeInTheDocument();
  });

  it('renders nothing for a menu item whose action is missing from the registry (defensive)', () => {
    render(
      <MenuBar
        menus={menu([{ type: 'action', actionId: 'legacy-menu:menu.main:9' }])}
        actions={registry()}
        globalActions={[]}
        labelStyle="both"
        invoke={vi.fn()}
      />
    );
    expect(screen.queryByRole('button')).toBeNull();
  });

  it('renders metadata global actions as a trailing group and honours the label-style (icon-only)', () => {
    const invoke = vi.fn();
    const openBlotter: ActionModel = {
      id: 'open-blotter',
      label: 'Blotter',
      icon: 'table',
      target: { kind: 'openPanel', panel: 'panel.blotter' },
    };
    render(
      <MenuBar
        menus={[]}
        actions={registry(openBlotter)}
        globalActions={[openBlotter]}
        labelStyle="icon"
        invoke={invoke}
      />
    );
    const button = screen.getByRole('button', { name: 'Blotter' }); // accessible name from aria-label
    expect(button).toHaveAttribute('data-label-style', 'icon');
    expect(button.textContent).toBe(''); // icon-only: no visible text
    fireEvent.click(button);
    expect(invoke).toHaveBeenCalledWith(
      expect.objectContaining({ target: { kind: 'openPanel', panel: 'panel.blotter' } })
    );
  });

  it('renders NOTHING when there are no menus and no global actions (#110 — the demo topbar)', () => {
    const { container } = render(
      <MenuBar
        menus={[]}
        actions={new ActionRegistry()}
        globalActions={[]}
        labelStyle="both"
        invoke={() => undefined}
      />
    );
    expect(container.firstChild).toBeNull();
  });
});

describe('MenuBar — a global settings-backed toggle (ADR-0029 §2, #148 slice 1a)', () => {
  const darkMode: ActionModel = {
    id: 'dark',
    label: 'Dark mode',
    control: 'toggle',
    icons: { on: 'eye', off: 'eye-off' },
    target: { kind: 'setting', setting: 'app.darkMode', scope: 'app' },
  };

  function service(): SettingsService {
    const svc = new SettingsService();
    svc.register({
      id: 'app.darkMode',
      title: 'Dark mode',
      type: 'boolean',
      default: false,
      scopes: ['global', 'app'],
    });
    return svc;
  }

  const renderBar = (svc?: SettingsService) =>
    render(
      <MenuBar
        menus={[]}
        actions={registry(darkMode)}
        globalActions={[darkMode]}
        labelStyle="both"
        invoke={() => undefined}
        {...(svc ? { settingsService: svc, appId: 'a' } : {})}
      />
    );

  it('reflects the setting, and follows it when it changes', async () => {
    // The menu bar had no settings access at all until this slice, so a global toggle rendered
    // permanently off while still writing on click — a control that is half wired is harder to
    // notice than one that is missing.
    const svc = service();
    renderBar(svc);
    expect(screen.getByRole('button', { pressed: false, name: 'Dark mode' })).toBeInTheDocument();
    await act(async () => {
      await svc.accessor({ appId: 'a' }).set('app.darkMode', true, 'app');
    });
    expect(screen.getByRole('button', { pressed: true, name: 'Dark mode' })).toBeInTheDocument();
  });

  it('renders off rather than throwing when no service is supplied', () => {
    // The prop is optional (detached dialog windows mount a bar with no service), so the degraded
    // path has to be a rendered control, not a crash.
    renderBar();
    expect(screen.getByRole('button', { pressed: false, name: 'Dark mode' })).toBeInTheDocument();
  });
});
