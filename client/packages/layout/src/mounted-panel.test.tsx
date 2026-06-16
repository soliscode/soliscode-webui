import { render } from '@testing-library/react';
import type { IDockviewPanelProps } from 'dockview';
import { describe, expect, it, vi } from 'vitest';

import {
  MountedPanel,
  MountResolverContext,
  type MountedPanelParams,
  type MountResolver,
} from './mounted-panel.js';

// Minimal Dockview panel props — MountedPanel only reads `props.api.id`; its content identity rides in
// serializable params while the live mount closure is resolved separately through context.
function props(id: string, contentId: string): IDockviewPanelProps<MountedPanelParams> {
  return {
    api: { id },
    params: { contentId },
  } as unknown as IDockviewPanelProps<MountedPanelParams>;
}

function withResolver(
  resolver: MountResolver,
  panelProps: IDockviewPanelProps<MountedPanelParams>
) {
  return render(
    <MountResolverContext.Provider value={resolver}>
      <MountedPanel {...panelProps} />
    </MountResolverContext.Provider>
  );
}

describe('MountedPanel', () => {
  it('resolves the mount closure from context (not params) and runs it against the container', () => {
    const dispose = vi.fn();
    const mount = vi.fn((el: HTMLElement) => {
      el.textContent = 'content';
      return dispose;
    });
    const resolver: MountResolver = (id) => (id === 'p1' ? mount : undefined);

    const { container, unmount } = withResolver(resolver, props('p1', 'view.x'));

    expect(mount).toHaveBeenCalledTimes(1);
    const mountedInto = mount.mock.calls[0]?.[0];
    expect(mountedInto).toBeInstanceOf(HTMLElement);
    expect(container.querySelector('.sc-panel-content')?.textContent).toBe('content');

    // The disposer runs on unmount (panel close / move / host teardown).
    unmount();
    expect(dispose).toHaveBeenCalledTimes(1);
  });

  it('renders an empty container without throwing when no mount is registered', () => {
    const resolver: MountResolver = () => undefined;
    const { container } = withResolver(resolver, props('orphan', 'view.y'));

    const content = container.querySelector('.sc-panel-content');
    expect(content).not.toBeNull();
    expect(content?.textContent).toBe('');
  });
});
