import { render } from '@testing-library/react';
import type { IDockviewPanelProps } from 'dockview';
import { describe, expect, it, vi } from 'vitest';

import {
  createPanelVisibility,
  MountedPanel,
  MountResolverContext,
  type MountedPanelParams,
  type MountResolver,
  type PanelVisibility,
  type VisibilitySource,
} from './mounted-panel.js';

// Minimal Dockview panel props — MountedPanel reads `props.api.id` plus the visibility slice. Content
// identity rides in serializable params while the live mount closure is resolved separately via context.
function props(
  id: string,
  contentId: string,
  api: Partial<VisibilitySource> = {}
): IDockviewPanelProps<MountedPanelParams> {
  return {
    api: {
      id,
      isVisible: true,
      onDidVisibilityChange: () => ({ dispose: () => undefined }),
      ...api,
    },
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

  it('passes a live panel visibility to the mount that tracks the dockview api', () => {
    let emit: ((event: { isVisible: boolean }) => void) | undefined;
    let received: PanelVisibility | undefined;
    const mount = vi.fn((_el: HTMLElement, visibility?: PanelVisibility) => {
      received = visibility;
      return () => undefined;
    });
    const resolver: MountResolver = () => mount;
    withResolver(
      resolver,
      props('p1', 'view.x', {
        isVisible: true,
        onDidVisibilityChange: (cb) => {
          emit = cb;
          return { dispose: () => undefined };
        },
      })
    );

    expect(received?.visible).toBe(true);
    emit?.({ isVisible: false });
    expect(received?.visible).toBe(false);
  });
});

describe('createPanelVisibility', () => {
  it('tracks the dockview api visibility, fans out transitions, and unsubscribes', () => {
    let emit: ((event: { isVisible: boolean }) => void) | undefined;
    const subDispose = vi.fn();
    const source: VisibilitySource = {
      isVisible: true,
      onDidVisibilityChange: (cb) => {
        emit = cb;
        return { dispose: subDispose };
      },
    };
    const { visibility, dispose } = createPanelVisibility(source);
    expect(visibility.visible).toBe(true);

    const seen: boolean[] = [];
    const off = visibility.onChange((v) => seen.push(v));
    emit?.({ isVisible: false });
    emit?.({ isVisible: false }); // no transition → no extra notify
    emit?.({ isVisible: true });
    expect(visibility.visible).toBe(true);
    expect(seen).toEqual([false, true]);

    off();
    emit?.({ isVisible: false });
    expect(seen).toEqual([false, true]); // unsubscribed listener no longer called
    expect(visibility.visible).toBe(false); // flag still tracks

    dispose();
    expect(subDispose).toHaveBeenCalledTimes(1);
  });
});
