import { render } from '@testing-library/react';
import { type DockviewApi } from 'dockview';
import { describe, expect, it, vi } from 'vitest';

import { LayoutHost } from './layout-host.js';

// jsdom can't lay out the dock tree (no real geometry; ResizeObserver is shimmed in setup), so this
// only smoke-tests that the React wrapper mounts and surfaces the Dockview API. The live dock tree —
// panels, drag/dock, mounted content — is covered by Playwright once a host wires it up.
describe('LayoutHost', () => {
  it('mounts and hands the Dockview API to onReady', () => {
    const onReady = vi.fn<(api: DockviewApi) => void>();
    const { container } = render(<LayoutHost onReady={onReady} />);

    expect(container.querySelector('.sc-layout-host')).not.toBeNull();
    expect(onReady).toHaveBeenCalledTimes(1);
    const api = onReady.mock.calls[0]?.[0];
    expect(api).toBeDefined();
    expect(typeof api?.addPanel).toBe('function');
  });

  it('applies a caller-supplied className', () => {
    const { container } = render(<LayoutHost className="dockview-theme-abyss" onReady={vi.fn()} />);
    expect(container.querySelector('.dockview-theme-abyss')).not.toBeNull();
  });
});
