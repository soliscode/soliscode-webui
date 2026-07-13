import type { CommandDefinition } from '@soliscode/components';
import type { CommandTracker } from '@soliscode/connection';
import { waitFor } from '@testing-library/react';
import { createRoot, type Root } from 'react-dom/client';
import { describe, expect, it, vi } from 'vitest';

import { mountFormView } from './form-view.js';
import type { ViewModel } from './interpreter.js';
import type { MountPortal } from './portal-mount.js';

// mountFormView no longer owns a React root (issue #49) — it registers its node through the app-shell's
// MountPortal seam. This double stands in for the shell: it actually renders the registered node into the
// host (via a per-viewKey root) so the DOM assertions below see real output, and unmounts on dispose.
function testMountPortal(): MountPortal {
  const roots = new Map<string, Root>();
  return (viewKey, host) => ({
    render: (node) => {
      let root = roots.get(viewKey);
      if (!root) {
        root = createRoot(host);
        roots.set(viewKey, root);
      }
      root.render(node);
    },
    dispose: () => {
      const root = roots.get(viewKey);
      roots.delete(viewKey);
      if (root) {
        queueMicrotask(() => {
          root.unmount();
        });
      }
    },
  });
}

const VIEW_KEY = 'panel.order/order';

const COMMAND: CommandDefinition = {
  id: 'cmd.order',
  title: 'Submit',
  timeoutMs: 1000,
  params: [{ id: 'symbol', type: 'string', required: true, title: 'Symbol' }],
};

const VIEW: ViewModel = {
  id: 'order',
  type: 'form',
  command: 'cmd.order',
  columns: [],
  defaultSort: [],
  title: 'Order',
};

describe('mountFormView', () => {
  it('renders the CommandForm into the panel container and unmounts it on dispose', async () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const tracker = { submit: vi.fn(), close: vi.fn() } as unknown as CommandTracker;

    const mounted = mountFormView(
      container,
      VIEW,
      VIEW_KEY,
      tracker,
      () => COMMAND,
      testMountPortal()
    );
    await waitFor(() => {
      expect(container.querySelector('input')).not.toBeNull();
    });
    expect(container.textContent).toContain('Symbol');

    mounted.dispose();
    await waitFor(() => {
      expect(container.querySelector('input')).toBeNull();
    });
    container.remove();
  });

  it('re-adopts an additive command change (a new param) in place (O8)', async () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const tracker = { submit: vi.fn(), close: vi.fn() } as unknown as CommandTracker;
    // A mutable catalog: the command later grows a `qty` param (an additive change).
    let current: CommandDefinition = COMMAND;

    const mounted = mountFormView(
      container,
      VIEW,
      VIEW_KEY,
      tracker,
      () => current,
      testMountPortal()
    );
    await waitFor(() => {
      expect(container.textContent).toContain('Symbol');
    });
    expect(container.textContent).not.toContain('Quantity');

    current = {
      ...COMMAND,
      params: [...COMMAND.params, { id: 'qty', type: 'int64', required: false, title: 'Quantity' }],
    };
    expect(mounted.readopt?.(VIEW)).toBe('adopted');
    await waitFor(() => {
      expect(container.textContent).toContain('Quantity');
    });

    mounted.dispose();
    container.remove();
  });

  it('reports needs-reload when the bound command has vanished from the catalog', async () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const tracker = { submit: vi.fn(), close: vi.fn() } as unknown as CommandTracker;
    let current: CommandDefinition | undefined = COMMAND;

    const mounted = mountFormView(
      container,
      VIEW,
      VIEW_KEY,
      tracker,
      () => current,
      testMountPortal()
    );
    await waitFor(() => {
      expect(container.textContent).toContain('Symbol');
    });
    // The command was removed — the form can't re-render in place, so the shell reloads the panel.
    current = undefined;
    expect(mounted.readopt?.(VIEW)).toBe('needs-reload');

    mounted.dispose();
    container.remove();
  });
});
