import { describe, expect, it, vi } from 'vitest';

import { createInlineAffordance } from './inline-affordance.js';
import type { LabeledActionModel } from './labeled-action.js';

const model = (over: Partial<LabeledActionModel> = {}): LabeledActionModel => ({
  label: 'Cancel',
  icon: 'close',
  onInvoke: vi.fn(),
  ...over,
});

describe('createInlineAffordance (grid.md, inline row affordances)', () => {
  it('is never in the tab sequence — the grid is a single tab stop and owns focus', () => {
    const a = createInlineAffordance();
    expect(a.el.tabIndex).toBe(-1);
    a.dispose();
  });

  it('renders the label as the accessible name and the icon as an inline SVG', () => {
    const a = createInlineAffordance();
    a.update(model(), 'icon');
    expect(a.el.getAttribute('aria-label')).toBe('Cancel');
    expect(a.el.querySelector('svg path')).not.toBeNull();
    expect(a.el.textContent).toBe(''); // icon-only shows no text
    a.dispose();
  });

  it('shows text under `text`/`both`, and falls back to text when there is no icon', () => {
    const a = createInlineAffordance();
    a.update(model(), 'text');
    expect(a.el.textContent).toBe('Cancel');
    a.update(model({ icon: undefined }), 'icon'); // asked for icon-only, nothing to show
    expect(a.el.textContent).toBe('Cancel'); // never a blank button
    a.dispose();
  });

  it('invokes the CURRENT model — a pooled cell rebound to another row must not fire the old one', () => {
    // The element outlives the row: `update` replaces the handler, and a stale closure here would
    // invoke the action for a row that is no longer in this cell.
    const first = vi.fn();
    const second = vi.fn();
    const a = createInlineAffordance();
    a.update(model({ onInvoke: first }), 'text');
    a.update(model({ onInvoke: second }), 'text');
    a.el.click();
    expect(first).not.toHaveBeenCalled();
    expect(second).toHaveBeenCalledTimes(1);
    a.dispose();
  });

  it('reflects disabled, and a disabled control does not invoke', () => {
    const onInvoke = vi.fn();
    const a = createInlineAffordance();
    a.update(model({ disabled: true, onInvoke }), 'text');
    expect(a.el.disabled).toBe(true);
    a.el.click();
    expect(onInvoke).not.toHaveBeenCalled();
    a.update(model({ disabled: false, onInvoke }), 'text');
    expect(a.el.disabled).toBe(false);
    a.dispose();
  });

  it('leaves aria-pressed ABSENT for a button and present for a toggle', () => {
    // A button reporting aria-pressed="false" tells a screen reader it is an unpressed toggle, which
    // is a different control — the same distinction LabeledAction makes.
    const a = createInlineAffordance();
    a.update(model(), 'text');
    expect(a.el.hasAttribute('aria-pressed')).toBe(false);
    a.update(model({ pressed: false }), 'text');
    expect(a.el.getAttribute('aria-pressed')).toBe('false');
    a.update(model({ pressed: true }), 'text');
    expect(a.el.getAttribute('aria-pressed')).toBe('true');
    a.update(model(), 'text'); // back to a plain button — the attribute must go
    expect(a.el.hasAttribute('aria-pressed')).toBe(false);
    a.dispose();
  });

  it('follows the icon when a toggle changes state', () => {
    const a = createInlineAffordance();
    a.update(model({ pressed: false, icon: 'eye-off' }), 'icon');
    const off = a.el.querySelector('svg path')?.getAttribute('d');
    a.update(model({ pressed: true, icon: 'eye' }), 'icon');
    expect(a.el.querySelector('svg path')?.getAttribute('d')).not.toBe(off);
    a.dispose();
  });

  it('does not rebuild an unchanged icon — the cell is updated per frame', () => {
    const a = createInlineAffordance();
    a.update(model(), 'icon');
    const svg = a.el.querySelector('svg');
    a.update(model({ label: 'Cancel order' }), 'icon'); // same icon, different label
    expect(a.el.querySelector('svg')).toBe(svg);
    a.dispose();
  });

  it('tooltips the description, falling back to the label only when the text is hidden', () => {
    const a = createInlineAffordance();
    a.update(model({ description: 'Cancel this order' }), 'text');
    expect(a.el.title).toBe('Cancel this order');
    a.update(model(), 'icon'); // no description, text hidden → the label keeps it discoverable
    expect(a.el.title).toBe('Cancel');
    a.update(model(), 'text'); // no description, text shown → no tooltip
    expect(a.el.hasAttribute('title')).toBe(false);
    a.dispose();
  });

  it('a PENDING model is ARIA-disabled, never natively — and still refuses the click', () => {
    // The whole point of the soft form is that the control keeps focus, which means it also keeps
    // firing click and Enter/Space. Refusal therefore has to live HERE: the surfaces guard too, but a
    // primitive that obeys `disabled` only when the browser enforces it is a primitive that will
    // invoke the moment a caller forgets. (Deleting this guard broke no test until this one existed —
    // the surface's own guards made it redundant everywhere it was exercised.)
    const onInvoke = vi.fn();
    const a = createInlineAffordance();
    a.update(model({ onInvoke, disabled: true, pending: true, pressed: true }), 'text');
    expect(a.el.disabled).toBe(false); // focusable — a disabled element blurs, and the grid reads
    expect(a.el.getAttribute('aria-disabled')).toBe('true'); // that blur as "focus left the cell"
    expect(a.el.getAttribute('aria-busy')).toBe('true');
    expect(a.el.getAttribute('aria-pressed')).toBe('true'); // still the OLD state
    a.el.click();
    expect(onInvoke).not.toHaveBeenCalled();
    // And it comes back: pending clears, the model is actionable, the click lands.
    a.update(model({ onInvoke, pressed: false }), 'text');
    expect(a.el.hasAttribute('aria-disabled')).toBe(false);
    a.el.click();
    expect(onInvoke).toHaveBeenCalledOnce();
    a.dispose();
  });

  it('a guard-disabled model uses the NATIVE attribute — it has no focus to protect', () => {
    const a = createInlineAffordance();
    a.update(model({ disabled: true }), 'text');
    expect(a.el.disabled).toBe(true);
    expect(a.el.hasAttribute('aria-disabled')).toBe(false);
    a.dispose();
  });

  it('stops invoking once disposed', () => {
    const onInvoke = vi.fn();
    const a = createInlineAffordance();
    a.update(model({ onInvoke }), 'text');
    a.dispose();
    a.el.click();
    expect(onInvoke).not.toHaveBeenCalled();
  });
});
