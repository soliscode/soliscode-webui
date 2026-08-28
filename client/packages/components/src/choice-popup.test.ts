import { afterEach, describe, expect, it, vi } from 'vitest';

import { openChoicePopup } from './choice-popup.js';

/** An anchor in the document, so focus moves are real. */
function anchor(): HTMLButtonElement {
  const el = document.createElement('button');
  el.type = 'button';
  el.setAttribute('aria-label', 'Venue');
  document.body.appendChild(el);
  return el;
}

const list = (): HTMLElement | null => document.body.querySelector('.sc-choice-popup');
const options = (): HTMLElement[] => [
  ...document.querySelectorAll<HTMLElement>('.sc-choice-option'),
];

afterEach(() => {
  document.body.replaceChildren();
});

describe('openChoicePopup (ADR-0029 §3, slice 1c)', () => {
  it('renders a listbox on the BODY, not inside the anchor', () => {
    // The grid's action cells are pooled and rewritten per row bind, so anything that must survive an
    // open interaction cannot live in the cell.
    const el = anchor();
    openChoicePopup(el, { values: ['LSE', 'XETR'], onSelect: vi.fn() });
    expect(list()?.parentElement).toBe(document.body);
    expect(el.contains(list())).toBe(false);
    expect(options().map((o) => o.textContent)).toEqual(['LSE', 'XETR']);
  });

  it('marks the current value selected and opens focus on it', () => {
    const el = anchor();
    openChoicePopup(el, { values: ['LSE', 'XETR', 'BATS'], value: 'XETR', onSelect: vi.fn() });
    const [lse, xetr] = options();
    expect(xetr?.getAttribute('aria-selected')).toBe('true');
    expect(lse?.getAttribute('aria-selected')).toBe('false');
    expect(document.activeElement).toBe(xetr); // not the first option — the CURRENT one
  });

  it('says the anchor is expanded, and un-says it on close', () => {
    const el = anchor();
    const close = openChoicePopup(el, { values: ['LSE'], onSelect: vi.fn() });
    expect(el.getAttribute('aria-expanded')).toBe('true');
    close();
    expect(el.getAttribute('aria-expanded')).toBe('false');
    expect(list()).toBeNull();
  });

  it('selects on click, closing FIRST and restoring focus to the anchor', () => {
    // Closing first is deliberate: `onSelect` submits, which re-renders the surface owning this
    // anchor — closing afterwards would race a cell that may already have been rebound.
    const el = anchor();
    const onSelect = vi.fn(() => {
      expect(list()).toBeNull(); // already closed by the time the caller runs
    });
    openChoicePopup(el, { values: ['LSE', 'XETR'], onSelect });
    options()[1]?.click();
    expect(onSelect).toHaveBeenCalledWith('XETR');
    expect(document.activeElement).toBe(el);
  });

  it('roves with arrows and wraps at both ends', () => {
    const el = anchor();
    openChoicePopup(el, { values: ['A', 'B', 'C'], onSelect: vi.fn() });
    const key = (k: string): void => {
      list()?.dispatchEvent(new KeyboardEvent('keydown', { key: k, bubbles: true }));
    };
    key('ArrowDown');
    expect(document.activeElement).toBe(options()[1]);
    key('ArrowUp');
    key('ArrowUp'); // past the start
    expect(document.activeElement).toBe(options()[2]);
    key('End');
    expect(document.activeElement).toBe(options()[2]);
    key('Home');
    expect(document.activeElement).toBe(options()[0]);
  });

  it('exactly one option is the tab stop', () => {
    const el = anchor();
    openChoicePopup(el, { values: ['A', 'B', 'C'], onSelect: vi.fn() });
    expect(options().filter((o) => o.tabIndex === 0)).toHaveLength(1);
    list()?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
    expect(options().filter((o) => o.tabIndex === 0)).toHaveLength(1);
  });

  it('Enter selects the roved option', () => {
    const el = anchor();
    const onSelect = vi.fn();
    openChoicePopup(el, { values: ['A', 'B'], onSelect });
    list()?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
    list()?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }));
    expect(onSelect).toHaveBeenCalledWith('B');
  });

  it('Escape and Tab both close and BOTH return focus to the anchor', () => {
    // The grid re-enters cell-interaction mode from its `focusin` on an affordance, so this is the
    // keyboard user's way back in. A path that forgets leaves them on document.body.
    for (const key of ['Escape', 'Tab']) {
      const el = anchor();
      openChoicePopup(el, { values: ['A'], onSelect: vi.fn() });
      list()?.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true }));
      expect(list()).toBeNull();
      expect(document.activeElement).toBe(el);
      document.body.replaceChildren();
    }
  });

  it('an outside click on a NON-focusable target still returns focus to the anchor', () => {
    // The real failure path. Removing the focused option strands focus on `document.body`, and the
    // grid never re-enters cell-interaction mode from there — so the user clicks away from an open
    // list and quietly loses their place. My first version of this test pre-focused an input before
    // the mousedown, which is exactly the case where the restore does not matter, and it passed with
    // the restore hard-coded off.
    const el = anchor();
    const plain = document.createElement('div');
    document.body.appendChild(plain);
    openChoicePopup(el, { values: ['A'], onSelect: vi.fn() });
    plain.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(list()).toBeNull();
    expect(document.activeElement).toBe(el);
  });

  it('an outside click does NOT fight a target that takes focus itself', () => {
    const el = anchor();
    const elsewhere = document.createElement('input');
    document.body.appendChild(elsewhere);
    openChoicePopup(el, { values: ['A'], onSelect: vi.fn() });
    elsewhere.focus(); // the browser has already moved focus off the list
    elsewhere.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(list()).toBeNull();
    expect(document.activeElement).toBe(elsewhere);
  });

  it('dismisses through a handler that stops propagation', () => {
    // The grid's action cell stops mousedown/click/dblclick/contextmenu on the way up. A bubble-phase
    // document listener would never see the outside click, and the list would stay open forever.
    const el = anchor();
    const shield = document.createElement('div');
    shield.addEventListener('mousedown', (e) => {
      e.stopPropagation();
    });
    document.body.appendChild(shield);
    openChoicePopup(el, { values: ['A'], onSelect: vi.fn() });
    shield.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(list()).toBeNull();
  });

  it('closing twice is a no-op, and the select path cannot double-close', () => {
    const el = anchor();
    const close = openChoicePopup(el, { values: ['A'], onSelect: vi.fn() });
    options()[0]?.click(); // closes via select
    expect(() => {
      close();
    }).not.toThrow();
    expect(list()).toBeNull();
  });

  it('releases its document and window listeners on close', () => {
    // Left attached, each popup ever opened keeps a closure over its anchor alive and re-runs on every
    // later outside click. The listeners are the thing to assert: closing is idempotent, so the
    // *behaviour* after a leak is identical — which is exactly why an unreleased listener is invisible
    // to a behavioural test. (My first version of this spied on `document.body.contains`, which this
    // popup never calls; it passed with the release deleted.)
    const el = anchor();
    const offDoc = vi.spyOn(document, 'removeEventListener');
    const offWin = vi.spyOn(window, 'removeEventListener');
    const close = openChoicePopup(el, { values: ['A'], onSelect: vi.fn() });
    close();
    expect(offDoc).toHaveBeenCalledWith('mousedown', expect.any(Function), true);
    expect(offWin).toHaveBeenCalledWith('resize', expect.any(Function), true);
    expect(offWin).toHaveBeenCalledWith('scroll', expect.any(Function), true);
    offDoc.mockRestore();
    offWin.mockRestore();
  });
});

describe('onClose — who is told when the list goes away (ADR-0029 §7, #152)', () => {
  const choiceWith = (onClose: () => void) => ({
    values: ['A', 'B'],
    onSelect: () => undefined,
    onClose,
  });

  it('tells the owner when the USER dismisses with Escape', () => {
    // A server-backed list keeps a request in flight; dismissing it has to cancel, or a late reply
    // is rebuilt into a list that is gone.
    const onClose = vi.fn();
    openChoicePopup(anchor(), choiceWith(onClose));
    (list() as HTMLElement).dispatchEvent(
      new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })
    );
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('tells the owner on an outside mousedown', () => {
    const onClose = vi.fn();
    openChoicePopup(anchor(), choiceWith(onClose));
    document.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('does NOT tell the owner on a silent close — a rebuild is not a dismissal', () => {
    // The caller closes and immediately reopens the same list with resolved values. Notifying would
    // cancel the very request whose arrival caused the rebuild: `onOpen` asks, the redraw sees
    // `busy` change, this closes, the owner cancels, the answer is dropped. Two fixes, each right
    // alone, wrong together.
    const onClose = vi.fn();
    const close = openChoicePopup(anchor(), choiceWith(onClose));
    close(true);
    expect(onClose).not.toHaveBeenCalled();
    expect(list()).toBeNull(); // it really did close
  });

  it('tells the owner on an ordinary programmatic close', () => {
    const onClose = vi.fn();
    const close = openChoicePopup(anchor(), choiceWith(onClose));
    close();
    expect(onClose).toHaveBeenCalledTimes(1);
  });
});
