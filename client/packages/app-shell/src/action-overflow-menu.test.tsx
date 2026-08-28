import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { ActionOverflowMenu, type OverflowItem } from './action-overflow-menu.js';
import type { ActionModel } from './interpreter.js';
import type { MenuNode } from './menu-model.js';

const action = (id: string, label: string): ActionModel => ({
  id,
  label,
  target: { kind: 'builtin', action: 'settings' },
});

function renderMenu(items: OverflowItem[], invoke = vi.fn()) {
  render(<ActionOverflowMenu items={items} labelStyle="both" invoke={invoke} />);
  return { invoke };
}

const kebab = (): HTMLElement => screen.getByRole('button', { name: 'More actions' });

describe('ActionOverflowMenu (#70)', () => {
  it('renders nothing when there are no overflow items', () => {
    const { container } = render(
      <ActionOverflowMenu items={[]} labelStyle="both" invoke={vi.fn()} />
    );
    expect(container.querySelector('button')).toBeNull();
  });

  it('shows the kebab closed, opens the popover on click, and reflects aria-expanded', () => {
    renderMenu([{ action: action('a', 'Alpha'), enabled: true }]);
    expect(kebab()).toHaveAttribute('aria-expanded', 'false');
    expect(screen.queryByRole('button', { name: 'Alpha' })).toBeNull();

    fireEvent.click(kebab());
    expect(kebab()).toHaveAttribute('aria-expanded', 'true');
    expect(screen.getByRole('button', { name: 'Alpha' })).toBeInTheDocument();
  });

  it('toggles closed on a second kebab click (not close-then-reopen)', () => {
    renderMenu([{ action: action('a', 'Alpha'), enabled: true }]);
    fireEvent.mouseDown(kebab());
    fireEvent.click(kebab());
    expect(screen.getByRole('button', { name: 'Alpha' })).toBeInTheDocument();
    // A second interaction: mousedown (trigger counts as inside → not dismissed) then click → toggles closed.
    fireEvent.mouseDown(kebab());
    fireEvent.click(kebab());
    expect(screen.queryByRole('button', { name: 'Alpha' })).toBeNull();
  });

  it('dismisses on an outside mousedown', () => {
    renderMenu([{ action: action('a', 'Alpha'), enabled: true }]);
    fireEvent.click(kebab());
    expect(screen.getByRole('button', { name: 'Alpha' })).toBeInTheDocument();
    fireEvent.mouseDown(document.body);
    expect(screen.queryByRole('button', { name: 'Alpha' })).toBeNull();
  });

  it('dismisses on Escape', () => {
    renderMenu([{ action: action('a', 'Alpha'), enabled: true }]);
    fireEvent.click(kebab());
    fireEvent.keyDown(document, { key: 'Escape' });
    expect(screen.queryByRole('button', { name: 'Alpha' })).toBeNull();
  });

  it('closes when the overflow set empties while open, and does not spring back open (#70, Codex)', () => {
    const items: OverflowItem[] = [{ action: action('a', 'Alpha'), enabled: true }];
    const { rerender } = render(
      <ActionOverflowMenu items={items} labelStyle="both" invoke={vi.fn()} />
    );
    fireEvent.click(kebab());
    expect(screen.getByRole('button', { name: 'Alpha' })).toBeInTheDocument();

    // The set empties (a guard hid the last item) → the whole menu unmounts (returns null).
    rerender(<ActionOverflowMenu items={[]} labelStyle="both" invoke={vi.fn()} />);
    expect(screen.queryByRole('button', { name: 'More actions' })).toBeNull();
    expect(screen.queryByRole('button', { name: 'Alpha' })).toBeNull();

    // Items reappear → the kebab is back but CLOSED (did not resurface open at the stale position).
    rerender(<ActionOverflowMenu items={items} labelStyle="both" invoke={vi.fn()} />);
    expect(kebab()).toHaveAttribute('aria-expanded', 'false');
    expect(screen.queryByRole('button', { name: 'Alpha' })).toBeNull();
  });

  it('invokes the chosen action and closes; a disabled item does not invoke', () => {
    const { invoke } = renderMenu([
      { action: action('a', 'Alpha'), enabled: true },
      { action: action('b', 'Beta'), enabled: false },
    ]);
    fireEvent.click(kebab());
    expect(screen.getByRole('button', { name: 'Beta' })).toBeDisabled();

    fireEvent.click(screen.getByRole('button', { name: 'Alpha' }));
    expect(invoke).toHaveBeenCalledTimes(1);
    expect(invoke.mock.calls[0]?.[0]).toMatchObject({ id: 'a' });
    expect(screen.queryByRole('button', { name: 'Alpha' })).toBeNull(); // closed after invoke
  });
});

describe('at 1.9 the overflow IS the surface menu (ADR-0029 §5)', () => {
  const save = action('save', 'Save');

  it('opens when EVERY member is pinned inline, so the overflow half is empty', () => {
    // Three gates asked `items.length` and only one learned about the menu: pin everything and the
    // surface menu vanished — the complete list of a surface's actions, hidden by the user having
    // promoted all of them. `items` is the =<1.8 flat list; `menu` is the 1.9 one.
    render(
      <ActionOverflowMenu
        items={[]}
        menu={[{ kind: 'item', scope: 'view', action: save }]}
        menuMembers={[{ action: save, enabled: true }]}
        labelStyle="both"
        invoke={vi.fn()}
      />
    );
    fireEvent.click(kebab());
    expect(screen.getByRole('menuitem', { name: 'Save' })).toBeTruthy();
  });

  it('resolves `enabled` from the MEMBERS, not from the overflow half', () => {
    const invoke = vi.fn();
    render(
      <ActionOverflowMenu
        items={[]}
        menu={[{ kind: 'item', scope: 'view', action: save }]}
        menuMembers={[{ action: save, enabled: false }]}
        labelStyle="both"
        invoke={invoke}
      />
    );
    fireEvent.click(kebab());
    const el = screen.getByRole('menuitem', { name: 'Save' });
    expect(el.getAttribute('aria-disabled')).toBe('true');
    fireEvent.click(el);
    expect(invoke).not.toHaveBeenCalled();
  });
});

describe('the overflow hands its delegated control a real dismissal', () => {
  it('closes the popup when a surface-rendered control invokes', () => {
    // `MenuNodes` closes the host for the items it draws; a toggle is drawn by the SURFACE, so the
    // dismissal has to be handed back. Passing a no-op here left the popup open over a control that
    // had already acted — which is the behaviour a transient menu exists to avoid.
    const toggle = action('live', 'Live');
    render(
      <ActionOverflowMenu
        items={[]}
        menu={[{ kind: 'item', scope: 'view', action: { ...toggle, control: 'toggle' } }]}
        menuMembers={[{ action: toggle, enabled: true }]}
        renderMenuControl={(a, _enabled, dismiss) => (
          <button data-surface-control={a.id} onClick={dismiss}>
            surface
          </button>
        )}
        labelStyle="both"
        invoke={vi.fn()}
      />
    );
    fireEvent.click(kebab());
    expect(document.querySelector('[data-surface-control="live"]')).not.toBeNull();
    fireEvent.click(document.querySelector('[data-surface-control="live"]') as HTMLElement);
    expect(document.querySelector('[data-action-overflow]')).toBeNull();
  });
});

describe('Escape belongs to the INNERMOST open thing (ADR-0029 §5/§7, #152)', () => {
  // The headline of the `escape-layers` claim stack, pinned where it is WIRED rather than where it is
  // implemented. Its module test re-enacts the stack's contract in its own body, which pins the
  // pattern and not this: deleting `&& !claimEscape()` from all three hosts, or deleting the
  // `pushEscapeLayer` effect from `menu-nodes`, left every app-shell test green.
  const submenu = (): MenuNode => ({
    kind: 'submenu',
    title: 'Order',
    children: [
      {
        kind: 'item',
        scope: 'view',
        action: {
          id: 'go',
          label: 'Go',
          target: { kind: 'builtin', action: 'settings' },
        },
      },
    ],
  });

  const openHostWithSubmenu = () => {
    render(
      <ActionOverflowMenu
        items={[{ action: action('go', 'Go'), enabled: true }]}
        menu={[submenu()]}
        labelStyle="both"
        invoke={vi.fn()}
      />
    );
    fireEvent.click(kebab());
    fireEvent.click(screen.getByRole('menuitem', { name: /Order/ }));
    expect(screen.getByRole('menuitem', { name: 'Go' })).toBeInTheDocument();
  };

  it('closes the SUBMENU and leaves the host menu open', () => {
    openHostWithSubmenu();
    fireEvent.keyDown(document, { key: 'Escape' });
    // The submenu is gone...
    expect(screen.queryByRole('menuitem', { name: 'Go' })).toBeNull();
    // ...and the menu around it is NOT. Without the claim, the host's document-capture handler runs
    // first and takes the key, closing everything in one press.
    expect(screen.getByRole('menuitem', { name: /Order/ })).toBeInTheDocument();
    expect(kebab()).toHaveAttribute('aria-expanded', 'true');
  });

  it('closes the HOST on the next Escape, so the key is not swallowed', () => {
    // The other direction. A stack that never releases its claim would leave a menu no keyboard user
    // can dismiss — worse than the bug it fixes, and indistinguishable from it in a one-press test.
    openHostWithSubmenu();
    fireEvent.keyDown(document, { key: 'Escape' });
    fireEvent.keyDown(document, { key: 'Escape' });
    expect(kebab()).toHaveAttribute('aria-expanded', 'false');
  });

  it('closes the host on the FIRST Escape when no submenu is open', () => {
    render(
      <ActionOverflowMenu
        items={[{ action: action('go', 'Go'), enabled: true }]}
        menu={[submenu()]}
        labelStyle="both"
        invoke={vi.fn()}
      />
    );
    fireEvent.click(kebab());
    fireEvent.keyDown(document, { key: 'Escape' });
    expect(kebab()).toHaveAttribute('aria-expanded', 'false');
  });
});
