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

function renderTab(
  membership: LinkMembership | undefined,
  props: IDockviewPanelHeaderProps
): ReturnType<typeof render> {
  const tree: ReactElement = (
    <LinkControlContext.Provider value={membership}>
      <PanelTab {...props} />
    </LinkControlContext.Provider>
  );
  return render(tree);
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

  it('the dot face carries the non-color cue and never swallows the click (#120)', () => {
    const { container } = renderTab(
      fakeMembership({ 'panel.prices': 'red' }),
      fakeProps('panel.prices', 'Prices')
    );
    const dot = container.querySelector('.sc-link-dot') as HTMLElement;
    // pointer-events none is LOAD-BEARING: the select beneath must receive the dot's clicks.
    expect(dot.style.pointerEvents).toBe('none');
    // Linked: the channel's initial glyph is the non-color cue (Q5).
    expect(dot.textContent).toBe('R');
    // The select face is invisible but the OPTIONS carry explicit colors (the popup must not
    // inherit the transparent face).
    const option = container.querySelector('option') as HTMLOptionElement;
    // Exact, not presence-only: a regression to the inherited face styling must fail here.
    expect(option.style.color).toBe('var(--sc-color-text, rgba(0, 0, 0, 0.88))');
    // Static accessible name; AT announce the value separately.
    expect(screen.getByRole('combobox')).toHaveAccessibleName('Link channel');
  });

  it('every default channel glyph meets 4.5:1 on its fill (the #120 luminance contract)', () => {
    // Recompute the WCAG ratio independently per channel — pins the CONTRACT (any palette),
    // not a hardcoded color map (which is exactly what failed review at 3.2–3.9:1).
    const lum = (hex: string): number => {
      const chan = (i: number): number => {
        const c = parseInt(hex.slice(i, i + 2), 16) / 255;
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
      };
      return 0.2126 * chan(1) + 0.7152 * chan(3) + 0.0722 * chan(5);
    };
    const ratio = (a: number, b: number): number =>
      (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
    for (const channelOption of DEFAULT_CHANNELS.filter((c) => c.id !== CHANNEL_NONE)) {
      const { container, unmount } = renderTab(
        fakeMembership({ 'panel.prices': channelOption.id }),
        fakeProps('panel.prices', 'Prices')
      );
      const dot = container.querySelector('.sc-link-dot') as HTMLElement;
      const glyphLum = dot.style.color === 'rgb(0, 0, 0)' || dot.style.color === '#000' ? 0 : 1;
      expect(
        ratio(glyphLum, lum(channelOption.color)),
        `${channelOption.id}: glyph ${dot.style.color} on ${channelOption.color}`
      ).toBeGreaterThanOrEqual(4.5);
      unmount();
    }
  });

  it('the unlinked dot is a hollow strong-ring — a distinct non-color state (#120)', () => {
    const { container } = renderTab(fakeMembership(), fakeProps('panel.prices', 'Prices'));
    const dot = container.querySelector('.sc-link-dot') as HTMLElement;
    expect(dot.textContent).toBe('');
    expect(dot.style.background).toBe('transparent');
    expect(dot.style.border).toContain('2px');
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
