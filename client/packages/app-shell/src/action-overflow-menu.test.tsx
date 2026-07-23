import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { ActionOverflowMenu, type OverflowItem } from './action-overflow-menu.js';
import type { ActionModel } from './interpreter.js';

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
