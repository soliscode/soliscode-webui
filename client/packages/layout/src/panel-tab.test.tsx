import { act, fireEvent, render, screen } from '@testing-library/react';
import { type ReactElement } from 'react';
import { describe, expect, it, vi } from 'vitest';

// Stub Dockview's default tab (its real React component is heavy in jsdom and times out under full-suite
// load): render just the title. The test targets PanelTab's link control, not Dockview's own tab chrome.
vi.mock('dockview', () => ({
  DockviewDefaultTab: (props: { api: { title?: string } }) => <span>{props.api.title}</span>,
}));

import type { IDockviewPanelHeaderProps } from 'dockview';

import {
  LinkIndicatorContext,
  MoveControlContext,
  PanelTab,
  type MoveTargets,
  type PanelLinkIndicator,
} from './panel-tab.js';

/** A minimal dockview header-props stand-in (only what DockviewDefaultTab + PanelTab read). */
function fakeProps(id: string, title: string): IDockviewPanelHeaderProps {
  const api = {
    id,
    title,
    onDidTitleChange: () => ({ dispose: () => undefined }),
    close: vi.fn(),
  };
  return {
    api,
    containerApi: {},
    params: {},
    tabLocation: 'header',
  } as unknown as IDockviewPanelHeaderProps;
}

interface FakeIndicator extends PanelLinkIndicator {
  state: Map<string, string[]>;
  /** Push new sources for a panel, as a link/unlink/restore would. */
  emit(panelId: string, sources: string[]): void;
}

function fakeIndicator(initial: Record<string, string[]> = {}): FakeIndicator {
  const state = new Map(Object.entries(initial));
  const subs = new Set<(panelId: string) => void>();
  return {
    state,
    sourcesOf: (panelId) => state.get(panelId) ?? [],
    subscribe: (cb) => {
      subs.add(cb);
      return () => subs.delete(cb);
    },
    emit: (panelId, sources) => {
      state.set(panelId, sources);
      for (const cb of subs) {
        cb(panelId);
      }
    },
  };
}

function renderTab(
  indicator: PanelLinkIndicator | undefined,
  props: IDockviewPanelHeaderProps
): ReturnType<typeof render> {
  const tree: ReactElement = (
    <LinkIndicatorContext.Provider value={indicator}>
      <PanelTab {...props} />
    </LinkIndicatorContext.Provider>
  );
  return render(tree);
}

describe('PanelTab', () => {
  it('draws no indicator for a panel that follows nothing', () => {
    // Absence IS the unlinked state. The colour dot needed a hollow-ring glyph to say "unlinked"
    // without colour; a cue that names what a panel follows has nothing to say when it follows
    // nothing, and a permanent placeholder would be chrome in every tab for a feature most panels
    // never use.
    const { container } = renderTab(fakeIndicator(), fakeProps('panel.prices', 'Prices'));
    expect(screen.getByText('Prices')).toBeInTheDocument();
    expect(container.querySelector('.sc-link-indicator')).toBeNull();
  });

  it('names what the panel follows, in the accessible name as well as the tooltip', () => {
    // The tooltip is a hover affordance and invisible to assistive tech — the same pairing #160
    // landed for the settings rows, and the reason the cue is not colour: it has to be READ.
    const { container } = renderTab(
      fakeIndicator({ 'panel.chart': ['Prices'] }),
      fakeProps('panel.chart', 'Chart')
    );
    const indicator = container.querySelector('.sc-link-indicator') as HTMLElement;
    expect(indicator.title).toBe('Follows Prices');
    expect(indicator).toHaveAccessibleName('Follows Prices');
  });

  it('names every source when a panel follows several, and shows the count', () => {
    const { container } = renderTab(
      fakeIndicator({ 'panel.blotter': ['Prices', 'Watchlist'] }),
      fakeProps('panel.blotter', 'Blotter')
    );
    const indicator = container.querySelector('.sc-link-indicator') as HTMLElement;
    expect(indicator).toHaveAccessibleName('Follows Prices, Watchlist');
    expect(indicator.dataset.linkSources).toBe('2');
    expect(indicator.textContent).toContain('2');
  });

  it('follows a later change — a link, an unlink, a restore, a move', () => {
    const indicator = fakeIndicator();
    const { container } = renderTab(indicator, fakeProps('panel.chart', 'Chart'));
    expect(container.querySelector('.sc-link-indicator')).toBeNull();

    act(() => {
      indicator.emit('panel.chart', ['Prices']);
    });
    expect(container.querySelector('.sc-link-indicator')).toHaveAccessibleName('Follows Prices');

    act(() => {
      indicator.emit('panel.chart', []);
    });
    expect(container.querySelector('.sc-link-indicator')).toBeNull();
  });

  it('is not interactive: the controls live in the panel header, not in the tab', () => {
    // A second interactive surface inside a draggable tab would be a third way to do the same thing
    // — and the one that is hardest to reach by keyboard, which is what #119 already paid for.
    const { container } = renderTab(
      fakeIndicator({ 'panel.chart': ['Prices'] }),
      fakeProps('panel.chart', 'Chart')
    );
    expect(screen.queryByRole('combobox')).toBeNull();
    expect(container.querySelector('.sc-link-indicator button')).toBeNull();
  });

  it('renders the plain tab when no indicator is provided at all', () => {
    renderTab(undefined, fakeProps('panel.prices', 'Prices'));
    expect(screen.getByText('Prices')).toBeInTheDocument();
    expect(document.querySelector('.sc-link-indicator')).toBeNull();
  });
});

describe('PanelTab pop-out + close anatomy (#118)', () => {
  function fakeMoveTargets(): MoveTargets & { newWindowCalls: string[] } {
    const newWindowCalls: string[] = [];
    return {
      newWindowCalls,
      targets: () => [],
      subscribe: () => () => undefined,
      moveToNewWindow: (panelId) => {
        newWindowCalls.push(panelId);
      },
      moveToWindow: () => undefined,
    };
  }

  function renderWithMove(
    moveTargets: MoveTargets | undefined,
    props: IDockviewPanelHeaderProps
  ): ReturnType<typeof render> {
    return render(
      <MoveControlContext.Provider value={moveTargets}>
        <PanelTab {...props} />
      </MoveControlContext.Provider>
    );
  }

  /** fakeProps plus a direct handle on the close spy (member-access on it trips unbound-method). */
  function fakePropsWithClose(
    id: string,
    title: string
  ): { props: IDockviewPanelHeaderProps; close: ReturnType<typeof vi.fn> } {
    const props = fakeProps(id, title);
    const close = vi.fn();
    (props.api as { close: () => void }).close = close;
    return { props, close };
  }

  it('renders an icon-only pop-out button immediately LEFT of the close button', () => {
    renderWithMove(fakeMoveTargets(), fakeProps('panel.prices', 'Prices'));
    const popout = screen.getByRole('button', { name: 'Open Prices in new window' });
    expect(popout.textContent).toBe('↗'); // icon only — no text label
    const close = screen.getByRole('button', { name: 'Close Prices' });
    // DOM order within the tab: … title … pop-out, close — pop-out is close's IMMEDIATE
    // predecessor (nothing interleaved), pinning the stated requirement exactly.
    expect(popout.nextElementSibling).toBe(close);
  });

  it('clicking the pop-out moves the panel to a NEW window in the gesture', () => {
    const moveTargets = fakeMoveTargets();
    renderWithMove(moveTargets, fakeProps('panel.prices', 'Prices'));
    fireEvent.click(screen.getByRole('button', { name: 'Open Prices in new window' }));
    expect(moveTargets.newWindowCalls).toEqual(['panel.prices']);
  });

  it('the close button closes via the panel api; no pop-out renders without MoveTargets', () => {
    const { props, close } = fakePropsWithClose('panel.prices', 'Prices');
    renderWithMove(undefined, props);
    expect(screen.queryByRole('button', { name: 'Open Prices in new window' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'Close Prices' }));
    expect(close).toHaveBeenCalledTimes(1);
  });

  it('middle-click anywhere on the tab closes the panel (default-tab parity under hideClose)', () => {
    const { props, close } = fakePropsWithClose('panel.prices', 'Prices');
    const { container } = renderWithMove(undefined, props);
    const tab = container.querySelector('.sc-panel-tab') as HTMLElement;
    // A LEFT-button release must NOT close — the worst plausible regression of the wrapper handler.
    fireEvent.pointerUp(tab, { button: 0 });
    expect(close).not.toHaveBeenCalled();
    fireEvent.pointerUp(tab, { button: 1 });
    expect(close).toHaveBeenCalledTimes(1);
  });
});
