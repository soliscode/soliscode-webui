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
  CHANNEL_NONE,
  DEFAULT_CHANNELS,
  LinkControlContext,
  MoveControlContext,
  PanelTab,
  type LinkMembership,
  type MoveTargets,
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

interface FakeMembership extends LinkMembership {
  sets: [string, string][];
  state: Map<string, string>;
}

function fakeMembership(initial: Record<string, string> = {}): FakeMembership {
  const state = new Map(Object.entries(initial));
  const subs = new Set<(p: string, c: string) => void>();
  const sets: [string, string][] = [];
  return {
    channels: DEFAULT_CHANNELS,
    sets,
    state,
    get: (p) => state.get(p) ?? CHANNEL_NONE,
    set: (p, c) => {
      sets.push([p, c]);
      state.set(p, c);
      for (const cb of subs) {
        cb(p, c);
      }
    },
    subscribe: (cb) => {
      subs.add(cb);
      return () => subs.delete(cb);
    },
  };
}

function renderTab(membership: LinkMembership | undefined, props: IDockviewPanelHeaderProps): void {
  const tree: ReactElement = (
    <LinkControlContext.Provider value={membership}>
      <PanelTab {...props} />
    </LinkControlContext.Provider>
  );
  render(tree);
}

describe('PanelTab', () => {
  it('renders the title and a link picker defaulting to Unlinked', () => {
    renderTab(fakeMembership(), fakeProps('panel.prices', 'Prices'));
    expect(screen.getByText('Prices')).toBeInTheDocument();
    const select = screen.getByRole<HTMLSelectElement>('combobox');
    expect(select.value).toBe(CHANNEL_NONE);
    // Every palette channel (incl. Unlinked) is offered.
    expect(screen.getAllByRole('option')).toHaveLength(DEFAULT_CHANNELS.length);
  });

  it('reflects the panel’s current channel from membership.get', () => {
    renderTab(fakeMembership({ 'panel.prices': 'blue' }), fakeProps('panel.prices', 'Prices'));
    expect(screen.getByRole<HTMLSelectElement>('combobox').value).toBe('blue');
  });

  it('joins the chosen channel through membership.set on change', () => {
    const membership = fakeMembership();
    renderTab(membership, fakeProps('panel.prices', 'Prices'));
    fireEvent.change(screen.getByRole('combobox'), { target: { value: 'red' } });
    expect(membership.sets).toContainEqual(['panel.prices', 'red']);
  });

  it('reflects an external membership change (e.g. restore) via subscribe', () => {
    const membership = fakeMembership();
    renderTab(membership, fakeProps('panel.prices', 'Prices'));
    act(() => {
      membership.set('panel.prices', 'green');
    });
    expect(screen.getByRole<HTMLSelectElement>('combobox').value).toBe('green');
  });

  it('renders the plain tab (no link control) when no membership is provided', () => {
    renderTab(undefined, fakeProps('panel.prices', 'Prices'));
    expect(screen.getByText('Prices')).toBeInTheDocument();
    expect(screen.queryByRole('combobox')).toBeNull();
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

  it('renders an icon-only pop-out button immediately LEFT of the close button', () => {
    const { container } = renderWithMove(fakeMoveTargets(), fakeProps('panel.prices', 'Prices'));
    const popout = screen.getByRole('button', { name: 'Open in new window' });
    expect(popout.textContent?.trim()).toBe('↗'); // icon only — no text label
    const close = screen.getByRole('button', { name: 'Close panel' });
    // DOM order within the tab: … title … pop-out, close (pop-out directly before close).
    const buttons = [...container.querySelectorAll('button')];
    expect(buttons.indexOf(popout)).toBe(buttons.indexOf(close) - 1);
  });

  it('clicking the pop-out moves the panel to a NEW window in the gesture', () => {
    const moveTargets = fakeMoveTargets();
    renderWithMove(moveTargets, fakeProps('panel.prices', 'Prices'));
    fireEvent.click(screen.getByRole('button', { name: 'Open in new window' }));
    expect(moveTargets.newWindowCalls).toEqual(['panel.prices']);
  });

  it('the close button closes via the panel api; no pop-out renders without MoveTargets', () => {
    const props = fakeProps('panel.prices', 'Prices');
    renderWithMove(undefined, props);
    expect(screen.queryByRole('button', { name: 'Open in new window' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'Close panel' }));
    expect(props.api.close).toHaveBeenCalledTimes(1);
  });

  it('middle-click anywhere on the tab closes the panel (default-tab parity under hideClose)', () => {
    const props = fakeProps('panel.prices', 'Prices');
    const { container } = renderWithMove(undefined, props);
    fireEvent.pointerUp(container.querySelector('.sc-panel-tab') as HTMLElement, { button: 1 });
    expect(props.api.close).toHaveBeenCalledTimes(1);
  });
});
