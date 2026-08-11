import { fireEvent, render, screen, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { CATALOG_DRAG_TYPE, CatalogDialog } from './catalog-dialog.js';
import type { PanelModel } from './interpreter.js';

const LAYOUT = { kind: 'view', view: { id: 'view.x', type: 'table' } } as PanelModel['layout'];
const BASE = { layout: LAYOUT, requiredRoles: [], intents: [] };
const PANELS: PanelModel[] = [
  { id: 'panel.prices', title: 'Prices', icon: 'table', description: 'Live prices', ...BASE },
  { id: 'panel.orders', title: 'Orders', ...BASE },
];

describe('CatalogDialog', () => {
  it('renders one listitem per panel with the data-panel hook', () => {
    render(
      <CatalogDialog
        panels={PANELS}
        onOpenPanel={() => undefined}
        presentation="drawer-right"
        close={() => undefined}
      />
    );
    const list = screen.getByRole('list', { name: 'Panel catalog' });
    const items = within(list).getAllByRole('listitem');
    expect(items).toHaveLength(2);
    expect(within(items[0] as HTMLElement).getByRole('button')).toHaveAttribute(
      'data-panel',
      'panel.prices'
    );
    expect(within(items[1] as HTMLElement).getByRole('button')).toHaveAttribute(
      'data-panel',
      'panel.orders'
    );
    expect(within(list).getByText('Prices')).toBeInTheDocument();
  });

  it('click-to-add opens the panel and keeps a DRAWER catalog open (a working surface)', () => {
    const onOpenPanel = vi.fn();
    const close = vi.fn();
    render(
      <CatalogDialog
        panels={PANELS}
        onOpenPanel={onOpenPanel}
        presentation="drawer-right"
        close={close}
      />
    );
    fireEvent.click(screen.getByText('Orders'));
    expect(onOpenPanel).toHaveBeenCalledWith('panel.orders');
    expect(close).not.toHaveBeenCalled();
  });

  it('click-to-add CLOSES a floating catalog (an interruption, not a surface)', () => {
    const onOpenPanel = vi.fn();
    const close = vi.fn();
    render(
      <CatalogDialog
        panels={PANELS}
        onOpenPanel={onOpenPanel}
        presentation="floating"
        close={close}
      />
    );
    fireEvent.click(screen.getByText('Prices'));
    expect(onOpenPanel).toHaveBeenCalledWith('panel.prices');
    expect(close).toHaveBeenCalledTimes(1);
  });

  it('drag-out stamps the panel id under the catalog drag type (layout-host contract)', () => {
    render(
      <CatalogDialog
        panels={PANELS}
        onOpenPanel={() => undefined}
        presentation="drawer-right"
        close={() => undefined}
      />
    );
    const item = screen.getByText('Prices').closest('button') as HTMLElement;
    expect(item).toHaveAttribute('draggable', 'true');
    const stored = new Map<string, string>();
    const dataTransfer = {
      setData: (type: string, value: string) => stored.set(type, value),
      effectAllowed: '',
    };
    fireEvent.dragStart(item, { dataTransfer });
    expect(stored.get(CATALOG_DRAG_TYPE)).toBe('panel.prices');
    expect(dataTransfer.effectAllowed).toBe('copy');
  });

  it('does NOT offer drag-out from a floating catalog (masked modal — no reachable drop target)', () => {
    render(
      <CatalogDialog
        panels={PANELS}
        onOpenPanel={() => undefined}
        presentation="floating"
        close={() => undefined}
      />
    );
    const item = screen.getByText('Prices').closest('button') as HTMLElement;
    expect(item).toHaveAttribute('draggable', 'false');
  });

  it('surfaces a panel description as a hover tooltip', async () => {
    render(
      <CatalogDialog
        panels={PANELS}
        onOpenPanel={() => undefined}
        presentation="drawer-right"
        close={() => undefined}
      />
    );
    fireEvent.mouseEnter(screen.getByText('Prices').closest('button') as HTMLElement);
    expect(await screen.findByRole('tooltip')).toHaveTextContent('Live prices');
  });
});
