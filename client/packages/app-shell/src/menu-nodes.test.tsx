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

describe('§7’s error path closes the value list and gives focus back (#152)', () => {
  const dropdown = (): MenuNode =>
    item({ id: 'side', label: 'Side', control: 'dropdown', choiceValues: ['BUY', 'SELL'] });

  const optionsOf =
    (over: { values?: string[]; disabledReason?: string; busy?: boolean }) => () => ({
      values: over.values ?? [],
      busy: over.busy ?? false,
      truncated: false,
      onOpen: () => undefined,
      onClose: () => undefined,
      ...(over.disabledReason === undefined ? {} : { disabledReason: over.disabledReason }),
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
 * jsdom lays nothing out — every rect is 0×0 — so the geometry is stubbed per test. That is the point:
 * the flip is a decision about numbers, and the numbers are the only thing worth asserting here.
 */
describe('MenuNodes submenu placement', () => {
  const openSideMenu = (
    anchorRight: number,
    anchorLeft: number,
    panelWidth: number
  ): HTMLElement => {
    // The item's own box (the `position: relative` wrapper) and the panel's width are the two inputs.
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (
      this: HTMLElement
    ) {
      const relative = this.style.position === 'relative';
      const left = relative ? anchorLeft : 0;
      const right = relative ? anchorRight : 0;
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
    vi.spyOn(HTMLElement.prototype, 'offsetWidth', 'get').mockReturnValue(panelWidth);
    render(
      <MenuNodes
        nodes={[item({ id: 'side', label: 'Side', control: 'dropdown', choiceValues: ['BUY'] })]}
        enabledOf={() => true}
        invoke={vi.fn()}
      />
    );
    act(() => {
      fireEvent.click(screen.getByRole('menuitem', { name: /Side/ }));
    });
    const panel = screen.getByRole('menuitem', { name: 'BUY' }).closest('div[style]');
    if (panel === null) {
      throw new Error('expected the opened submenu panel');
    }
    return panel.parentElement as HTMLElement;
  };

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('opens LEFTWARD when the item sits too near the right edge to fit', () => {
    // 1280-wide window, item ending at 1270, a 160-wide panel: 1270 + 160 = 1430 > 1280.
    const panel = openSideMenu(1270, 1100, 160);
    expect(panel.style.right).toBe('100%');
    expect(panel.style.left).toBe('auto');
  });

  it('opens rightward when there is room — the flip is not the default', () => {
    // The same panel with the item at the left of the window: 200 + 160 = 360, comfortably inside.
    const panel = openSideMenu(200, 40, 160);
    expect(panel.style.left).toBe('100%');
    expect(panel.style.right).toBe('');
  });

  it('keeps the rightward placement when NEITHER side fits, so the labels stay on screen', () => {
    // A window narrower than the panel: flipping would only move the overflow to the other edge, and
    // take the labels with it. `left - width >= 0` is what stops the flip becoming unconditional.
    const panel = openSideMenu(600, 100, 900);
    expect(panel.style.left).toBe('100%');
    expect(panel.style.right).toBe('');
  });
});
