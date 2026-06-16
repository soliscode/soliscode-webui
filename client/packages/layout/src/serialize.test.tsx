import { render, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { LayoutHost } from './layout-host.js';
import { type LayoutController, type MountForContent } from './layout-controller.js';

// Drives the real DockviewReact under jsdom (+ the ResizeObserver shim). toJSON/fromJSON serialize and
// rebuild the dock tree without real geometry; the full visual round-trip is a Playwright concern, but
// the serialize → restore → re-mount contract (and that closures are resolved by content id, not
// carried in the persisted JSON) is exact and tested here.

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

describe('LayoutController serialize/restore', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('serializes panel content ids as plain JSON (no closures)', async () => {
    const c = await mountHost();
    c.openPanel({ id: 'p1', title: 'P1', contentId: 'view.prices', mount: () => () => {} });
    await waitFor(() => {
      expect(c.panelCount()).toBe(1);
    });

    const layout = c.serialize();
    // The snapshot is JSON-serializable (the mount closure does not ride along).
    const json = JSON.stringify(layout);
    expect(json).toContain('view.prices');
    expect(JSON.parse(json)).toEqual(layout);
  });

  it('restores a serialized layout, rebuilding each panel via the content resolver', async () => {
    const source = await mountHost();
    source.openPanel({
      id: 'p1',
      title: 'Prices',
      contentId: 'view.prices',
      mount: () => () => {},
    });
    source.openPanel({ id: 'p2', title: 'Risk', contentId: 'view.risk', mount: () => () => {} });
    await waitFor(() => {
      expect(source.panelCount()).toBe(2);
    });
    const layout = source.serialize();

    // A fresh host (closures are gone — only the JSON survives).
    const target = await mountHost();
    const built: Array<{ contentId: string; panelId: string }> = [];
    const resolve: MountForContent = (contentId, panelId) => {
      built.push({ contentId, panelId });
      return () => () => {};
    };
    target.restore(layout, resolve);

    await waitFor(() => {
      expect(target.panelCount()).toBe(2);
    });
    // Every restored panel had its content rebuilt from its persisted content id.
    expect(built.map((b) => b.contentId).sort()).toEqual(['view.prices', 'view.risk']);
    expect(
      target
        .panels()
        .map((p) => p.contentId)
        .sort()
    ).toEqual(['view.prices', 'view.risk']);
  });

  it('restores panels whose content cannot be resolved as empty, without failing', async () => {
    const source = await mountHost();
    source.openPanel({ id: 'p1', title: 'Gone', contentId: 'view.removed', mount: () => () => {} });
    await waitFor(() => {
      expect(source.panelCount()).toBe(1);
    });
    const layout = source.serialize();

    const target = await mountHost();
    // Resolver returns undefined (the view no longer exists).
    target.restore(layout, () => undefined);

    // The panel is still restored (the dock tree is intact); it just renders no content.
    await waitFor(() => {
      expect(target.panelCount()).toBe(1);
    });
    expect(target.panels()[0]?.contentId).toBe('view.removed');
  });
});
