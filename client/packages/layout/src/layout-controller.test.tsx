import { render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { LayoutHost } from './layout-host.js';
import { type LayoutController, type OpenPanelSpec } from './layout-controller.js';

// These drive the real DockviewReact (jsdom + the ResizeObserver shim from setup): addPanel registers
// panels and the MountedPanel React shell runs each panel's imperative mount/dispose. Real layout
// geometry and drag/dock are out of reach here and covered by Playwright; panel lifecycle, focus, and
// the mount→dispose bridge are exact and tested here.

/** Renders a LayoutHost and resolves once its LayoutController is ready. */
async function mountHost(): Promise<LayoutController> {
  let controller: LayoutController | undefined;
  render(
    <LayoutHost
      onReady={(c) => {
        controller = c;
      }}
    />
  );
  await waitFor(() => {
    expect(controller).toBeDefined();
  });
  return controller as LayoutController;
}

/** A mountable panel spec whose mount/dispose are spies, so we can assert the imperative lifecycle. */
function panelSpec(id: string): {
  spec: OpenPanelSpec;
  mount: ReturnType<typeof vi.fn>;
  dispose: ReturnType<typeof vi.fn>;
} {
  const dispose = vi.fn();
  const mount = vi.fn((el: HTMLElement) => {
    el.textContent = id;
    return dispose;
  });
  return { spec: { id, title: id.toUpperCase(), contentId: `view.${id}`, mount }, mount, dispose };
}

describe('LayoutController', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('opens a panel, mounts its imperative content, and reflects it in the registry view', async () => {
    const controller = await mountHost();
    const a = panelSpec('a');

    expect(controller.openPanel(a.spec)).toBe(true);
    await waitFor(() => {
      expect(a.mount).toHaveBeenCalledTimes(1);
    });

    expect(controller.panelCount()).toBe(1);
    expect(controller.isEmpty()).toBe(false);
    expect(controller.panels().map((p) => p.id)).toEqual(['a']);
    expect(controller.panels()[0]?.contentId).toBe('view.a');
    expect(controller.activePanelId()).toBe('a');
  });

  it('opens a keep-alive panel (Dockview renderer: always) and mounts its content', async () => {
    const controller = await mountHost();
    const a = panelSpec('a');
    a.spec.keepMounted = true; // stays mounted when hidden — chart keep-alive (charts.md)

    expect(controller.openPanel(a.spec)).toBe(true);
    await waitFor(() => {
      expect(a.mount).toHaveBeenCalledTimes(1);
    });
    expect(controller.panelCount()).toBe(1);
  });

  it('focuses (does not duplicate or remount) when re-opening an existing id', async () => {
    const controller = await mountHost();
    const a = panelSpec('a');
    const b = panelSpec('b');

    controller.openPanel(a.spec);
    controller.openPanel(b.spec);
    await waitFor(() => {
      expect(b.mount).toHaveBeenCalledTimes(1);
    });
    expect(controller.activePanelId()).toBe('b');

    // Re-open 'a' — focuses it, adds no panel, and does not remount its content.
    expect(controller.openPanel(a.spec)).toBe(false);
    await waitFor(() => {
      expect(controller.activePanelId()).toBe('a');
    });
    expect(controller.panelCount()).toBe(2);
    expect(a.mount).toHaveBeenCalledTimes(1);
  });

  it('closes a panel, running its content disposer', async () => {
    const controller = await mountHost();
    const a = panelSpec('a');
    controller.openPanel(a.spec);
    await waitFor(() => {
      expect(a.mount).toHaveBeenCalledTimes(1);
    });

    expect(controller.closePanel('a')).toBe(true);
    await waitFor(() => {
      expect(a.dispose).toHaveBeenCalledTimes(1);
    });
    expect(controller.isEmpty()).toBe(true);
    expect(controller.panels()).toEqual([]);
    expect(controller.activePanelId()).toBeUndefined();
  });

  it('closePanel is a no-op for an unknown id', async () => {
    const controller = await mountHost();
    expect(controller.closePanel('missing')).toBe(false);
  });

  it('clear removes every panel and disposes their content', async () => {
    const controller = await mountHost();
    const a = panelSpec('a');
    const b = panelSpec('b');
    controller.openPanel(a.spec);
    controller.openPanel(b.spec);
    // Wait until both panels have actually mounted — only then is their disposer wired up, so a
    // clear() that races ahead of the mount effects can't pass vacuously.
    await waitFor(() => {
      expect(a.mount).toHaveBeenCalledTimes(1);
      expect(b.mount).toHaveBeenCalledTimes(1);
    });

    controller.clear();
    // Disposers run on React's async unmount; gate on them, not on Dockview's synchronous count.
    await waitFor(() => {
      expect(a.dispose).toHaveBeenCalledTimes(1);
      expect(b.dispose).toHaveBeenCalledTimes(1);
    });
    expect(controller.isEmpty()).toBe(true);
  });

  it('surfaces a tab dragstart through onWillDragPanel (panel id + native event), until unsubscribed', async () => {
    const controller = await mountHost();
    const a = panelSpec('a');
    controller.openPanel(a.spec);
    await waitFor(() => {
      expect(a.mount).toHaveBeenCalledTimes(1);
    });

    const listener = vi.fn();
    const off = controller.onWillDragPanel(listener);
    const tab = document.querySelector('.dv-tab');
    expect(tab).not.toBeNull();
    // A plain Event suffices in jsdom: Dockview's HTML5 drag source null-guards dataTransfer, and
    // the seam forwards whatever native event fired (the DragEvent gate is the host's, not ours).
    const dragstart = new Event('dragstart', { bubbles: true, cancelable: true });
    (tab as HTMLElement).dispatchEvent(dragstart);
    expect(listener).toHaveBeenCalledTimes(1);
    expect(listener).toHaveBeenCalledWith('a', dragstart);

    off();
    (tab as HTMLElement).dispatchEvent(new Event('dragstart', { bubbles: true, cancelable: true }));
    expect(listener).toHaveBeenCalledTimes(1);
  });

  it('notifies onChange subscribers on open and close', async () => {
    const controller = await mountHost();
    const listener = vi.fn();
    const off = controller.onChange(listener);
    const a = panelSpec('a');

    controller.openPanel(a.spec);
    // openPanel mirrors into the registry synchronously, so the open already notified; wait for the
    // panel to mount before closing so its disposer is wired (avoids a close racing the mount effect).
    await waitFor(() => {
      expect(a.mount).toHaveBeenCalledTimes(1);
    });
    expect(listener).toHaveBeenCalled();
    const afterOpen = listener.mock.calls.length;

    off();
    controller.closePanel('a');
    await waitFor(() => {
      expect(a.dispose).toHaveBeenCalled();
    });
    // After unsubscribe the listener sees no further calls.
    expect(listener.mock.calls.length).toBe(afterOpen);
  });
});
