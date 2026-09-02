import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';
import type { Scope, SettingsAccessor } from '@soliscode/settings';

import { SettingsService } from '@soliscode/settings';

import { DialogHost, type DialogService, type DialogWindowOpener } from './dialog-host.js';
import { parseAppModel } from './interpreter.js';

/** A fake accessor: in-memory values + watches; `set` records the scope it was written at. */
function fakeAccessor(initial: Record<string, unknown> = {}): {
  accessor: SettingsAccessor;
  writes: { id: string; value: unknown; scope: Scope }[];
} {
  const values = new Map(Object.entries(initial));
  const watches = new Map<string, Set<(v: unknown) => void>>();
  const writes: { id: string; value: unknown; scope: Scope }[] = [];
  const accessor = {
    get: (id: string) => values.get(id),
    set: (id: string, value: unknown, scope: Scope) => {
      values.set(id, value);
      writes.push({ id, value, scope });
      for (const cb of watches.get(id) ?? []) {
        cb(value);
      }
      return Promise.resolve();
    },
    reset: () => Promise.resolve(),
    watch: (id: string, cb: (v: unknown) => void) => {
      const set = watches.get(id) ?? new Set();
      watches.set(id, set);
      set.add(cb);
      return () => set.delete(cb);
    },
  } as unknown as SettingsAccessor;
  return { accessor, writes };
}

/** Content with local state, to prove re-presentation preserves the subtree. */
function StatefulBody({ label }: { label: string }): React.ReactElement {
  const [count, setCount] = useState(0);
  return (
    <button
      type="button"
      onClick={() => {
        setCount((n) => n + 1);
      }}
    >
      {label}:{count}
    </button>
  );
}

const HOSTED = ['floating', 'drawer-right', 'drawer-left'] as const;
const OPTIONS = {
  'dialog.sc-settings': { options: [...HOSTED], default: 'floating' },
  'dialog.sc-themes': { options: [...HOSTED], default: 'floating' },
  'dialog.sc-panel-catalog': { options: [...HOSTED], default: 'drawer-right' },
};

function hostWithAccessor() {
  const { accessor } = fakeAccessor({ 'dialog.sc-themes.presentation': 'drawer-left' });
  const serviceRef: { current: DialogService | null } = { current: null };
  render(
    <DialogHost
      accessor={accessor}
      presentationOptions={
        OPTIONS as Record<
          string,
          {
            options: ('floating' | 'drawer-right' | 'drawer-left' | 'window')[];
            default: 'floating' | 'drawer-right' | 'drawer-left' | 'window';
          }
        >
      }
      content={{
        'dialog.sc-settings': () => <StatefulBody label="settings" />,
        'dialog.sc-themes': () => <StatefulBody label="themes" />,
      }}
      serviceRef={serviceRef}
    >
      <div>app</div>
    </DialogHost>
  );
  return { serviceRef, accessor };
}

function host(initial: Record<string, unknown> = {}) {
  const { accessor, writes } = fakeAccessor(initial);
  const serviceRef: { current: DialogService | null } = { current: null };
  const onPresentAs = vi.fn();
  render(
    <DialogHost
      accessor={accessor}
      presentationOptions={
        OPTIONS as Record<
          string,
          {
            options: ('floating' | 'drawer-right' | 'drawer-left' | 'window')[];
            default: 'floating' | 'drawer-right' | 'drawer-left' | 'window';
          }
        >
      }
      content={{
        'dialog.sc-settings': () => <StatefulBody label="settings" />,
        'dialog.sc-themes': () => <StatefulBody label="themes" />,
      }}
      serviceRef={serviceRef}
      onPresentAs={onPresentAs}
    >
      <div>app</div>
    </DialogHost>
  );
  return { serviceRef, writes, onPresentAs };
}

describe('DialogHost (ADR-0022)', () => {
  it('opens floating by default (framework resolution) and unmounts content on close', async () => {
    const { serviceRef } = host();
    serviceRef.current?.open('dialog.sc-settings');
    const body = await screen.findByText('settings:0');
    expect(body).toBeInTheDocument();
    expect(document.querySelector('.ant-modal')).not.toBeNull(); // floating = Modal

    serviceRef.current?.close('dialog.sc-settings');
    await waitFor(() => {
      expect(screen.queryByText(/settings:/)).toBeNull(); // content UNMOUNTS on close
    });
  });

  it('resolves a stored drawer choice and renders a maskless Drawer on that side', async () => {
    const { serviceRef } = host({ 'dialog.sc-settings.presentation': 'drawer-left' });
    serviceRef.current?.open('dialog.sc-settings');
    await screen.findByText('settings:0');
    const drawer = document.querySelector('.ant-drawer');
    expect(drawer?.className).toContain('ant-drawer-left');
    expect(document.querySelector('.ant-drawer-mask')).toBeNull(); // working surface: no mask
  });

  it('present-as switch writes the setting at app scope, re-presents, and PRESERVES content state', async () => {
    const { serviceRef, writes, onPresentAs } = host();
    serviceRef.current?.open('dialog.sc-settings');
    const counter = await screen.findByText('settings:0');
    fireEvent.click(counter);
    fireEvent.click(screen.getByText('settings:1')); // state = 2
    expect(document.querySelector('.ant-modal')).not.toBeNull();

    fireEvent.click(document.querySelector('[data-present-as="drawer-right"]') as Element);
    await waitFor(() => {
      expect(document.querySelector('.ant-drawer-right')).not.toBeNull();
    });
    expect(writes).toEqual([
      { id: 'dialog.sc-settings.presentation', value: 'drawer-right', scope: 'app' },
    ]);
    expect(onPresentAs).toHaveBeenCalledWith('dialog.sc-settings', 'drawer-right');
    // The stateful subtree survived the Modal → Drawer reparent (no remount).
    expect(screen.getByText('settings:2')).toBeInTheDocument();
  });

  it('enforces slot exclusivity: a second floating closes the first; opposite drawers coexist', async () => {
    const { serviceRef } = host({ 'dialog.sc-themes.presentation': 'drawer-left' });
    serviceRef.current?.open('dialog.sc-settings'); // floating
    await screen.findByText('settings:0');
    serviceRef.current?.open('dialog.sc-themes'); // drawer-left: different slot → coexists
    await screen.findByText('themes:0');
    expect(screen.getByText('settings:0')).toBeInTheDocument();

    serviceRef.current?.close('dialog.sc-themes');
    serviceRef.current?.open('dialog.sc-panel-catalog'); // no content registered → warn, no render
    // (still open: settings)
    expect(screen.getByText('settings:0')).toBeInTheDocument();
  });

  it('resolves via a REAL SettingsService: declaration default wins, app-scope write round-trips', async () => {
    // The fake accessor returns undefined pre-write; the real one returns the emitted declaration
    // default — this pins the production path (and that the app-scope write is legal).
    const svc = new SettingsService({});
    svc.setMetadataDeclarations(
      parseAppModel(JSON.stringify({ app: { id: 'a' }, metadataVersion: '1.1' })).settings
    );
    const accessor = svc.accessor({ appId: 'a' });
    const serviceRef: { current: DialogService | null } = { current: null };
    render(
      <DialogHost
        accessor={accessor}
        presentationOptions={{
          // The catalog's emitted declaration (hidden while unhosted, but still resolvable): its
          // framework default is drawer-right — the declaration default must win over options[0].
          'dialog.sc-panel-catalog': {
            options: ['floating', 'drawer-right', 'drawer-left'],
            default: 'drawer-right',
          },
        }}
        content={{ 'dialog.sc-panel-catalog': () => <StatefulBody label="catalog" /> }}
        serviceRef={serviceRef}
      >
        <div>app</div>
      </DialogHost>
    );
    serviceRef.current?.open('dialog.sc-panel-catalog');
    await screen.findByText('catalog:0');
    expect(document.querySelector('.ant-drawer-right')).not.toBeNull(); // default, not options[0]

    fireEvent.click(document.querySelector('[data-present-as="floating"]') as Element);
    await waitFor(() => {
      expect(document.querySelector('.ant-modal')).not.toBeNull();
    });
    // The write landed in the real service at app scope (no unhandled rejection).
    expect(accessor.get('dialog.sc-panel-catalog.presentation')).toBe('floating');
  });

  it('a present-as switch that collides with an open floating closes the incumbent (slot invariant)', async () => {
    const { serviceRef } = host({ 'dialog.sc-themes.presentation': 'drawer-left' });
    serviceRef.current?.open('dialog.sc-settings'); // floating
    await screen.findByText('settings:0');
    serviceRef.current?.open('dialog.sc-themes'); // drawer-left coexists
    await screen.findByText('themes:0');

    // Switch themes → floating: the slot is occupied by settings; last-wins displaces it.
    fireEvent.click(
      document
        .querySelector('[data-dialog-body="dialog.sc-themes"]')
        ?.closest('.ant-drawer')
        ?.querySelector('[data-present-as="floating"]') as Element
    );
    await waitFor(() => {
      expect(screen.queryByText(/settings:/)).toBeNull(); // incumbent closed + unmounted
    });
    expect(screen.getByText('themes:0')).toBeInTheDocument();
    expect(document.querySelectorAll('.ant-modal').length).toBe(1); // exactly one floating
  });

  it('mirror order: switching the EARLIER-opened dialog into a collision displaces the later one', async () => {
    const { serviceRef } = host({ 'dialog.sc-themes.presentation': 'drawer-left' });
    serviceRef.current?.open('dialog.sc-themes'); // opened FIRST
    await screen.findByText('themes:0');
    serviceRef.current?.open('dialog.sc-settings'); // floating, opened second
    await screen.findByText('settings:0');

    // Switch THEMES → floating: the switched dialog must win even though it was opened earlier —
    // last-wins is by ACTIVATION (the switch), not open order.
    fireEvent.click(
      document
        .querySelector('[data-dialog-body="dialog.sc-themes"]')
        ?.closest('.ant-drawer')
        ?.querySelector('[data-present-as="floating"]') as Element
    );
    await waitFor(() => {
      expect(screen.queryByText(/settings:/)).toBeNull(); // the INCUMBENT closed
    });
    expect(screen.getByText('themes:0')).toBeInTheDocument(); // the switched dialog survived
    expect(document.querySelectorAll('.ant-modal').length).toBe(1);
  });

  it('close restores focus to the invoking control, post-commit, for BOTH presentations', async () => {
    const { serviceRef } = host({ 'dialog.sc-themes.presentation': 'drawer-right' });
    const opener = document.createElement('button');
    opener.textContent = 'opener';
    document.body.appendChild(opener);
    try {
      for (const id of ['dialog.sc-settings', 'dialog.sc-themes']) {
        opener.focus();
        serviceRef.current?.open(id);
        await screen.findByText(/(settings|themes):0/);
        serviceRef.current?.close(id);
        // Post-commit restore: the surface (and any focus lock) is gone before the focus lands, so
        // rc-dialog's focusin bounce cannot steal it back.
        await waitFor(() => {
          expect(document.activeElement).toBe(opener);
        });
      }
    } finally {
      opener.remove();
    }
  });

  it('displacement does NOT steal focus to the displaced dialog opener', async () => {
    const { serviceRef } = host({ 'dialog.sc-themes.presentation': 'drawer-left' });
    const settingsOpener = document.createElement('button');
    document.body.appendChild(settingsOpener);
    try {
      settingsOpener.focus();
      serviceRef.current?.open('dialog.sc-settings'); // floating, opener = settingsOpener
      await screen.findByText('settings:0');
      serviceRef.current?.open('dialog.sc-themes');
      await screen.findByText('themes:0');

      // Put focus where a real user's would be: on the switcher button being clicked (jsdom's
      // fireEvent.click does not move focus by itself, and rc-dialog's autofocus is inert here).
      const switcher = document
        .querySelector('[data-dialog-body="dialog.sc-themes"]')
        ?.closest('.ant-drawer')
        ?.querySelector('[data-present-as="floating"]') as HTMLElement;
      switcher.focus();
      fireEvent.click(switcher);
      await waitFor(() => {
        expect(screen.queryByText(/settings:/)).toBeNull();
      });
      // The displaced dialog's opener must NOT grab focus away from the surviving themes dialog —
      // displacement takes the no-restore close path.
      expect(document.activeElement).not.toBe(settingsOpener);
    } finally {
      settingsOpener.remove();
    }
  });

  it('an EXTERNAL presentation write (settings surface) displaces without stranding: open() revives', async () => {
    const { serviceRef, accessor } = hostWithAccessor();
    serviceRef.current?.open('dialog.sc-settings'); // floating
    await screen.findByText('settings:0');
    serviceRef.current?.open('dialog.sc-themes'); // floating too? no — force via external write below
    await screen.findByText('themes:0');

    // External write (not the switcher): themes → floating collides with the open settings dialog.
    // Last-wins by openIds order hides SETTINGS behind the render filter (stale entry remains).
    await accessor.set('dialog.sc-themes.presentation', 'floating', 'app');
    await waitFor(() => {
      expect(screen.queryByText(/settings:/)).toBeNull();
    });
    expect(serviceRef.current?.isOpen('dialog.sc-settings')).toBe(true); // stale, by design

    // open() must REACTIVATE the stale id — reorder it to most-recent, displace themes — not no-op.
    serviceRef.current?.open('dialog.sc-settings');
    await screen.findByText('settings:0');
    await waitFor(() => {
      expect(screen.queryByText(/themes:/)).toBeNull();
    });
    expect(document.querySelectorAll('.ant-modal').length).toBe(1);
  });

  it('warns and no-ops on an unknown dialog id', () => {
    const warns = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    try {
      const { serviceRef } = host();
      serviceRef.current?.open('dialog.sc-mystery');
      expect(warns).toHaveBeenCalledWith(expect.stringContaining('dialog.sc-mystery'));
      expect(document.querySelector('.ant-modal')).toBeNull();
    } finally {
      warns.mockRestore();
    }
  });
});

describe('DialogHost window presentation (ADR-0022 slice 4)', () => {
  const ALL4 = ['floating', 'drawer-right', 'drawer-left', 'window'] as const;

  function windowHost(opts: {
    openResult?: 'opened' | 'blocked';
    stored?: Record<string, unknown>;
  }) {
    const { accessor, writes } = fakeAccessor(opts.stored ?? {});
    const serviceRef: { current: DialogService | null } = { current: null };
    // Standalone mocks (not object methods) so assertions never trip unbound-method.
    const openMock = vi.fn<(id: string) => 'opened' | 'blocked'>(() => opts.openResult ?? 'opened');
    const closeMock = vi.fn<(id: string) => void>();
    const opener: DialogWindowOpener = {
      open: (id) => openMock(id),
      close: (id) => {
        closeMock(id);
      },
    };
    const onWindowBlocked = vi.fn();
    render(
      <DialogHost
        accessor={accessor}
        presentationOptions={{
          'dialog.sc-settings': { options: [...ALL4], default: 'floating' },
          'dialog.sc-themes': { options: [...ALL4], default: 'floating' },
        }}
        content={{
          'dialog.sc-settings': () => <StatefulBody label="settings" />,
          'dialog.sc-themes': () => <StatefulBody label="themes" />,
        }}
        serviceRef={serviceRef}
        windowOpener={opener}
        onWindowBlocked={onWindowBlocked}
      >
        <div>app</div>
      </DialogHost>
    );
    return { serviceRef, openMock, closeMock, onWindowBlocked, writes };
  }

  it('drives the opener seam and renders NO in-page surface or content', () => {
    const { serviceRef, openMock } = windowHost({
      stored: { 'dialog.sc-settings.presentation': 'window' },
    });
    act(() => {
      serviceRef.current?.open('dialog.sc-settings');
    });
    expect(openMock).toHaveBeenCalledWith('dialog.sc-settings');
    expect(document.querySelector('.ant-modal')).toBeNull();
    expect(document.querySelector('.ant-drawer')).toBeNull();
    expect(screen.queryByText(/settings:/)).toBeNull(); // content lives in the DETACHED window
    expect(serviceRef.current?.isOpen('dialog.sc-settings')).toBe(true);
  });

  it('repeat open() re-drives the opener (named-target reuse is the focus path)', () => {
    const { serviceRef, openMock } = windowHost({
      stored: { 'dialog.sc-settings.presentation': 'window' },
    });
    act(() => {
      serviceRef.current?.open('dialog.sc-settings');
    });
    act(() => {
      serviceRef.current?.open('dialog.sc-settings');
    });
    expect(openMock).toHaveBeenCalledTimes(2);
  });

  it('window dialogs occupy PER-ID slots: a detached dialog and a floating one coexist', async () => {
    const { serviceRef, closeMock } = windowHost({
      stored: { 'dialog.sc-settings.presentation': 'window' },
    });
    act(() => {
      serviceRef.current?.open('dialog.sc-settings');
    });
    act(() => {
      serviceRef.current?.open('dialog.sc-themes'); // floating default
    });
    await screen.findByText('themes:0');
    expect(serviceRef.current?.isOpen('dialog.sc-settings')).toBe(true); // NOT displaced
    expect(closeMock).not.toHaveBeenCalled();
  });

  it('close(id) closes the detached instance through the seam', () => {
    const { serviceRef, closeMock } = windowHost({
      stored: { 'dialog.sc-settings.presentation': 'window' },
    });
    act(() => {
      serviceRef.current?.open('dialog.sc-settings');
    });
    act(() => {
      serviceRef.current?.close('dialog.sc-settings');
    });
    expect(closeMock).toHaveBeenCalledWith('dialog.sc-settings');
  });

  it('popup block falls back in-page (canonical order), notifies, and does NOT write the setting', async () => {
    const { serviceRef, openMock, onWindowBlocked, writes } = windowHost({
      openResult: 'blocked',
      stored: { 'dialog.sc-settings.presentation': 'window' },
    });
    act(() => {
      serviceRef.current?.open('dialog.sc-settings');
    });
    expect(openMock).toHaveBeenCalledTimes(1);
    // floating is first non-window in canonical order for the full set.
    await screen.findByText('settings:0');
    expect(document.querySelector('.ant-modal')).not.toBeNull();
    expect(onWindowBlocked).toHaveBeenCalledWith('dialog.sc-settings', 'floating');
    // The block is environmental: the user's stored 'window' choice is untouched.
    expect(writes).toEqual([]);
  });

  it('the popup-block override is transient: cleared on close, the next open tries the window again', async () => {
    const { serviceRef, openMock, onWindowBlocked } = windowHost({
      openResult: 'blocked',
      stored: { 'dialog.sc-settings.presentation': 'window' },
    });
    act(() => {
      serviceRef.current?.open('dialog.sc-settings');
    });
    await screen.findByText('settings:0'); // fallback Modal
    act(() => {
      serviceRef.current?.close('dialog.sc-settings');
    });
    await waitFor(() => {
      expect(screen.queryByText(/settings:/)).toBeNull();
    });
    act(() => {
      serviceRef.current?.open('dialog.sc-settings');
    });
    expect(openMock).toHaveBeenCalledTimes(2); // window retried, not the stale fallback
    expect(onWindowBlocked).toHaveBeenCalledTimes(2);
  });

  it('a successful window RETRY from the fallback surface clears the override (Codex re-review)', async () => {
    let blocked = true;
    const { accessor } = fakeAccessor({ 'dialog.sc-settings.presentation': 'window' });
    const serviceRef: { current: DialogService | null } = { current: null };
    const openMock = vi.fn<(id: string) => 'opened' | 'blocked'>(() =>
      blocked ? 'blocked' : 'opened'
    );
    render(
      <DialogHost
        accessor={accessor}
        presentationOptions={{
          'dialog.sc-settings': { options: [...ALL4], default: 'floating' },
        }}
        content={{ 'dialog.sc-settings': () => <StatefulBody label="settings" /> }}
        serviceRef={serviceRef}
        windowOpener={{ open: (id) => openMock(id), close: () => undefined }}
      >
        <div>app</div>
      </DialogHost>
    );
    act(() => {
      serviceRef.current?.open('dialog.sc-settings');
    });
    await screen.findByText('settings:0'); // blocked → floating fallback
    // Popups now allowed: the user retries via the fallback surface's window switcher.
    blocked = false;
    fireEvent.click(document.querySelector('[data-present-as="window"]') as Element);
    // 1: the blocked initial open; 2: the switcher retry; 3: the watch echo of the switcher's
    // own setting write — an idempotent named-target re-drive (reuse → focus), by design.
    expect(openMock).toHaveBeenCalledTimes(3);
    await waitFor(() => {
      expect(screen.queryByText(/settings:/)).toBeNull(); // fallback gone: content is DETACHED
    });
    expect(document.querySelector('.ant-modal')).toBeNull();
    expect(serviceRef.current?.isOpen('dialog.sc-settings')).toBe(true);
  });

  it('an EXTERNAL settings write to `window` on an OPEN dialog drives the opener (Codex re-review)', async () => {
    const { accessor } = fakeAccessor({});
    const serviceRef: { current: DialogService | null } = { current: null };
    const openMock = vi.fn<(id: string) => 'opened' | 'blocked'>(() => 'opened');
    render(
      <DialogHost
        accessor={accessor}
        presentationOptions={{
          'dialog.sc-settings': { options: [...ALL4], default: 'floating' },
        }}
        content={{ 'dialog.sc-settings': () => <StatefulBody label="settings" /> }}
        serviceRef={serviceRef}
        windowOpener={{ open: (id) => openMock(id), close: () => undefined }}
      >
        <div>app</div>
      </DialogHost>
    );
    act(() => {
      serviceRef.current?.open('dialog.sc-settings'); // floating
    });
    await screen.findByText('settings:0');
    // A Settings-surface row (or another window's sync) writes the presentation directly —
    // the dialog must DETACH, not silently vanish.
    await act(async () => {
      await accessor.set('dialog.sc-settings.presentation', 'window', 'app');
    });
    expect(openMock).toHaveBeenCalledWith('dialog.sc-settings');
    await waitFor(() => {
      expect(screen.queryByText(/settings:/)).toBeNull();
    });
    expect(serviceRef.current?.isOpen('dialog.sc-settings')).toBe(true);
  });

  it('an external write to window on a CLOSED dialog does not open anything', async () => {
    const { accessor } = fakeAccessor({});
    const serviceRef: { current: DialogService | null } = { current: null };
    const openMock = vi.fn<(id: string) => 'opened' | 'blocked'>(() => 'opened');
    render(
      <DialogHost
        accessor={accessor}
        presentationOptions={{
          'dialog.sc-settings': { options: [...ALL4], default: 'floating' },
        }}
        content={{ 'dialog.sc-settings': () => <StatefulBody label="settings" /> }}
        serviceRef={serviceRef}
        windowOpener={{ open: (id) => openMock(id), close: () => undefined }}
      >
        <div>app</div>
      </DialogHost>
    );
    await act(async () => {
      await accessor.set('dialog.sc-settings.presentation', 'window', 'app');
    });
    expect(openMock).not.toHaveBeenCalled();
  });
});

describe('every dialog is NAMED (#156)', () => {
  const hostWith = (ids: string[]) => {
    const serviceRef: { current: DialogService | null } = { current: null };
    render(
      <DialogHost
        accessor={fakeAccessor({}).accessor}
        presentationOptions={{}}
        content={Object.fromEntries(ids.map((id) => [id, () => <div>body</div>]))}
        serviceRef={serviceRef}
      >
        <div>app</div>
      </DialogHost>
    );
    return serviceRef;
  };

  it('titles a framework dialog that is deliberately outside KNOWN_DIALOGS', async () => {
    // The confirm gate cannot live in `KNOWN_DIALOGS` — membership there emits a
    // `<id>.presentation` setting, and a blocking gate on a command is not a surface the user picks
    // a shape for (ADR-0029 §9b). It still has to be named: the header rendered
    // `dialog.sc-confirm-action` above the question, which is a developer-facing identifier shown to
    // a user at the one moment they are being asked to confirm something irreversible.
    const serviceRef = hostWith(['dialog.sc-confirm-action']);
    serviceRef.current?.open('dialog.sc-confirm-action');
    await screen.findByText('body');
    expect(document.querySelector('.sc-dialog-header')?.textContent).toContain('Confirm');
    expect(document.querySelector('.sc-dialog-header')?.textContent).not.toContain(
      'dialog.sc-confirm-action'
    );
  });

  it('still titles a KNOWN_DIALOGS entry from that map', async () => {
    // The other source. Asserting only the new map would pass with the old lookup deleted.
    const serviceRef = hostWith(['dialog.sc-settings']);
    serviceRef.current?.open('dialog.sc-settings');
    await screen.findByText('body');
    expect(document.querySelector('.sc-dialog-header')?.textContent).toContain('Settings');
  });

  it('WARNS when a dialog has no title, rather than passing the id off as one', async () => {
    // An untitled dialog is a bug, and rendering its id makes it look intentional — which is exactly
    // how this one survived. The fallback stays (a titleless dialog should still open) but it is now
    // loud.
    const warn = vi.spyOn(console, 'warn').mockImplementation(() => undefined);
    try {
      const serviceRef = hostWith(['dialog.sc-unnamed']);
      serviceRef.current?.open('dialog.sc-unnamed');
      await screen.findByText('body');
      expect(warn.mock.calls.flat().join(' ')).toContain('has no title');
    } finally {
      warn.mockRestore();
    }
  });
});

describe('dialogTitle — the one resolver (#156)', () => {
  it('answers from either map', async () => {
    const { dialogTitle } = await import('./interpreter.js');
    expect(dialogTitle('dialog.sc-confirm-action')).toBe('Confirm'); // FRAMEWORK_DIALOG_TITLES
    expect(dialogTitle('dialog.sc-settings')).toBe('Settings'); // KNOWN_DIALOGS
  });

  // SCOPE, stated because the commit changes a second call site this cannot reach.
  // `dialog-window-shell` also titles a dialog (its header and `document.title`) and had its own
  // copy of `KNOWN_DIALOGS[id]?.title ?? id`; it now uses this resolver. Reverting that is an
  // EQUIVALENT mutation and no test here or in e2e can kill it: the detached window only ever
  // renders window-PRESENTABLE dialogs, and presentable means present in `KNOWN_DIALOGS`, so
  // `known?.title` is always defined on that path. The change is for the day a framework dialog
  // becomes window-presentable — correctness in advance, not a fix with hidden coverage.
});
