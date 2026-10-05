import { afterEach, describe, expect, it, vi } from 'vitest';

import { openChoicePopup } from './choice-popup.js';
import { UI_FONT_FAMILY } from '@soliscode/theme';
import { plainOptions } from './labeled-action.js';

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
    openChoicePopup(el, { values: plainOptions(['LSE', 'XETR']), onSelect: vi.fn() });
    expect(list()?.parentElement).toBe(document.body);
    expect(el.contains(list())).toBe(false);
    expect(options().map((o) => o.textContent)).toEqual(['LSE', 'XETR']);
  });

  it('marks the current value selected and opens focus on it', () => {
    const el = anchor();
    openChoicePopup(el, {
      values: plainOptions(['LSE', 'XETR', 'BATS']),
      value: 'XETR',
      onSelect: vi.fn(),
    });
    const [lse, xetr] = options();
    expect(xetr?.getAttribute('aria-selected')).toBe('true');
    expect(lse?.getAttribute('aria-selected')).toBe('false');
    expect(document.activeElement).toBe(xetr); // not the first option — the CURRENT one
  });

  it('shows a DISABLED option, refuses the pick, and keeps it out of the roving focus (ADR-0031)', () => {
    // The third renderer of the shared `ChoiceOption`. The header and the menu both honour the flag;
    // a renderer that ignored it would let one surface say "this would do nothing" and another hand
    // back the pick — the two-gate drift this codebase keeps paying for.
    const onSelect = vi.fn();
    const el = anchor();
    openChoicePopup(el, {
      values: [
        { value: 'i-a', label: 'Watchlist', disabled: true },
        { value: 'i-b', label: 'Blotter' },
      ],
      value: 'i-b',
      onSelect,
    });

    const [inert, pickable] = options();
    expect(inert?.getAttribute('aria-disabled')).toBe('true');
    inert?.click();
    expect(onSelect).not.toHaveBeenCalled();

    // Out of the tab order, and focus opened on the pickable row rather than one index off — the
    // selected value's position among the PICKABLE rows is what the roving focus walks.
    expect(inert?.tabIndex).toBe(-1);
    expect(document.activeElement).toBe(pickable);

    pickable?.click();
    expect(onSelect).toHaveBeenCalledWith('i-b');
  });

  it('says the anchor is expanded, and un-says it on close', () => {
    const el = anchor();
    const close = openChoicePopup(el, { values: plainOptions(['LSE']), onSelect: vi.fn() });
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
    openChoicePopup(el, { values: plainOptions(['LSE', 'XETR']), onSelect });
    options()[1]?.click();
    expect(onSelect).toHaveBeenCalledWith('XETR');
    expect(document.activeElement).toBe(el);
  });

  it('roves with arrows and wraps at both ends', () => {
    const el = anchor();
    openChoicePopup(el, { values: plainOptions(['A', 'B', 'C']), onSelect: vi.fn() });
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
    openChoicePopup(el, { values: plainOptions(['A', 'B', 'C']), onSelect: vi.fn() });
    expect(options().filter((o) => o.tabIndex === 0)).toHaveLength(1);
    list()?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
    expect(options().filter((o) => o.tabIndex === 0)).toHaveLength(1);
  });

  it('Enter selects the roved option', () => {
    const el = anchor();
    const onSelect = vi.fn();
    openChoicePopup(el, { values: plainOptions(['A', 'B']), onSelect });
    list()?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
    list()?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }));
    expect(onSelect).toHaveBeenCalledWith('B');
  });

  it('Escape and Tab both close and BOTH return focus to the anchor', () => {
    // The grid re-enters cell-interaction mode from its `focusin` on an affordance, so this is the
    // keyboard user's way back in. A path that forgets leaves them on document.body.
    for (const key of ['Escape', 'Tab']) {
      const el = anchor();
      openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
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
    openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
    plain.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(list()).toBeNull();
    expect(document.activeElement).toBe(el);
  });

  it('an outside click does NOT fight a target that takes focus itself', () => {
    const el = anchor();
    const elsewhere = document.createElement('input');
    document.body.appendChild(elsewhere);
    openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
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
    openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
    shield.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(list()).toBeNull();
  });

  it('closing twice is a no-op, and the select path cannot double-close', () => {
    const el = anchor();
    const close = openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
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
    const close = openChoicePopup(el, { values: plainOptions(['A']), onSelect: vi.fn() });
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
    values: plainOptions(['A', 'B']),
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
    close({ silent: true });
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

describe('§7 in-flight and truncation are things the user can SEE (#152)', () => {
  const status = (): HTMLElement | null => document.body.querySelector('.sc-choice-status');
  const note = (): HTMLElement | null => document.body.querySelector('.sc-choice-note');

  it('renders a busy row while in flight, instead of an empty box', () => {
    // §7's own words, already on `ActionChoice.busy`: "one non-selectable busy row". The list opens
    // with the declared values, the reply's BUSY state rebuilds it with none, and this renderer drew
    // nothing at all — a white rectangle, for the whole round trip.
    openChoicePopup(anchor(), { values: plainOptions([]), busy: true, onSelect: () => undefined });
    expect(status()).not.toBeNull();
    expect(options()).toHaveLength(0); // a status is not a choice
  });

  it('keeps focus INSIDE the list while busy, so Escape can still cancel', () => {
    // The popup's key handling is bound to the list. With no options, `focusAt` had nothing to focus
    // and focus fell to `document.body` on the rebuild — leaving a list that cannot be dismissed
    // from the keyboard at all, which is the opposite of §7's "Escape cancels".
    const el = anchor();
    el.focus();
    openChoicePopup(el, { values: plainOptions([]), busy: true, onSelect: () => undefined });
    expect(list()?.contains(document.activeElement)).toBe(true);
  });

  it('can still be cancelled from the keyboard while busy', () => {
    const onClose = vi.fn();
    openChoicePopup(anchor(), {
      values: plainOptions([]),
      busy: true,
      onSelect: () => undefined,
      onClose,
    });
    (list() as HTMLElement).dispatchEvent(
      new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })
    );
    expect(onClose).toHaveBeenCalledTimes(1);
    expect(list()).toBeNull();
  });

  it('says out loud that the list was truncated', () => {
    openChoicePopup(anchor(), {
      values: plainOptions(['A', 'B']),
      truncatedNote: 'showing the first 500',
      onSelect: () => undefined,
    });
    expect(note()?.textContent).toBe('showing the first 500');
    expect(options()).toHaveLength(2); // the note is not one of them
  });

  it('leaves arrow navigation over the VALUES only', () => {
    // A status or note row that joined the roving focus would be reachable, and Enter on it would
    // index past the end of `values`.
    openChoicePopup(anchor(), {
      values: plainOptions(['A', 'B']),
      truncatedNote: 'more',
      onSelect: () => undefined,
    });
    expect(options()).toHaveLength(2);
    expect(note()?.tabIndex).toBe(-1);
  });

  it('while BUSY the busy row is the whole list, even if values are handed to it', () => {
    // §7: in flight is "one non-selectable busy row", never the declared values as a placeholder —
    // a list that changes under the user's cursor mid-pick is worse than a bare one. The resolver
    // already returns no values while busy; the rule belongs at the sink as well, because a renderer
    // that trusts a distant producer for this is one refactor from breaking it.
    openChoicePopup(anchor(), {
      values: plainOptions(['A', 'B']),
      busy: true,
      onSelect: () => undefined,
    });
    expect(status()).not.toBeNull();
    expect(status()?.tabIndex).toBe(-1);
    expect(options()).toHaveLength(0);
  });

  it('draws no busy row when nothing is in flight', () => {
    openChoicePopup(anchor(), { values: plainOptions(['A']), onSelect: () => undefined });
    expect(status()).toBeNull();
    expect(note()).toBeNull();
  });
});

describe('restoreFocus is the caller’s call (§7’s "focus returns to the trigger")', () => {
  it('leaves focus alone by default, so a rebuild does not fight the list it is about to reopen', () => {
    const el = anchor();
    const close = openChoicePopup(el, { values: plainOptions(['A']), onSelect: () => undefined });
    close();
    expect(document.activeElement).not.toBe(el);
  });

  it('puts focus back on the trigger when asked — the grid re-enters cell mode from there', () => {
    const el = anchor();
    const close = openChoicePopup(el, { values: plainOptions(['A']), onSelect: () => undefined });
    close({ restoreFocus: true });
    expect(document.activeElement).toBe(el);
  });

  it('renders the LABEL and selects by the VALUE, which are not always the same string', () => {
    // The whole point of the option type (#119): a window id reads as a window name. Matching on the
    // displayed string instead would make two windows holding the same panels one entry.
    const onSelect = vi.fn();
    const el = document.createElement('div');
    document.body.appendChild(el);
    openChoicePopup(el, {
      values: [
        { value: 'w1', label: 'Main window — Prices' },
        { value: 'w2', label: 'Blotter', separatorBefore: true },
      ],
      onSelect,
    });
    const options = [...document.querySelectorAll('.sc-choice-option')];
    expect(options.map((o) => o.textContent)).toEqual(['Main window — Prices', 'Blotter']);
    expect(options.map((o) => (o as HTMLElement).dataset['value'])).toEqual(['w1', 'w2']);
    // The separator is a real border, not a class hoping for a stylesheet this package does not ship.
    expect((options[1] as HTMLElement).style.borderTop).not.toBe('');
    (options[1] as HTMLElement).click();
    expect(onSelect).toHaveBeenCalledWith('w2');
    document.body.replaceChildren();
  });
});

/**
 * The popup is appended to `document.body`, so it is not a descendant of `.sc-grid` and inherits from
 * wherever it lands — the document root inside the shell, but the HOST's font for a grid embedded in a
 * page that never boots the ThemeEngine. Same reason `.sc-col-menu` asserts the family (MR review).
 */
describe('openChoicePopup font (#225)', () => {
  it('states the UI font rather than inheriting it', () => {
    const close = openChoicePopup(anchor(), {
      values: plainOptions(['LSE', 'XETR']),
      onSelect: vi.fn(),
    });
    expect(list()?.style.fontFamily).toBe(UI_FONT_FAMILY);
    close();
  });
});
