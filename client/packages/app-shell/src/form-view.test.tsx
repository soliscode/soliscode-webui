import type { CommandDefinition } from '@soliscode/components';
import type { CommandTracker } from '@soliscode/connection';
import { ThemeEngine } from '@soliscode/theme';
import { waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { mountFormView } from './form-view.js';
import type { ViewModel } from './interpreter.js';

// The form root is wrapped in the app's AntD theme (issue #64); a bare engine suffices for these tests.
const THEME = new ThemeEngine();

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

    const mounted = mountFormView(container, VIEW, tracker, () => COMMAND, THEME);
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

    const mounted = mountFormView(container, VIEW, tracker, () => current, THEME);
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

    const mounted = mountFormView(container, VIEW, tracker, () => current, THEME);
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
