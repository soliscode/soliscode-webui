import { render } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { LayoutHost } from './layout-host.js';
import { type LayoutController } from './layout-controller.js';

// jsdom can't lay out the dock tree (no real geometry; ResizeObserver is shimmed in setup), so this
// only smoke-tests that the React wrapper mounts and surfaces the package-owned controller. Panel
// lifecycle is covered in layout-controller.test.tsx; live drag/dock is covered by Playwright.
describe('LayoutHost', () => {
  it('mounts and hands a LayoutController over the (empty) dock tree to onReady', () => {
    const onReady = vi.fn<(controller: LayoutController) => void>();
    const { container } = render(<LayoutHost onReady={onReady} />);

    expect(container.querySelector('.sc-layout-host')).not.toBeNull();
    expect(onReady).toHaveBeenCalledTimes(1);
    const controller = onReady.mock.calls[0]?.[0];
    expect(controller?.isEmpty()).toBe(true);
    expect(controller?.panelCount()).toBe(0);
  });

  it('applies a caller-supplied className', () => {
    const { container } = render(<LayoutHost className="dockview-theme-abyss" onReady={vi.fn()} />);
    expect(container.querySelector('.dockview-theme-abyss')).not.toBeNull();
  });
});
