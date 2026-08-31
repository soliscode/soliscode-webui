import { fireEvent, render, screen } from '@testing-library/react';
import { act } from 'react';
import { describe, expect, it, vi } from 'vitest';

import { SettingsDialog } from './settings-dialog.js';
import { SettingsService } from './settings-service.js';
import type { SettingDeclaration, SettingsStore } from './types.js';

/** The `dark` row's help text — asserted as a tooltip, and asserted NOT to be body text (#160). */
const HELP_DARK = 'Use the dark colour theme everywhere.';
/** An ACTION row's help — a separate component that had its own copy of the old idiom. */
const HELP_ACTION = 'Open the theme editor.';

const DECLS: SettingDeclaration[] = [
  {
    id: 'dark',
    title: 'Dark mode',
    type: 'boolean',
    default: false,
    scopes: ['global'],
    ui: { help: HELP_DARK },
  },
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

  it('renders the Global tab declarations, with Reset disabled while nothing is overridden', () => {
    render(<SettingsDialog service={serviceWith()} appId="demo" />);
    expect(screen.getByText('Dark mode')).toBeInTheDocument();
    expect(screen.getByText('API token')).toBeInTheDocument();
    // The source badge is gone (#160): Reset's enabled state carries the actionable half of what it
    // said — whether THIS scope overrides — and the rest was a label nobody acts on.
    expect(document.querySelector<HTMLButtonElement>('[data-reset="dark"]')?.disabled).toBe(true);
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

  it('commits an edit at the tab scope, enables Reset, and audits the change', async () => {
    const onAction = vi.fn();
    const svc = serviceWith();
    render(<SettingsDialog service={svc} appId="demo" onAction={onAction} />);

    await act(async () => {
      fireEvent.click(screen.getByRole('switch')); // toggle Dark mode on (global)
      await flush();
    });
    expect(svc.accessor({}).get('dark')).toBe(true);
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

  it('keeps Reset fresh when an override with the same effective value is set elsewhere', async () => {
    const svc = serviceWith();
    render(<SettingsDialog service={svc} appId="demo" />);
    await act(async () => {
      fireEvent.click(screen.getByRole('tab', { name: 'App: demo' }));
      await flush();
    });
    const reset = (): HTMLButtonElement | null =>
      document.querySelector<HTMLButtonElement>('[data-reset="blotterRows"]');
    expect(reset()?.disabled).toBe(true); // inherited default (40), nothing overridden here

    // Set an app override to the SAME effective value (40) via another accessor (as another window/row
    // would). useSetting won't fire (effective unchanged), so only the onChange subscription refreshes it.
    await act(async () => {
      await svc.accessor({ appId: 'demo' }).set('blotterRows', 40, 'app');
    });
    // Reset ENABLES even though the effective value never changed — the thing this test exists for.
    // `useSetting` does not fire (the value is identical), so only the onChange subscription can
    // refresh the row, and a stale row would leave Reset dead against a real override.
    expect(reset()?.disabled).toBe(false);
  });
});

describe('settings rows are decluttered (#160)', () => {
  it('Reset and Pin are ICON-ONLY, and keep the accessible name the text carried', () => {
    // The words were on every row, so they were pure repetition — but the accessible name is not
    // decoration, and dropping the text without `aria-label` would have made both controls anonymous
    // to a screen reader. Asserting the name AND the absence of text is what separates the two.
    render(<SettingsDialog service={serviceWith()} appId="demo" />);
    const reset = document.querySelector<HTMLButtonElement>('[data-reset="dark"]');
    expect(reset?.textContent).toBe('');
    expect(reset?.querySelector('svg')).not.toBeNull();
    expect(reset?.getAttribute('aria-label')).toContain('Dark mode');
  });

  it('the description is a hover tip on the label, not a visible line under it', () => {
    render(<SettingsDialog service={serviceWith()} appId="demo" />);
    const label = document.querySelector<HTMLElement>('[data-setting-label="dark"]');
    expect(label?.title).toBe(HELP_DARK);
    // Not a VISIBLE line: the off-screen copy below is deliberately still in the row's textContent,
    // so this asserts the rendered line is gone by measuring what is on screen.
    const helpEl = document.querySelector<HTMLElement>('[data-setting-help="dark"]');
    expect(helpEl?.style.position).toBe('absolute');
    expect(helpEl?.style.clipPath).toBe('inset(50%)');
  });

  it('the description stays in the accessibility tree, not only on hover', () => {
    // `title` is a mouse affordance: not reliably announced, and invisible to keyboard and touch.
    // Dropping the visible line without this would have been a quiet accessibility regression —
    // the review caught it. `aria-describedby` points at an off-screen copy, so the text is
    // reachable while contributing nothing visible.
    render(<SettingsDialog service={serviceWith()} appId="demo" />);
    const label = document.querySelector<HTMLElement>('[data-setting-label="dark"]');
    const describedBy = label?.getAttribute('aria-describedby');
    expect(describedBy).toBe('dark-help');
    expect(document.getElementById(describedBy as string)?.textContent).toBe(HELP_DARK);
  });

  it('an ACTION row uses the same label — no row type left in the old idiom', () => {
    // `ActionRow` is a separate component in the same dialog and kept its second line, so the
    // change looked complete while one row type still rendered help as body text. Removing the
    // shared label from it survives every other test here, which is why this one exists.
    const svc = new SettingsService({});
    svc.register({
      id: 'chrome.themes',
      title: 'Themes',
      type: 'action',
      default: undefined,
      scopes: ['global'],
      ui: { help: HELP_ACTION },
    });
    render(<SettingsDialog service={svc} appId="demo" actions={{ 'chrome.themes': vi.fn() }} />);
    const label = document.querySelector<HTMLElement>('[data-setting-label="chrome.themes"]');
    expect(label?.title).toBe(HELP_ACTION);
    expect(label?.getAttribute('aria-describedby')).toBe('chrome.themes-help');
    const helpEl = document.querySelector<HTMLElement>('[data-setting-help="chrome.themes"]');
    expect(helpEl?.style.position).toBe('absolute'); // off-screen, not a rendered line
  });

  it('adds no description wiring to a row that declares none', () => {
    // The other direction: a dangling `aria-describedby` pointing at nothing is worse than none.
    render(<SettingsDialog service={serviceWith()} appId="demo" />);
    const label = document.querySelector<HTMLElement>('[data-setting-label="token"]');
    expect(label?.getAttribute('aria-describedby')).toBeNull();
    expect(document.querySelector('[data-setting-help="token"]')).toBeNull();
  });

  it('the Pin toggle is icon-only too, and still says what it does', () => {
    // Same rule as Reset, and it needs its own case: the pin renders only when a `pinning` prop is
    // supplied, so a suite that never supplies one cannot see it at all — which is why removing its
    // icon survived every test until this existed.
    const toggle = vi.fn();
    render(
      <SettingsDialog
        service={serviceWith()}
        appId="demo"
        pinning={{ pinnable: () => true, isPinned: () => false, toggle }}
      />
    );
    const pin = document.querySelector<HTMLButtonElement>('[data-pin="dark"]');
    expect(pin?.textContent).toBe('');
    expect(pin?.querySelector('svg')).not.toBeNull();
    expect(pin?.getAttribute('aria-label')).toBe('Pin to the top bar');
    fireEvent.click(pin as HTMLButtonElement);
    expect(toggle).toHaveBeenCalledWith('dark', 'global'); // still wired, not just decorative
  });

  it('shows no source badge in any of its three former forms', async () => {
    const svc = serviceWith();
    render(<SettingsDialog service={svc} appId="demo" />);
    await act(async () => {
      fireEvent.click(screen.getByRole('switch')); // override at this scope — formerly "set here"
      await flush();
    });
    expect(document.querySelector('[data-source]')).toBeNull();
    expect(screen.queryByText('set here')).toBeNull();
    expect(screen.queryByText('default')).toBeNull();
    expect(screen.queryByText(/inherited from/)).toBeNull();
  });
});
