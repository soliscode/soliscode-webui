import type { CommandDefinition } from '@soliscode/components';
import type { CommandTracker } from '@soliscode/connection';
import { waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { mountFormView } from './form-view.js';

const COMMAND: CommandDefinition = {
  id: 'cmd.order',
  title: 'Submit',
  timeoutMs: 1000,
  params: [{ id: 'symbol', type: 'string', required: true, title: 'Symbol' }],
};

describe('mountFormView', () => {
  it('renders the CommandForm into the panel container and unmounts it on dispose', async () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const tracker = { submit: vi.fn(), close: vi.fn() } as unknown as CommandTracker;

    const dispose = mountFormView(container, COMMAND, tracker);
    await waitFor(() => {
      expect(container.querySelector('input')).not.toBeNull();
    });
    expect(container.textContent).toContain('Symbol');

    dispose();
    await waitFor(() => {
      expect(container.querySelector('input')).toBeNull();
    });
    container.remove();
  });
});
