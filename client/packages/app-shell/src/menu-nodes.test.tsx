/**
 * The menu renderer (ADR-0029 §5). These cover what the MR review found the first version got wrong:
 * a dropdown rendered as a plain item invoked with **no choice**, so the command went out with its
 * picked parameter missing — the "publishes clean, fails at runtime" shape, inside the slice that
 * exists to remove it.
 */
import { act, fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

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
