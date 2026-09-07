/**
 * The menu renderer (ADR-0029 §5). These cover what the MR review found the first version got wrong:
 * a dropdown rendered as a plain item invoked with **no choice**, so the command went out with its
 * picked parameter missing — the "publishes clean, fails at runtime" shape, inside the slice that
 * exists to remove it.
 */
import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';

import type { ActionModel } from './interpreter.js';
import type { MenuNode } from './menu-model.js';
import { MenuNodes } from './menu-nodes.js';
import { plainOptions } from '@soliscode/components';

const item = (action: Partial<ActionModel> & { id: string }): MenuNode => ({
  kind: 'item',
  scope: 'view',
  action: {
    label: action.id,
    target: { kind: 'command', command: 'cmd.x' },
    ...action,
  } as ActionModel,
});

describe('MenuNodes', () => {
  it('renders a DROPDOWN as a submenu of its values, and invokes with the picked choice', () => {
    const invoke = vi.fn();
    render(
      <MenuNodes
        nodes={[
          item({ id: 'side', label: 'Side', control: 'dropdown', choiceValues: ['BUY', 'SELL'] }),
        ]}
        enabledOf={() => true}
        invoke={invoke}
      />
    );
    // Not an item: a submenu named by the action's label.
    const parent = screen.getByRole('menuitem', { name: /Side/ });
    act(() => {
      fireEvent.click(parent);
    });
    act(() => {
      fireEvent.click(screen.getByRole('menuitem', { name: 'SELL' }));
    });
    // The ACTION and the CHOICE — invoking without the choice sends a command missing its param,
    // because `invokeAction` only takes the dropdown path when a choice is present.
    expect(invoke).toHaveBeenCalledTimes(1);
    expect(invoke.mock.calls[0]?.[0]).toMatchObject({ id: 'side' });
    expect(invoke.mock.calls[0]?.[1]).toBe('SELL');
  });

  it('renders a TOGGLE through the surface control, not as a bare item', () => {
    // A toggle carries the bound-submit path (`submitToggle`, pending keys, the `mixed` state); a
    // menu item that merely called `invoke` would look right and do nothing.
    const invoke = vi.fn();
    render(
      <MenuNodes
        nodes={[item({ id: 'live', label: 'Live', control: 'toggle' })]}
        enabledOf={() => true}
        renderControl={(action) => <button data-surface-control={action.id}>surface</button>}
        invoke={invoke}
      />
    );
    expect(document.querySelector('[data-surface-control="live"]')).not.toBeNull();
    expect(screen.queryByRole('menuitem', { name: 'Live' })).toBeNull();
  });

  it('a plain item invokes with no choice, and dismisses its host', () => {
    const invoke = vi.fn();
    const onDone = vi.fn();
    render(
      <MenuNodes
        nodes={[item({ id: 'go' })]}
        enabledOf={() => true}
        invoke={invoke}
        onDone={onDone}
      />
    );
    act(() => {
      fireEvent.click(screen.getByRole('menuitem', { name: 'go' }));
    });
    expect(invoke.mock.calls[0]?.[1]).toBeUndefined();
    expect(onDone).toHaveBeenCalled();
  });

  it('a disabled item is focusable and announced, but inert', () => {
    const invoke = vi.fn();
    render(<MenuNodes nodes={[item({ id: 'no' })]} enabledOf={() => false} invoke={invoke} />);
    const el = screen.getByRole('menuitem', { name: 'no' });
    expect(el.getAttribute('aria-disabled')).toBe('true');
    act(() => {
      fireEvent.click(el);
    });
    expect(invoke).not.toHaveBeenCalled();
  });

  it('the menu container is focusable, so the roving focus can be reached at all', () => {
    render(<MenuNodes nodes={[item({ id: 'a' })]} enabledOf={() => true} invoke={vi.fn()} />);
    expect(screen.getByRole('menu').getAttribute('tabindex')).toBe('-1');
  });
});

describe('a dropdown value resolves everything through the action it acts on', () => {
  it('is DISABLED when the dropdown is, rather than defaulting to enabled', () => {
    // The value items are synthesised (`side:SELL`), so asking `enabledOf` about the synthesised id
    // found no member and fell back to `true` — a disabled dropdown whose values were all clickable,
    // each invoking the real action with a choice.
    const invoke = vi.fn();
    render(
      <MenuNodes
        nodes={[
          item({ id: 'side', label: 'Side', control: 'dropdown', choiceValues: ['BUY', 'SELL'] }),
        ]}
        enabledOf={(action) => action.id !== 'side'}
        invoke={invoke}
      />
    );
    act(() => {
      fireEvent.click(screen.getByRole('menuitem', { name: /Side/ }));
    });
    const value = screen.getByRole('menuitem', { name: 'SELL' });
    expect(value.getAttribute('aria-disabled')).toBe('true');
    act(() => {
      fireEvent.click(value);
    });
    expect(invoke).not.toHaveBeenCalled();
  });
});

describe('a delegated control still dismisses its host', () => {
  it('the surface renderer is handed the dismissal, because MenuNodes cannot fire it for a control', () => {
    // `MenuNodes` closes the host for items it draws itself; a toggle is drawn by the surface, so if
    // the dismissal does not travel with it the popup stays open over a control that already acted.
    const dismissed: string[] = [];
    render(
      <MenuNodes
        nodes={[item({ id: 'live', control: 'toggle' })]}
        enabledOf={() => true}
        renderControl={(action) => (
          <button
            data-surface-control={action.id}
            onClick={() => {
              dismissed.push(action.id);
            }}
          >
            surface
          </button>
        )}
        invoke={vi.fn()}
      />
    );
    act(() => {
      fireEvent.click(document.querySelector('[data-surface-control="live"]') as HTMLElement);
    });
    expect(dismissed).toEqual(['live']);
  });
});

describe('roving focus reaches every item at its own level (#119)', () => {
  const nodes = (): MenuNode[] => [
    item({ id: 'first', label: 'First' }),
    {
      kind: 'submenu' as const,
      title: 'Order',
      children: [item({ id: 'buy', label: 'Buy' })],
    },
    item({ id: 'last', label: 'Last' }),
  ];

  const render1 = (): void => {
    render(<MenuNodes nodes={nodes()} enabledOf={() => true} invoke={vi.fn()} />);
  };

  it('arrows onto a SUBMENU trigger, which sits inside its own positioning wrapper', () => {
    // The scan looked at direct children only, and a submenu's trigger is one level down inside the
    // wrapper its flyout is anchored to — so arrows stopped at the last plain item above it and no
    // submenu in the product could be reached by keyboard at all. Found by a control that IS a
    // submenu; `Order ▸` had the same defect for as long as it has existed.
    render1();
    const container = screen.getByRole('menu');
    act(() => {
      container.focus();
      fireEvent.keyDown(container, { key: 'ArrowDown' });
    });
    expect(screen.getByRole('menuitem', { name: /First/ })).toHaveFocus();
    act(() => {
      fireEvent.keyDown(container, { key: 'ArrowDown' });
    });
    expect(screen.getByRole('menuitem', { name: /Order/ })).toHaveFocus();
    act(() => {
      fireEvent.keyDown(container, { key: 'ArrowDown' });
    });
    expect(screen.getByRole('menuitem', { name: /Last/ })).toHaveFocus();
  });

  it('End lands on the last item, counting the submenu trigger as one', () => {
    render1();
    const container = screen.getByRole('menu');
    act(() => {
      container.focus();
      fireEvent.keyDown(container, { key: 'End' });
    });
    expect(screen.getByRole('menuitem', { name: /Last/ })).toHaveFocus();
    act(() => {
      fireEvent.keyDown(container, { key: 'Home' });
    });
    expect(screen.getByRole('menuitem', { name: /First/ })).toHaveFocus();
  });

  it("never walks into an OPEN submenu's own items", () => {
    // `:scope >` is what keeps the descent to the wrapper: the flyout's items are two levels down,
    // and pulling them in here would let one level's arrows roam through another's.
    render1();
    const container = screen.getByRole('menu');
    act(() => {
      fireEvent.click(screen.getByRole('menuitem', { name: /Order/ }));
    });
    expect(screen.getByRole('menuitem', { name: 'Buy' })).toBeInTheDocument();
    act(() => {
      container.focus();
      fireEvent.keyDown(container, { key: 'End' });
    });
    expect(screen.getByRole('menuitem', { name: /Last/ })).toHaveFocus();
  });
});

describe('§7’s error path closes the value list and gives focus back (#152)', () => {
  const dropdown = (): MenuNode =>
    item({ id: 'side', label: 'Side', control: 'dropdown', choiceValues: ['BUY', 'SELL'] });

  const optionsOf =
    (over: { values?: string[]; disabledReason?: string; busy?: boolean }) => () => ({
      values: plainOptions(over.values ?? []),
      busy: over.busy ?? false,
      truncated: false,
      onOpen: () => undefined,
      onClose: () => undefined,
      ...(over.disabledReason === undefined ? {} : { disabledReason: over.disabledReason }),
    });

  it('renders a DISABLED value item and refuses to invoke it (ADR-0031)', () => {
    // Per-OPTION, not per-control: `enabledOf` answers for the whole dropdown, so a list where one
    // row is inert and the rest are not needs the flag on the item. The menu is also the surface
    // where "shown but unpickable" is easiest to get wrong — its items are plain buttons, so an
    // unguarded one invokes on click like any other.
    const invoke = vi.fn();
    render(
      <MenuNodes
        nodes={[dropdown()]}
        enabledOf={() => true}
        invoke={invoke}
        optionsOf={() => ({
          values: [
            { value: 'i-a', label: 'Watchlist' },
            { value: 'i-b', label: 'Blotter (emits nothing to follow)', disabled: true },
          ],
          busy: false,
          truncated: false,
          onOpen: () => undefined,
          onClose: () => undefined,
        })}
      />
    );
    act(() => {
      fireEvent.click(screen.getByRole('menuitem', { name: /Side/ }));
    });

    const inert = screen.getByRole('menuitem', { name: 'Blotter (emits nothing to follow)' });
    expect(inert).toHaveAttribute('aria-disabled', 'true'); // announced, not merely dimmed
    act(() => {
      fireEvent.click(inert);
    });
    expect(invoke).not.toHaveBeenCalled();

    act(() => {
      fireEvent.click(screen.getByRole('menuitem', { name: 'Watchlist' }));
    });
    expect(invoke).toHaveBeenCalledTimes(1);
  });

  it('closes the submenu and returns focus to its item when the answer is an error', () => {
    // ADR-0029 §7: "an error closes the submenu and returns focus to that item, leaving the
    // surrounding menu open." Left open, it rendered `role="menu"` with no children — an empty box
    // beside a now-disabled parent, with focus stranded where a value item used to be.
    const { rerender } = render(
      <MenuNodes
        nodes={[dropdown()]}
        enabledOf={() => true}
        invoke={vi.fn()}
        optionsOf={optionsOf({ values: ['BUY'] })}
      />
    );
    const trigger = screen.getByRole('menuitem', { name: /Side/ });
    act(() => {
      fireEvent.click(trigger);
    });
    expect(screen.getByRole('menuitem', { name: 'BUY' })).toBeInTheDocument();

    act(() => {
      rerender(
        <MenuNodes
          nodes={[dropdown()]}
          enabledOf={() => true}
          invoke={vi.fn()}
          optionsOf={optionsOf({ disabledReason: 'took too long' })}
        />
      );
    });
    expect(screen.queryByRole('menuitem', { name: 'BUY' })).toBeNull();
    expect(screen.getByRole('menuitem', { name: /Side/ })).toHaveAttribute('aria-disabled', 'true');
    // ...and the surrounding menu is untouched, which is the other half of the sentence.
    expect(screen.getByRole('menu')).toBeInTheDocument();
    expect(document.activeElement).toBe(screen.getByRole('menuitem', { name: /Side/ }));
  });

  it('does not close a submenu that is merely BUSY — that is the waiting state, not an error', () => {
    const { rerender } = render(
      <MenuNodes
        nodes={[dropdown()]}
        enabledOf={() => true}
        invoke={vi.fn()}
        optionsOf={optionsOf({ values: ['BUY'] })}
      />
    );
    act(() => {
      fireEvent.click(screen.getByRole('menuitem', { name: /Side/ }));
    });
    act(() => {
      rerender(
        <MenuNodes
          nodes={[dropdown()]}
          enabledOf={() => true}
          invoke={vi.fn()}
          optionsOf={optionsOf({ busy: true })}
        />
      );
    });
    expect(document.querySelector('[data-dropdown-busy]')).not.toBeNull();
  });
});

/**
 * #164: a submenu is `left: 100%` of its item, and nothing kept that inside the window. A one-view
 * panel folds its view toolbar into the panel HEADER, which puts that toolbar's overflow trigger hard
 * against the right edge — and `Order ▸ Side ▸` opened its values entirely off-screen. Nothing above
 * the pointer could see it: the items were in the DOM, focusable, and reachable by keyboard, so every
 * DOM query and every unit test read a working menu while a click could not reach it at all.
 *
 * jsdom lays nothing out — every rect is 0×0 — so the geometry is stubbed per test, window width
 * included. That is the point: the flip is a decision about numbers, and the numbers are the only
 * thing worth asserting here.
 */
describe('MenuNodes submenu placement', () => {
  const WINDOW_WIDTH = 1280;
  let panelWidth = 0;

  /** The two inputs the decision reads: the ITEM's box, and the panel's own width. */
  const stubGeometry = (anchorLeft: number, anchorRight: number, width: number): void => {
    panelWidth = width;
    vi.spyOn(window, 'innerWidth', 'get').mockReturnValue(WINDOW_WIDTH);
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (
      this: HTMLElement
    ) {
      const anchor = this.style.position === 'relative';
      const left = anchor ? anchorLeft : 0;
      const right = anchor ? anchorRight : 0;
      return {
        x: left,
        y: 0,
        left,
        right,
        top: 0,
        bottom: 0,
        width: right - left,
        height: 0,
      } as DOMRect;
    });
    // A getter, so a test can widen the panel MID-OPEN — which is what §7's busy row does when the
    // resolved values replace it.
    vi.spyOn(HTMLElement.prototype, 'offsetWidth', 'get').mockImplementation(() => panelWidth);
  };

  const dropdown = (): MenuNode =>
    item({ id: 'side', label: 'Side', control: 'dropdown', choiceValues: ['BUY'] });

  const optionsOf = (over: { values?: string[]; busy?: boolean }) => () => ({
    values: plainOptions(over.values ?? []),
    busy: over.busy ?? false,
    truncated: false,
    onOpen: () => undefined,
    onClose: () => undefined,
  });

  /**
   * The opened panel: the anchor's last child. Found structurally rather than through a value item,
   * because the busy state has no value items and this has to read the same node in both.
   */
  const openedPanel = (): HTMLElement => {
    const anchor = document.querySelector<HTMLElement>('div[style*="position: relative"]');
    const panel = anchor?.lastElementChild;
    if (!(panel instanceof HTMLElement)) {
      throw new Error('expected the opened submenu panel');
    }
    return panel;
  };

  const openSideMenu = (values: readonly string[]): void => {
    render(
      <MenuNodes
        nodes={[dropdown()]}
        enabledOf={() => true}
        invoke={vi.fn()}
        optionsOf={optionsOf({ values: [...values] })}
      />
    );
    act(() => {
      fireEvent.click(screen.getByRole('menuitem', { name: /Side/ }));
    });
  };

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('opens LEFTWARD when the item sits too near the right edge to fit', () => {
    // An item ending at 1270 in a 1280 window, with a 160-wide panel: 1270 + 160 = 1430 > 1280.
    stubGeometry(1100, 1270, 160);
    openSideMenu(['BUY']);
    expect(openedPanel().style.right).toBe('100%');
    expect(openedPanel().style.left).toBe('auto');
  });

  it('opens rightward when there is room — the flip is not the default', () => {
    // The same panel with the item at the left of the window: 200 + 160 = 360, comfortably inside.
    stubGeometry(40, 200, 160);
    openSideMenu(['BUY']);
    expect(openedPanel().style.left).toBe('100%');
    expect(openedPanel().style.right).toBe('auto');
  });

  it('keeps the rightward placement when NEITHER side fits, so the labels stay on screen', () => {
    // A panel wider than the room on either side: flipping would only move the overflow to the other
    // edge, and take the labels with it. `left - width >= 0` is what stops the flip becoming
    // unconditional.
    stubGeometry(100, 600, 900);
    openSideMenu(['BUY']);
    expect(openedPanel().style.left).toBe('100%');
    expect(openedPanel().style.right).toBe('auto');
  });

  it('re-measures when the BUSY row is replaced by wider values, and flips then', () => {
    // §7's round trip: the panel opens on a narrow "Loading…" row that fits (1200 + 60 < 1280) and is
    // replaced by the resolved values, which do not (1200 + 160 > 1280). Measured once at open, the
    // decision would be made on the busy row and the real list would hang off the edge — the same
    // defect, arriving a few hundred milliseconds later.
    stubGeometry(1100, 1200, 60);
    const { rerender } = render(
      <MenuNodes
        nodes={[dropdown()]}
        enabledOf={() => true}
        invoke={vi.fn()}
        optionsOf={optionsOf({ busy: true })}
      />
    );
    act(() => {
      fireEvent.click(screen.getByRole('menuitem', { name: /Side/ }));
    });
    expect(openedPanel().style.left).toBe('100%');

    panelWidth = 160;
    act(() => {
      rerender(
        <MenuNodes
          nodes={[dropdown()]}
          enabledOf={() => true}
          invoke={vi.fn()}
          optionsOf={optionsOf({ values: ['BUY'] })}
        />
      );
    });
    expect(openedPanel().style.right).toBe('100%');
    expect(openedPanel().style.left).toBe('auto');
  });

  it('UNDOES the flip when the content no longer needs it', () => {
    // The other direction of the same re-measure: a placement that only ever latched would keep a
    // panel pinned to the left of its item after the content that justified it is gone.
    stubGeometry(1100, 1200, 160);
    const { rerender } = render(
      <MenuNodes
        nodes={[dropdown()]}
        enabledOf={() => true}
        invoke={vi.fn()}
        optionsOf={optionsOf({ values: ['BUY'] })}
      />
    );
    act(() => {
      fireEvent.click(screen.getByRole('menuitem', { name: /Side/ }));
    });
    expect(openedPanel().style.right).toBe('100%');

    panelWidth = 60;
    act(() => {
      rerender(
        <MenuNodes
          nodes={[dropdown()]}
          enabledOf={() => true}
          invoke={vi.fn()}
          optionsOf={optionsOf({ busy: true })}
        />
      );
    });
    expect(openedPanel().style.left).toBe('100%');
    expect(openedPanel().style.right).toBe('auto');
  });
});
