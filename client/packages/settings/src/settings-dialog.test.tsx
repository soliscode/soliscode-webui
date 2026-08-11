import { fireEvent, render, screen } from '@testing-library/react';
import { act } from 'react';
import { describe, expect, it, vi } from 'vitest';

import { SettingsDialog } from './settings-dialog.js';
import { SettingsService } from './settings-service.js';
import type { SettingDeclaration, SettingsStore } from './types.js';

const DECLS: SettingDeclaration[] = [
  { id: 'dark', title: 'Dark mode', type: 'boolean', default: false, scopes: ['global'] },
  {
    id: 'token',
    title: 'API token',
    type: 'string',
    default: '',
    sensitive: true,
    scopes: ['global'],
  },
  { id: 'blotterRows', title: 'Blotter rows', type: 'integer', default: 40, scopes: ['app'] },
];

function serviceWith(store?: SettingsStore): SettingsService {
  const svc = new SettingsService(store ? { store } : {});
  svc.registerAll(DECLS);
  return svc;
}

/** Flush pending microtasks (the optimistic write's async persist + the row's audit/refresh chain). */
const flush = (): Promise<void> => new Promise((resolve) => setTimeout(resolve, 0));

describe('SettingsDialog', () => {
  it('groups rows by ui.group: ungrouped first (no heading), then named groups in insertion order', () => {
    const svc = new SettingsService({});
    svc.registerAll([
      { id: 'plain-a', title: 'A', type: 'boolean', default: false, scopes: ['global'] },
      {
        id: 'chrome.x',
        title: 'X',
        type: 'boolean',
        default: false,
        scopes: ['global'],
        ui: { group: 'Chrome' },
      },
      { id: 'plain-b', title: 'B', type: 'boolean', default: false, scopes: ['global'] },
      {
        id: 'dialog.y',
        title: 'Y',
        type: 'boolean',
        default: false,
        scopes: ['global'],
        ui: { group: 'Dialogs' },
      },
    ]);
    const { container } = render(<SettingsDialog service={svc} appId="app" />);
    const groups = Array.from(container.querySelectorAll('[data-settings-group]')).map(
      (el) => (el as HTMLElement).dataset['settingsGroup']
    );
    expect(groups).toEqual(['', 'Chrome', 'Dialogs']);
    // The ungrouped block renders its rows with NO heading; named groups carry theirs.
    const ungrouped = container.querySelector('[data-settings-group=""]');
    expect(ungrouped?.querySelector('h5')).toBeNull();
    expect(screen.getByRole('heading', { name: 'Chrome' })).toBeInTheDocument();
    expect(screen.getByRole('heading', { name: 'Dialogs' })).toBeInTheDocument();
  });

  it('renders the Global tab declarations with a default source badge', () => {
    render(<SettingsDialog service={serviceWith()} appId="demo" />);
    expect(screen.getByText('Dark mode')).toBeInTheDocument();
    expect(screen.getByText('API token')).toBeInTheDocument();
    // A fresh setting shows its default with a "default" source tag; Reset is disabled (no override).
    expect(screen.getAllByText('default').length).toBeGreaterThan(0);
    // The app-scope declaration lives on the (inactive) App tab, not the Global tab shown initially.
    expect(screen.queryByText('Blotter rows')).toBeNull();
  });

  it('omits hidden declarations (e.g. the framework theme.* settings) from the dialog (#89)', () => {
    const svc = new SettingsService({});
    svc.registerAll([
      { id: 'dark', title: 'Dark mode', type: 'boolean', default: false, scopes: ['global'] },
      {
        id: 'theme.color',
        title: 'Color theme',
        type: 'string',
        default: 'theme.light',
        scopes: ['global'],
        ui: { hidden: true },
      },
    ]);
    render(<SettingsDialog service={svc} appId="demo" />);
    // The visible setting renders; the hidden one persists + cascades but is not shown as a row (its UI is
    // the theme switcher, not a raw string input).
    expect(screen.getByText('Dark mode')).toBeInTheDocument();
    expect(screen.queryByText('Color theme')).toBeNull();
  });

  it('commits an edit at the tab scope, shows "set here", enables Reset, and audits the change', async () => {
    const onAction = vi.fn();
    const svc = serviceWith();
    render(<SettingsDialog service={svc} appId="demo" onAction={onAction} />);

    await act(async () => {
      fireEvent.click(screen.getByRole('switch')); // toggle Dark mode on (global)
      await flush();
    });
    expect(svc.accessor({}).get('dark')).toBe(true);
    expect(await screen.findByText('set here')).toBeInTheDocument();
    const resetDark = document.querySelector<HTMLButtonElement>('[data-reset="dark"]');
    expect(resetDark?.disabled).toBe(false);
    expect(onAction).toHaveBeenCalledWith('setting.change', {
      id: 'dark',
      scope: 'global',
      value: true,
    });
  });

  it('redacts a sensitive value in the audit event', async () => {
    const onAction = vi.fn();
    render(<SettingsDialog service={serviceWith()} appId="demo" onAction={onAction} />);
    const tokenRow = document.querySelector('[data-setting-row="token"]');
    const input = tokenRow?.querySelector('input');
    await act(async () => {
      fireEvent.change(input as HTMLInputElement, { target: { value: 'sk-secret' } });
      await flush();
    });
    expect(onAction).toHaveBeenCalledWith('setting.change', {
      id: 'token',
      scope: 'global',
      value: '[redacted]',
    });
  });

  it('reset-to-inherited clears the override and falls back to the default', async () => {
    const svc = serviceWith();
    render(<SettingsDialog service={svc} appId="demo" />);
    await act(async () => {
      fireEvent.click(screen.getByRole('switch'));
      await flush();
    });
    expect(svc.accessor({}).get('dark')).toBe(true);
    await act(async () => {
      fireEvent.click(document.querySelector('[data-reset="dark"]') as HTMLButtonElement);
      await flush();
    });
    expect(svc.accessor({}).get('dark')).toBe(false); // back to default
  });

  it('surfaces a persistence rejection inline', async () => {
    const store: SettingsStore = {
      load: () => Promise.resolve([]),
      save: () => Promise.reject(new Error('ws down')),
      remove: () => Promise.resolve(),
    };
    render(<SettingsDialog service={serviceWith(store)} appId="demo" />);
    await act(async () => {
      fireEvent.click(screen.getByRole('switch'));
      await flush();
    });
    expect(await screen.findByText('ws down')).toBeInTheDocument();
  });

  it('shows the app-scope declarations on the App tab', async () => {
    render(<SettingsDialog service={serviceWith()} appId="demo" />);
    await act(async () => {
      fireEvent.click(screen.getByRole('tab', { name: 'App: demo' }));
      await flush();
    });
    expect(await screen.findByText('Blotter rows')).toBeInTheDocument();
  });

  it('keeps the source badge + reset fresh when an override with the same effective value is set elsewhere', async () => {
    const svc = serviceWith();
    render(<SettingsDialog service={svc} appId="demo" />);
    await act(async () => {
      fireEvent.click(screen.getByRole('tab', { name: 'App: demo' }));
      await flush();
    });
    const row = (): Element | null => document.querySelector('[data-setting-row="blotterRows"]');
    expect(row()?.querySelector('[data-source="default"]')).not.toBeNull(); // inherited default (40)

    // Set an app override to the SAME effective value (40) via another accessor (as another window/row
    // would). useSetting won't fire (effective unchanged), so only the onChange subscription refreshes it.
    await act(async () => {
      await svc.accessor({ appId: 'demo' }).set('blotterRows', 40, 'app');
    });
    expect(row()?.querySelector('[data-source="app"]')).not.toBeNull(); // now "set here"
    expect(document.querySelector<HTMLButtonElement>('[data-reset="blotterRows"]')?.disabled).toBe(
      false
    );
  });
});
