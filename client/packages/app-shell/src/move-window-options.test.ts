/**
 * The naming rule behind "Move to window…" (#119). A window has no name of its own, so the menu has
 * to make one out of what the window HOLDS — and every interesting case here is one a browser would
 * make expensive to reach: an empty window, a window whose panels the app no longer declares, more
 * panels than a label can name.
 */
import { describe, expect, it } from 'vitest';

import { moveTargetOptions, NEW_WINDOW_VALUE } from './move-window-options.js';
import { MAIN_WINDOW_KEY } from './workspace-document.js';

const titles: Record<string, string> = {
  'panel.prices': 'Prices',
  'panel.watchlist': 'Watchlist',
  'panel.blotter': 'Blotter',
  'panel.orders': 'Orders',
};
const titleOf = (id: string): string | undefined => titles[id];

describe('moveTargetOptions', () => {
  it('names a window by the panels it holds, and says which one is the main window', () => {
    const options = moveTargetOptions(
      [
        {
          windowId: 'w1',
          savedKey: MAIN_WINDOW_KEY,
          panelIds: ['panel.prices', 'panel.watchlist'],
        },
        { windowId: 'w2', savedKey: 'k-2', panelIds: ['panel.blotter'] },
      ],
      titleOf
    );
    expect(options.map((o) => [o.value, o.label])).toEqual([
      ['w1', 'Main window — Prices, Watchlist'],
      ['w2', 'Blotter'],
      [NEW_WINDOW_VALUE, 'New window…'],
    ]);
  });

  it('counts the panels past the two it names, so a busy window is still one line', () => {
    const options = moveTargetOptions(
      [
        {
          windowId: 'w2',
          savedKey: 'k-2',
          panelIds: ['panel.blotter', 'panel.orders', 'panel.prices', 'panel.watchlist'],
        },
      ],
      titleOf
    );
    expect(options[0]?.label).toBe('Blotter, Orders +2');
  });

  it('calls an empty window empty — and the main window by name even when it holds nothing', () => {
    const options = moveTargetOptions(
      [
        { windowId: 'w1', savedKey: MAIN_WINDOW_KEY, panelIds: [] },
        { windowId: 'w2', savedKey: 'k-2', panelIds: [] },
      ],
      titleOf
    );
    expect(options.map((o) => o.label)).toEqual(['Main window', 'Empty window', 'New window…']);
  });

  it('drops a panel the app no longer declares rather than showing its id', () => {
    // A window holding a panel from a previous definition (a metadata republish that removed it, a
    // stale fragment). An id is not a name: "panel.gone" in a menu is plumbing the reader cannot act
    // on, and a window that holds only such panels reads as empty, which is what it now is to them.
    const options = moveTargetOptions(
      [
        { windowId: 'w2', savedKey: 'k-2', panelIds: ['panel.gone', 'panel.prices'] },
        { windowId: 'w3', savedKey: 'k-3', panelIds: ['panel.gone'] },
      ],
      titleOf
    );
    // Sorted by label, so the empty one leads — the point of the case is that neither row shows an id.
    expect(options.map((o) => o.label)).toEqual(['Empty window', 'Prices', 'New window…']);
  });

  it('always offers a new window, and never an empty list', () => {
    // With no other window open the list would otherwise be empty — which §7 calls "no choices here"
    // and renders DISABLED. The control would then be dead exactly when the user has one window and
    // wants a second, which is the most likely moment to reach for it.
    const options = moveTargetOptions([], titleOf);
    expect(options).toEqual([
      { value: NEW_WINDOW_VALUE, label: 'New window…', separatorBefore: false },
    ]);
  });

  it('rules the new-window entry off from the windows above it, but only when there are any', () => {
    const withWindows = moveTargetOptions(
      [{ windowId: 'w2', savedKey: 'k-2', panelIds: ['panel.prices'] }],
      titleOf
    );
    expect(withWindows.at(-1)?.separatorBefore).toBe(true);
    expect(moveTargetOptions([], titleOf).at(-1)?.separatorBefore).toBe(false);
  });

  it('orders the list: main window first, then by label', () => {
    // The mirror hands them over in peer-announcement order, which differs between sessions — a list
    // that reshuffles between openings is one a user mis-picks from.
    const options = moveTargetOptions(
      [
        { windowId: 'w3', savedKey: 'k-3', panelIds: ['panel.watchlist'] },
        { windowId: 'w2', savedKey: 'k-2', panelIds: ['panel.blotter'] },
        { windowId: 'w1', savedKey: MAIN_WINDOW_KEY, panelIds: ['panel.prices'] },
      ],
      titleOf
    );
    expect(options.map((o) => o.label)).toEqual([
      'Main window — Prices',
      'Blotter',
      'Watchlist',
      'New window…',
    ]);
  });

  it('uses a sentinel no window id can collide with', () => {
    // The pick is dispatched by VALUE: a window whose runtime id happened to equal the sentinel would
    // open a new window instead of receiving the panel. Runtime ids are UUIDs or `w-`-prefixed saved
    // keys, and a NUL is not spellable in either — the same convention the §7 truncation notice uses.
    expect(NEW_WINDOW_VALUE.startsWith('\u0000')).toBe(true);
  });
});
