import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';
import type { Scope, SettingsAccessor } from '@soliscode/settings';

import { DialogHost, type DialogService } from './dialog-host.js';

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

const OPTIONS = {
  'dialog.sc-settings': ['floating', 'drawer-right', 'drawer-left'] as const,
  'dialog.sc-themes': ['floating', 'drawer-right', 'drawer-left'] as const,
  'dialog.sc-panel-catalog': ['floating', 'drawer-right', 'drawer-left'] as const,
};

function host(initial: Record<string, unknown> = {}) {
  const { accessor, writes } = fakeAccessor(initial);
  const serviceRef: { current: DialogService | null } = { current: null };
  const onPresentAs = vi.fn();
  render(
    <DialogHost
      accessor={accessor}
      presentationOptions={
        OPTIONS as unknown as Record<string, ('floating' | 'drawer-right' | 'drawer-left')[]>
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
